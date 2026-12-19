package com.tongji.llm.dispatch;

import com.tongji.llm.observe.AiTrace;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.util.context.Context;
import reactor.util.context.ContextView;

import java.util.function.LongSupplier;
import java.util.function.Supplier;

/** Two independent resources: a bounded operation (including retrieval) and an actual model call. */
@Component
@ConditionalOnProperty(name = "zhiguang.ai.dispatch.enabled", matchIfMissing = true)
public class AiDispatch {
    enum Pool {
        READER(3), SEARCH(2), DISCUSSION(2), WRITING(2), PUBLIC(2);
        final int limit;
        Pool(int limit) { this.limit = limit; }
    }

    public enum Lane {
        READER(Pool.READER, 0), SEARCH(Pool.SEARCH, 0), OVERVIEW(Pool.SEARCH, 1),
        DISCUSSION(Pool.DISCUSSION, 1), WRITING(Pool.WRITING, 1), PUBLIC(Pool.PUBLIC, 2);
        final Pool pool;
        final int priority;
        Lane(Pool pool, int priority) { this.pool = pool; this.priority = priority; }
    }

    public static final class Busy extends RuntimeException {
        private final String reason;
        Busy(String reason) {
            super(switch (reason) {
                case "account_busy" -> "上一条还在处理，等它答完再问吧。";
                case "rate_limit" -> "提问有点快，稍等片刻再试吧。";
                default -> "现在提问的人有点多，稍后再试吧。";
            });
            this.reason = reason;
        }
        public String reason() { return reason; }
    }

    private final DispatchGate operations;
    private final DispatchGate models;
    private record Session(AiDispatch dispatch, Lane lane, AiTrace trace) {}
    private static final ThreadLocal<Session> LOCAL = new ThreadLocal<>();

    public AiDispatch() { this(new DispatchLimits()); }

    @Autowired
    public AiDispatch(DispatchLimits limits) { this(limits, System::nanoTime); }

    AiDispatch(DispatchLimits limits, LongSupplier clock) {
        limits.validate();
        operations = new DispatchGate(limits, false, clock);
        models = new DispatchGate(limits, true, clock);
    }

    /** Called on the MVC thread only. Never accept account keys from request parameters. */
    public static Long account() {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !auth.isAuthenticated() || !(auth.getPrincipal() instanceof Jwt jwt)) return null;
        return Long.valueOf(jwt.getSubject());
    }

    public <T> Flux<T> stream(Lane lane, Long owner, T waiting, Supplier<Flux<T>> work) {
        return Flux.deferContextual(ctx -> {
            var session = new Session(this, lane, AiTrace.from(ctx));
            return Flux.using(() -> operations.enter(lane, owner), ticket -> {
                var start = Flux.defer(() -> ticket.ready(session.trace).thenMany(Flux.defer(work)))
                        .contextWrite(context -> context.put(Session.class, session).put(DispatchGate.Ticket.class, ticket));
                return ticket.queued && waiting != null ? start.startWith(waiting) : start;
            }, DispatchGate.Ticket::close);
        });
    }

    /** Keep the account reservation and its original rate charge. Resume under the same pool limits. */
    public static <T> Mono<T> waitForSummary(Mono<T> result) {
        return Mono.deferContextual(ctx -> {
            DispatchGate.Ticket ticket = ctx.getOrDefault(DispatchGate.Ticket.class, null);
            if (ticket == null || !ticket.park()) return result;
            // An empty result means re-election, which also requires a live reader ticket.
            return result.materialize()
                    .flatMap(signal -> ticket.resume(AiTrace.from(ctx)).thenReturn(signal))
                    .dematerialize();
        });
    }

    /** Only for existing synchronous MVC methods and the worker, outside transactions. */
    public <T> T blocking(Lane lane, Long owner, Supplier<T> work) {
        var trace = AiTrace.current();
        try (var ticket = operations.enter(lane, owner)) {
            ticket.ready(trace).block();
            var previous = LOCAL.get();
            LOCAL.set(new Session(this, lane, trace));
            try { return work.get(); }
            finally {
                if (previous == null) LOCAL.remove();
                else LOCAL.set(previous);
            }
        } catch (Busy busy) {
            trace.outcome("busy", busy.reason);
            throw busy;
        }
    }

    /** Bridge a worker or a synchronous summary to its reactive stream at subscription. */
    public static Context attach(Context context) {
        var session = LOCAL.get();
        if (session == null) return context;
        // A durable job receives its trace only after the dispatcher has let the worker claim it.
        return context.put(Session.class, new Session(session.dispatch, session.lane, AiTrace.current()));
    }

    public static <T> Flux<T> model(ContextView ctx, Supplier<Flux<T>> send) {
        Session session = ctx.getOrDefault(Session.class, null);
        if (session == null) return Flux.defer(send);
        return Flux.using(() -> session.dispatch.models.enter(session.lane, null),
                ticket -> ticket.ready(session.trace).thenMany(Flux.defer(send)), DispatchGate.Ticket::close);
    }

    public static <T> T modelCall(Supplier<T> send) {
        var session = LOCAL.get();
        if (session == null) return send.get();
        try (var ticket = session.dispatch.models.enter(session.lane, null)) {
            ticket.ready(session.trace).block();
            return send.get();
        }
    }

    public record Snapshot(int running, int capacity, int waiting, int queueCapacity, int models, int modelCapacity,
                           int modelWaiting, long rejected, long timedOut, long throttled) {}

    public Snapshot snapshot() {
        var ops = operations.stats();
        var calls = models.stats();
        return new Snapshot(ops.running(), ops.capacity(), ops.waiting(), ops.queueLimit(),
                calls.running(), calls.capacity(), calls.waiting(), ops.rejected() + calls.rejected(),
                ops.timedOut() + calls.timedOut(), ops.throttled());
    }
}
