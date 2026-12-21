package com.tongji.llm.observe;

import com.tongji.llm.dispatch.AiDispatch;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.deepseek.DeepSeekChatOptions;
import org.springframework.ai.deepseek.api.DeepSeekApi;
import org.springframework.http.HttpHeaders;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import reactor.core.publisher.Flux;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AiPolicyTest {
    @Test
    void metadataHeartbeatsCannotExtendFirstTextAndPartialContentCannotRenewTheWholeOperation() {
        settings.setQuickFirstMs(300);
        settings.setDeadlineMs(700);
        var policy = new AiPolicy(settings);
        var delegate = mock(ChatModel.class);
        var empty = new ChatResponse(List.of(new Generation(new AssistantMessage(" "))));
        when(delegate.stream(PROMPT)).thenReturn(Flux.interval(Duration.ofMillis(20)).map(n -> empty).take(60),
                Flux.interval(Duration.ofMillis(20)).map(n -> TEXT).take(60));
        var model = new ObservedModel(delegate, "quick");
        blocked("first_text_timeout", model.stream(PROMPT).contextWrite(trace(policy)::attach));
        blocked("deadline", model.stream(PROMPT).contextWrite(trace(policy)::attach));
        assertEquals(2, policy.snapshot().unknown());
    }

    @Test
    void cancellationAndRecoveredJobsHaveFiniteAllowances() {
        settings.setMaxCalls(2);
        var policy = new AiPolicy(settings);
        var delegate = mock(ChatModel.class);
        when(delegate.stream(PROMPT)).thenReturn(Flux.just(TEXT).concatWith(Flux.never()));
        var model = new ObservedModel(delegate, "quick");
        var retry = trace(policy);
        retry.lease(2, 3);
        model.stream(PROMPT).contextWrite(retry::attach).take(1).blockLast(Duration.ofSeconds(3));
        blocked("call_limit", model.stream(PROMPT).contextWrite(retry::attach));
        var afterRestart = trace(policy);
        afterRestart.lease(3, 3);
        blocked("call_limit", model.stream(PROMPT).contextWrite(afterRestart::attach));
        assertEquals(0, policy.snapshot().reservedCny().signum());
        assertEquals(1, policy.snapshot().unknown());
        assertEquals("closed", policy.snapshot().state());
        verify(delegate).stream(PROMPT);
    }

    @Test
    void fourWavesOfIndependentReadersDuringProviderThrottle() {
        int baseline = outage(null);
        int protectedCalls = outage(new AiPolicy(settings));
        assertEquals(24, baseline);
        assertTrue(protectedCalls >= 1 && protectedCalls <= 3);
    }

    private static int outage(AiPolicy policy) {
        var dispatch = new AiDispatch();
        var upstream = mock(ChatModel.class);
        var attempts = new AtomicLong();
        var headers = new HttpHeaders();
        headers.set("Retry-After", "30");
        when(upstream.stream(PROMPT)).thenAnswer(ignored -> {
            attempts.incrementAndGet();
            return Flux.<ChatResponse>error(WebClientResponseException.create(429, "busy", headers, null, null))
                    .delaySubscription(Duration.ofMillis(200));
        });
        var client = new ObservedModel(upstream, "quick");
        var durations = new java.util.ArrayList<Long>();
        for (int wave = 0; wave < 4; wave++) {
            var times = Flux.range(6 * wave + 1, 6).flatMap(id -> {
                var trace = new AiTrace("reader", row -> {}, new AiPricing(Set.of()));
                if (policy != null) trace.protect(policy);
                long started = System.nanoTime();
                return dispatch.stream(AiDispatch.Lane.READER, id.longValue(), null, () -> client.stream(PROMPT))
                        .contextWrite(trace::attach)
                        .then(reactor.core.publisher.Mono.<Long>error(new AssertionError("unexpected answer")))
                        .onErrorResume(error -> {
                            assertTrue(Set.of("rate_limit", "circuit_open").contains(AiTrace.cause(error)));
                            trace.finish();
                            return reactor.core.publisher.Mono.just(AiTrace.millis(System.nanoTime() - started));
                        });
            }).collectList().block(Duration.ofSeconds(5));
            assertEquals(6, times.size());
            durations.addAll(times);
        }
        durations.sort(Long::compare);
        assertEquals(0, dispatch.snapshot().running());
        assertEquals(0, dispatch.snapshot().models());
        if (policy != null) {
            assertEquals(24 - attempts.get(), policy.snapshot().blocked());
            assertEquals(attempts.get(), policy.snapshot().unknown());
            assertEquals(0, policy.snapshot().reservedCny().signum());
        }
        System.out.printf("policy throttle protected=%s requests=24 calls=%d p50_ms=%d p95_ms=%d%n",
                policy != null, attempts.get(), durations.get(11), durations.get(22));
        return (int) attempts.get();
    }

    private static final Prompt PROMPT = new Prompt("A short question",
            DeepSeekChatOptions.builder().model("deepseek-flash").maxTokens(100).build());
    private static final ChatResponse TEXT = new ChatResponse(List.of(new Generation(new AssistantMessage("Answer"))));
    private final AiPolicySettings settings = new AiPolicySettings();

    AiPolicyTest() {
        settings.setLedger("");
    }

    @Test
    void reservesBeforeCallingAndSettlesActualUsageOnce() {
        var policy = new AiPolicy(settings);
        var trace = trace(policy);
        var delegate = mock(ChatModel.class);
        var nativeUsage = new DeepSeekApi.Usage(7, 23, 30, new DeepSeekApi.Usage.PromptTokensDetails(4));
        var metadata = ChatResponseMetadata.builder().usage(new DefaultUsage(23, 7, 30, nativeUsage)).build();
        when(delegate.stream(PROMPT)).thenAnswer(call -> Flux.defer(() -> {
            assertTrue(policy.snapshot().reservedCny().signum() > 0);
            assertEquals(0, policy.snapshot().spentCny().signum());
            return Flux.just(new ChatResponse(TEXT.getResults(), metadata));
        }));
        var observed = new ObservedModel(delegate, "quick");

        observed.stream(PROMPT).contextWrite(trace::attach).blockLast(Duration.ofSeconds(3));
        trace.finish();
        assertEquals(0, policy.snapshot().reservedCny().signum());
        var paid = policy.snapshot().spentCny();
        // Same token rates across bands with a twofold peak multiplier.
        assertTrue(paid.compareTo(new BigDecimal("0.00004708")) == 0
                || paid.compareTo(new BigDecimal("0.00009416")) == 0, paid.toPlainString());
        assertEquals(0, policy.snapshot().unknown());
        verify(delegate, times(1)).stream(PROMPT);
    }

    @Test
    void localBudgetAndCallLimitRejectionsDoNotSpendOrCallTheProvider() {
        settings.setDailyCny(BigDecimal.ZERO);
        var policy = new AiPolicy(settings);
        var delegate = mock(ChatModel.class);
        var observed = new ObservedModel(delegate, "quick");
        blocked("budget_exhausted", observed.stream(PROMPT).contextWrite(trace(policy)::attach));
        assertEquals(0, policy.snapshot().spentCny().signum());
        verify(delegate, never()).stream(any(Prompt.class));

        settings.setDailyCny(BigDecimal.ONE);
        settings.setMaxCalls(1);
        var limited = new AiPolicy(settings);
        var trace = trace(limited);
        when(delegate.stream(PROMPT)).thenReturn(Flux.just(TEXT));
        observed.stream(PROMPT).contextWrite(trace::attach).blockLast(Duration.ofSeconds(3));
        var paid = limited.snapshot().spentCny();
        assertTrue(paid.signum() > 0);
        assertEquals(1, limited.snapshot().unknown());
        blocked("call_limit", observed.stream(PROMPT).contextWrite(trace::attach));
        assertEquals(paid, limited.snapshot().spentCny());
        assertEquals(0, limited.snapshot().reservedCny().signum());
        verify(delegate, times(1)).stream(PROMPT);
    }

    @Test
    void firstTextAndIdleTimeoutsSettleUnknownUsageAndEventuallyOpenTheCircuit() {
        settings.setQuickFirstMs(350);
        settings.setIdleMs(350);
        settings.setFailures(2);
        var policy = new AiPolicy(settings);
        var delegate = mock(ChatModel.class);
        when(delegate.stream(PROMPT)).thenReturn(Flux.never(), Flux.just(TEXT).concatWith(Flux.never()));
        var observed = new ObservedModel(delegate, "quick");
        blocked("first_text_timeout", observed.stream(PROMPT).contextWrite(trace(policy)::attach));
        blocked("stream_timeout", observed.stream(PROMPT).contextWrite(trace(policy)::attach));
        assertEquals(2, policy.snapshot().unknown());
        var paid = policy.snapshot().spentCny();
        assertTrue(paid.signum() > 0);
        assertEquals("open", policy.snapshot().state());
        blocked("circuit_open", observed.stream(PROMPT).contextWrite(trace(policy)::attach));
        assertEquals(paid, policy.snapshot().spentCny());
        assertEquals(0, policy.snapshot().reservedCny().signum());
        verify(delegate, times(2)).stream(PROMPT);
    }

    @Test
    void absoluteDeadlineStopsAnActiveStreamAndUnknownPricingStopsBeforeSending() {
        settings.setDeadlineMs(500);
        var policy = new AiPolicy(settings);
        var delegate = mock(ChatModel.class);
        var observed = new ObservedModel(delegate, "quick");
        var unknown = new Prompt("Question",
                DeepSeekChatOptions.builder().model("unknown-model").maxTokens(100).build());
        blocked("price_unknown", observed.stream(unknown).contextWrite(trace(policy)::attach));
        verify(delegate, never()).stream(any(Prompt.class));

        when(delegate.stream(PROMPT)).thenReturn(Flux.just(TEXT).concatWith(Flux.never()));
        blocked("deadline", observed.stream(PROMPT).contextWrite(trace(policy)::attach));
        assertEquals(1, policy.snapshot().unknown());
        assertEquals("closed", policy.snapshot().state());
        verify(delegate, times(1)).stream(PROMPT);
    }

    @Test
    void throttleRetryAfterHoldsAllModesAndOnlyOneConcurrentProbeCanRecover() {
        var clock = new AdvancingClock();
        var circuit = new ProviderCircuit(settings, clock);
        long worker = circuit.enter(), alreadyRunning = circuit.enter();
        var headers = new HttpHeaders();
        headers.set("Retry-After", "40");
        var throttle = WebClientResponseException.create(429, "Too Many Requests", headers, null, null);
        circuit.finish(worker, "rate_limit", throttle);
        circuit.finish(alreadyRunning, "success", null);
        clock.advance(39_999);
        assertEquals("open", circuit.state());
        assertEquals(-1, circuit.enter());

        clock.advance(1);
        assertEquals("half_open", circuit.state());
        var trials = IntStream.range(0, 32).parallel().mapToLong(i -> circuit.enter())
                .filter(stamp -> stamp >= 0).toArray();
        assertEquals(1, trials.length);
        circuit.finish(trials[0], "upstream_5xx", null);
        assertEquals("open", circuit.state());
        clock.advance(settings.getCoolDownMs());
        circuit.finish(circuit.enter(), "success", null);
        assertEquals("closed", circuit.state());
    }

    private static AiTrace trace(AiPolicy policy) {
        var trace = new AiTrace("reader", row -> {}, new AiPricing(Set.of()));
        trace.protect(policy);
        return trace;
    }

    private static void blocked(String reason, Flux<ChatResponse> request) {
        var error = assertThrows(AiPolicy.Blocked.class, () -> request.collectList().block(Duration.ofSeconds(5)));
        assertEquals(reason, error.reason());
    }

    private static final class AdvancingClock extends Clock {
        private final AtomicLong time = new AtomicLong(1_800_000_000_000L);
        void advance(long milliseconds) { time.addAndGet(milliseconds); }
        @Override public Instant instant() { return Instant.ofEpochMilli(time.get()); }
        @Override public ZoneId getZone() { return ZoneId.of("UTC"); }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(instant(), zone); }
    }
}
