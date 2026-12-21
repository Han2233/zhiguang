package com.tongji.llm.observe;

import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/** One provider across all reasoning modes, one operation across all drafts, reviews and retries. */
@Component
@ConditionalOnProperty(name = "zhiguang.ai.policy.enabled", matchIfMissing = true)
public final class AiPolicy {
    private final AiPolicySettings settings;
    private final Clock clock;
    private final AiLedger ledger;
    private final ProviderCircuit circuit;
    private final AtomicLong blocked = new AtomicLong();

    @Autowired
    public AiPolicy(AiPolicySettings settings) { this(settings, Clock.systemUTC()); }

    AiPolicy(AiPolicySettings settings, Clock clock) {
        settings.validate();
        this.settings = settings;
        this.clock = clock;
        String path = settings.getLedger();
        ledger = new AiLedger(path.isBlank() ? null : Path.of(path), settings.getDailyCny(), clock);
        circuit = new ProviderCircuit(settings, clock);
    }

    public record Snapshot(String state, BigDecimal reservedCny, BigDecimal spentCny, BigDecimal dailyCny,
                           long blocked, long unknown) {}

    Snapshot snapshot() {
        var status = ledger.status();
        return new Snapshot(circuit.state(), status.reservedCny(), status.spentCny(), status.dailyCny(),
                blocked.get(), status.unknown());
    }

    public static final class Blocked extends RuntimeException {
        private final String reason;
        private Blocked(String reason) {
            super(switch (reason) {
                case "budget_exhausted", "call_limit", "price_unknown" -> "本次 AI 额度不足，稍后再试吧。";
                case "circuit_open" -> "知光暂时忙不过来，请稍后再试。";
                default -> "知光这次有点慢，请稍后再试。";
            });
            this.reason = reason;
        }
        public String reason() { return reason; }
    }

    private Blocked deny(String code) {
        blocked.incrementAndGet();
        return new Blocked(code);
    }

    private int firstMs(String route) {
        return switch (route) {
            case "quick" -> settings.getQuickFirstMs();
            case "low" -> settings.getLowFirstMs();
            default -> settings.getFirstMs();
        };
    }

    // Text-only prompts. Use UTF-8 bytes, template overhead, no cache rebate and the full output allowance.
    private BigDecimal estimate(Prompt prompt, AiPricing pricing) {
        var options = prompt.getOptions();
        var rate = options == null ? null : pricing.rate(options.getModel(), clock.instant());
        if (rate == null || options.getMaxTokens() == null || options.getMaxTokens() <= 0) throw deny("price_unknown");
        long bytes = 256;
        for (var message : prompt.getInstructions()) {
            var value = message.getText();
            if (value == null) throw deny("price_unknown");
            bytes += 32L + value.getBytes(StandardCharsets.UTF_8).length;
        }
        if (bytes > Integer.MAX_VALUE) throw deny("budget_exhausted");
        return rate.estimate((int) bytes, 0, options.getMaxTokens());
    }

    Operation begin() { return new Operation(); }

    final class Operation {
        private final long end = System.nanoTime() + Duration.ofMillis(settings.getDeadlineMs()).toNanos();
        private int calls;
        private BigDecimal limit = settings.getRequestCny();

        // MySQL tracks the attempt across leases. Split this job's cap conservatively so restart
        // cannot give each recovered worker a new full allowance. Only one send per lease.
        void lease(int attempt, int maxAttempts) {
            int slots = Math.min(maxAttempts, settings.getMaxCalls());
            calls = attempt > slots ? settings.getMaxCalls() : settings.getMaxCalls() - 1;
            limit = settings.getRequestCny().divide(BigDecimal.valueOf(slots), 8, java.math.RoundingMode.DOWN);
        }

        long remainingMs(long maximum) {
            return Math.min(maximum, Math.max(0L, (end - System.nanoTime()) / 1_000_000L));
        }
        private BigDecimal charged = BigDecimal.ZERO;

        boolean routeSummaries() { return settings.isRouteSummaries(); }

        <T> Flux<T> deadline(Flux<T> source) {
            return Flux.defer(() -> {
                long remaining = end - System.nanoTime();
                if (remaining <= 0) return Flux.error(new Blocked("deadline"));
                return source.takeUntilOther(alarm(remaining, "deadline"));
            });
        }

        private Mono<Long> alarm(long nanos, String reason) {
            return Mono.delay(Duration.ofNanos(Math.max(1, nanos)))
                    .then(Mono.error(new Blocked(reason)));
        }

        private synchronized AiLedger.Ticket reserve(BigDecimal estimate) {
            if (System.nanoTime() >= end) throw deny("deadline");
            if (calls >= settings.getMaxCalls()) throw deny("call_limit");
            if (charged.add(estimate).compareTo(limit) > 0) throw deny("budget_exhausted");
            var ticket = ledger.reserve(estimate);
            if (ticket == null) throw deny("budget_exhausted");
            calls++;
            charged = charged.add(estimate);
            return ticket;
        }

        private synchronized void settle(AiLedger.Ticket ticket, BigDecimal estimate, BigDecimal actual) {
            if (actual != null) charged = charged.subtract(estimate).add(actual);
            ticket.settle(actual);
        }

        Flux<ChatResponse> guard(AiTrace trace, AiPricing pricing, Prompt prompt, String phase, String route,
                                 Supplier<Flux<ChatResponse>> send) {
            return Flux.defer(() -> {
                var estimate = estimate(prompt, pricing);
                long stamp = circuit.enter();
                if (stamp < 0) return Flux.error(deny("circuit_open"));
                AiLedger.Ticket ticket;
                try {
                    ticket = reserve(estimate);
                } catch (RuntimeException denied) {
                    circuit.finish(stamp, null, null);
                    throw denied;
                }
                if (System.nanoTime() >= end) {
                    circuit.finish(stamp, null, null);
                    settle(ticket, estimate, BigDecimal.ZERO);
                    return Flux.error(deny("deadline"));
                }
                var call = trace.call(phase, route, prompt.getOptions().getModel());
                class Attempt {
                    final AtomicBoolean settled = new AtomicBoolean();
                    long limit = System.nanoTime() + Duration.ofMillis(firstMs(route)).toNanos();
                    boolean started;
                    void observe(ChatResponse response) {
                        long now = System.nanoTime();
                        if (now >= end) throw new Blocked("deadline");
                        if (now >= limit) throw new Blocked(started ? "stream_timeout" : "first_text_timeout");
                        call.observe(response);
                        var generation = response.getResult();
                        var text = generation == null || generation.getOutput() == null
                                ? null : generation.getOutput().getText();
                        if (text == null || text.isBlank()) return;
                        started = true;
                        limit = System.nanoTime() + Duration.ofMillis(settings.getIdleMs()).toNanos();
                    }
                    Mono<Long> timer() {
                        long now = System.nanoTime();
                        if (end <= limit) return alarm(end - now, "deadline");
                        return alarm(limit - now, started ? "stream_timeout" : "first_text_timeout");
                    }
                    void finish(String result, Throwable error) {
                        if (!settled.compareAndSet(false, true)) return;
                        call.end(result);
                        circuit.finish(stamp, "cancelled".equals(result) ? null : result, error);
                        settle(ticket, estimate, call.snapshot(System.nanoTime()).costCny());
                    }
                }
                var attempt = new Attempt();
                return Flux.defer(send)
                        .doOnNext(attempt::observe)
                        .timeout(attempt.timer(), item -> attempt.timer())
                        .publishOn(Schedulers.boundedElastic(), 8)
                        .doOnError(error -> attempt.finish(AiTrace.cause(error), error))
                        .doOnComplete(() -> attempt.finish("success", null))
                        .doOnCancel(() -> attempt.finish("cancelled", null));
            }).subscribeOn(Schedulers.boundedElastic());
        }
    }
}
