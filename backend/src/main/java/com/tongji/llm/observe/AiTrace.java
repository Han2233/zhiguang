package com.tongji.llm.observe;

import com.tongji.llm.dispatch.AiDispatch;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.util.context.Context;
import reactor.util.context.ContextView;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** One operation. No prompt, business identifiers, model output, or exception messages. */
public final class AiTrace {
    static final AiTrace OFF = new AiTrace("off", null, null);
    private static final ThreadLocal<AiTrace> LOCAL = new ThreadLocal<>();
    static final String PHASE = "zhiguang.ai.phase";

    record Request(int v, String requestId, String at, String entry, String outcome, String reason,
                   long totalMs, Long firstTextMs, Long firstVerifiedMs, Map<String, Long> stagesMs,
                   List<Call> calls, String operation, long attempt, Map<String, Integer> cache) {
        Request(int v, String requestId, String at, String entry, String outcome, String reason,
                long totalMs, Long firstTextMs, Long firstVerifiedMs, Map<String, Long> stagesMs,
                List<Call> calls, String operation, long attempt) {
            this(v, requestId, at, entry, outcome, reason, totalMs, firstTextMs, firstVerifiedMs, stagesMs,
                    calls, operation, attempt, Map.of());
        }
    }
    record Call(int seq, String phase, String route, long ms, Long firstMs, String result,
                Integer input, Integer cached, Integer output, BigDecimal costCny, String tariff, String finish) {}

    private final Consumer<Request> sink;
    private final AiPricing pricing;
    private final long start = System.nanoTime();
    private final Instant at = Instant.now();
    private final String id = UUID.randomUUID().toString().replace("-", "");
    private final Map<String, Long> stages = new LinkedHashMap<>();
    private Map<String, Integer> cacheEvents;
    private final List<ModelAttempt> calls = new ArrayList<>();
    private volatile String entry;
    private String outcome = "success";
    private String reason = "none";
    private String operation;
    private long attempt;
    private Long text, verified;
    private boolean finished;
    private volatile boolean streaming;
    private String syncPhase = "draft";

    AiTrace(String entry, Consumer<Request> sink, AiPricing pricing) {
        this.pricing = pricing;
        this.entry = entry;
        this.sink = sink;
    }

    // Servlet and worker threads only. Async work carries the instance in Reactor Context.
    public interface Scope extends AutoCloseable { @Override void close(); }

    public Scope bind() {
        AiTrace previous = LOCAL.get();
        LOCAL.set(this);
        return () -> {
            if (previous == null) LOCAL.remove();
            else LOCAL.set(previous);
        };
    }

    public static AiTrace current() {
        AiTrace t = LOCAL.get();
        return t == null ? OFF : t;
    }

    public Context attach(Context context) { return enabled() ? context.put(AiTrace.class, this) : context; }
    public static AiTrace from(ContextView context) { return context.getOrDefault(AiTrace.class, OFF); }
    public static Context review(Context context) { return context.put(PHASE, "review"); }
    public boolean enabled() { return sink != null; }
    private AiPolicy.Operation protection;
    void protect(AiPolicy policy) { protection = policy.begin(); }
    public boolean governed() { return protection != null; }
    public void lease(int attempt, int maxAttempts) {
        if (governed()) protection.lease(attempt, maxAttempts);
    }
    public long remainingMs(long maximum) { return governed() ? protection.remainingMs(maximum) : maximum; }
    public boolean routeSummaries() { return governed() && protection.routeSummaries(); }
    public <T> Flux<T> deadline(Flux<T> source) { return governed() ? protection.deadline(source) : source; }

    Flux<ChatResponse> guard(Prompt prompt,
            String phase, String route, Supplier<Flux<ChatResponse>> send) {
        return protection.guard(this, pricing, prompt, phase, route, send);
    }

    String id() { return id; }
    boolean streaming() { return streaming; }
    String syncPhase() { return syncPhase; }
    public void repair() { if (enabled()) syncPhase = "repair"; }
    public void entry(String name) { if (enabled()) entry = name; }

    void job(long taskId, long number, long readyAt) {
        if (!enabled()) return;
        operation = UUID.nameUUIDFromBytes(("comment-task:" + taskId).getBytes(java.nio.charset.StandardCharsets.US_ASCII))
                .toString().replace("-", "");
        attempt = number;
        if (readyAt > 0) stages.put("queue", Math.max(0, at.toEpochMilli() - readyAt) * 1_000_000L);
    }

    synchronized ModelAttempt call(String phase, String route, String model) {
        var call = new ModelAttempt(calls.size() + 1, phase, route, model, pricing);
        calls.add(call);
        return call;
    }

    /** A truncated or filtered generation may still contain a usable first claim for this reader. */
    public synchronized boolean reusable() {
        if (!"success".equals(outcome)) return false;
        for (var attempt : calls) {
            String finish = attempt.snapshot(System.nanoTime()).finish();
            if ("length".equals(finish) || "filtered".equals(finish)) return false;
        }
        return true;
    }

    public synchronized boolean receivedText() {
        return calls.stream().anyMatch(call -> call.snapshot(System.nanoTime()).firstMs() != null);
    }

    public synchronized void cache(String event) {
        if (!enabled() || finished || event == null) return;
        switch (event) {
            case "summary_hit", "summary_miss", "summary_join", "evidence_hit", "evidence_miss", "evidence_join", "bypass" -> {
                if (cacheEvents == null) cacheEvents = new LinkedHashMap<>();
                cacheEvents.merge(event, 1, Integer::sum);
            }
            default -> { }
        }
    }

    public synchronized void elapsed(String stage, long since) {
        if (enabled()) stages.merge(stage, System.nanoTime() - since, Long::sum);
    }

    public <T> T time(String stage, Supplier<T> work) {
        if (!enabled()) return work.get();
        long since = System.nanoTime();
        try { return work.get(); }
        finally { elapsed(stage, since); }
    }

    public void run(String stage, Runnable work) {
        time(stage, () -> { work.run(); return null; });
    }

    /** Stop before forwarding the signal, so time spent in downstream consumers is excluded. */
    public static <T> Mono<T> timed(String stage, Mono<T> source) {
        return Mono.deferContextual(ctx -> {
            var trace = from(ctx);
            if (!trace.enabled()) return source;
            long since = System.nanoTime();
            var once = new java.util.concurrent.atomic.AtomicBoolean();
            Runnable stop = () -> {
                if (once.compareAndSet(false, true)) trace.elapsed(stage, since);
            };
            return source.doOnSuccess(v -> stop.run()).doOnError(e -> stop.run()).doOnCancel(stop);
        });
    }

    public synchronized void outcome(String status, String code) {
        if (enabled()) { outcome = status; reason = code; }
    }

    public void failed(Throwable error) { outcome("error", cause(error)); }
    public void fallback(Throwable error) { outcome("fallback", cause(error)); }

    public static String cause(Throwable error) {
        for (int i = 0; i < 8 && error != null; i++, error = error.getCause()) {
            if (error instanceof AiPolicy.Blocked blocked) return blocked.reason();
            if (error instanceof AiDispatch.Busy busy) return busy.reason();
            if (error instanceof IllegalStateException) {
                // Match only fixed application failures. Never export exception messages.
                switch (Objects.toString(error.getMessage(), "")) {
                    case "No verifiable citation", "Invalid public comment answer" -> { return "invalid_answer"; }
                    case "Oversized claim" -> { return "oversized_claim"; }
                }
            }
            if (error instanceof WebClientResponseException http) return status(http.getStatusCode().value());
            if (error instanceof TimeoutException || error instanceof java.net.SocketTimeoutException
                    || error instanceof java.net.http.HttpTimeoutException) return "timeout";
            if (error instanceof javax.net.ssl.SSLException) return "tls";
            if (error instanceof java.io.IOException) return "connection";
            if (error instanceof org.springframework.dao.DataAccessException) return "database";
            if (error instanceof java.util.concurrent.CancellationException) return "cancelled";
        }
        return "processing";
    }

    static String status(int status) {
        return switch (status) {
            case 401, 403 -> "auth";
            case 429 -> "rate_limit";
            case 408, 504 -> "timeout";
            default -> status >= 500 ? "upstream_5xx" : "invalid_request";
        };
    }

    public synchronized void event(String kind, String value) {
        if (!enabled()) return;
        boolean answer = "claim".equals(kind) || "explanation".equals(kind);
        if ((answer || "delta".equals(kind)) && value != null && !value.isBlank()) {
            long ms = millis(System.nanoTime() - start);
            if (text == null) text = ms;
            if (answer && verified == null) verified = ms;
        }
        if ("insufficient".equals(kind)) outcome("refused", "insufficient");
        if ("error".equals(kind) && "success".equals(outcome)) outcome("error", "invalid_answer");
    }

    public <T> Flux<T> stream(Flux<T> source, Consumer<T> events) {
        if (!enabled()) return source;
        streaming = true;
        return source.contextWrite(this::attach).doOnNext(events).doOnError(this::failed)
                .doFinally(signal -> {
                    if (signal == reactor.core.publisher.SignalType.CANCEL) outcome("cancelled", "downstream");
                    finish();
                });
    }

    synchronized void http(int status) {
        if (status >= 400 && "success".equals(outcome)) {
            outcome(status == 429 ? "busy" : "error", status >= 500 ? "server" : status(status));
        }
    }

    public synchronized void finish() {
        if (!enabled() || finished) return;
        finished = true;
        try {
            long now = System.nanoTime();
            var ms = new LinkedHashMap<String, Long>();
            stages.forEach((k, v) -> ms.put(k, millis(v)));
            var rows = calls.stream().map(c -> c.snapshot(now)).toList();
            if (!rows.isEmpty() && ("invalid_answer".equals(reason) || "processing".equals(reason))) {
                var last = rows.getLast();
                if ("length".equals(last.finish())) reason = "output_limit";
                else if ("filtered".equals(last.finish())) reason = "filtered";
                else if ("processing".equals(reason) && !"success".equals(last.result())
                        && !"cancelled".equals(last.result()) && !"interrupted".equals(last.result())) {
                    reason = last.result();
                }
            }
            long total = millis(now - start) + (operation == null ? 0L : ms.getOrDefault("queue", 0L));
            sink.accept(new Request(1, id, at.toString(), entry, outcome, reason, total,
                    text, verified, ms, rows, operation, attempt,
                    cacheEvents == null ? Map.of() : Map.copyOf(cacheEvents)));
        } catch (RuntimeException ignored) {
            // A failed exporter must never turn a successful answer into a retry.
        }
    }

    static long millis(long nanos) { return Math.max(0, nanos / 1_000_000); }
}
