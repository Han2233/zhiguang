package com.tongji.llm.observe;

import com.tongji.llm.dispatch.AiDispatch;
import com.tongji.llm.dispatch.DispatchLimits;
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
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

import java.net.SocketException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AiFaultLoadTest {
    private static final Duration WAIT = Duration.ofSeconds(7);
    private static final List<AiDispatch.Lane> LANES = List.of(
            AiDispatch.Lane.PUBLIC, AiDispatch.Lane.READER, AiDispatch.Lane.SEARCH);

    @Test
    void mixedTrafficRecoversAfterServiceFailureAndProviderCooldown() {
        for (int status : List.of(503, 429)) {
            var fixture = new Fixture(6, 6, 3000);
            var headers = new HttpHeaders();
            if (status == 429) headers.set("Retry-After", "40");
            var reply = WebClientResponseException.create(status, "test outage", headers, null, null);
            var entered = new AtomicInteger();
            var firstWave = Sinks.<Void>empty();
            when(fixture.provider.stream(any(Prompt.class))).thenAnswer(invocation -> {
                if (entered.incrementAndGet() == LANES.size()) firstWave.tryEmitEmpty();
                return firstWave.asMono().thenMany(Flux.error(reply));
            });
            var failed = Flux.range(1, 3).flatMap(i -> fixture.request(i, LANES.get(i - 1), "during outage")
                    .thenReturn("unexpected").onErrorResume(e -> Mono.just(AiTrace.cause(e))))
                    .collectList().block(WAIT);
            assertEquals(3, failed.size());
            assertTrue(failed.stream().allMatch((status == 429 ? "rate_limit" : "upstream_5xx")::equals));
            assertEquals("open", fixture.policy.snapshot().state());
            assertEquals(3, fixture.policy.snapshot().unknown());
            fixture.assertIdle();

            long cooldown = status == 429 ? 40_000 : fixture.settings.getCoolDownMs();
            fixture.clock.advance(cooldown - 1);
            var spend = fixture.policy.snapshot().spentCny();
            assertEquals("circuit_open", reason(fixture.request(8, AiDispatch.Lane.READER, "blocked")));
            assertEquals(spend, fixture.policy.snapshot().spentCny());
            fixture.clock.advance(1);

            var result = Sinks.<ChatResponse>one();
            var probeEntered = Sinks.<Void>empty();
            doAnswer(invocation -> {
                entered.incrementAndGet();
                probeEntered.tryEmitEmpty();
                return result.asMono().flux();
            }).when(fixture.provider).stream(any(Prompt.class));
            var probe = fixture.request(9, AiDispatch.Lane.SEARCH, "probe").toFuture();
            probeEntered.asMono().block(WAIT);
            int rejected = Flux.range(10, 12).concatMap(id -> fixture.request(id, AiDispatch.Lane.READER, "wait")
                    .thenReturn("unexpected").onErrorResume(e -> Mono.just(AiTrace.cause(e))))
                    .filter("circuit_open"::equals).count().block(WAIT).intValue();
            assertEquals(12, rejected);
            assertEquals(4, entered.get());
            result.tryEmitValue(answer("probe"));
            assertEquals(List.of("probe"), Mono.fromFuture(probe).block(WAIT));
            assertEquals("closed", fixture.policy.snapshot().state());
            assertEquals(3, fixture.policy.snapshot().unknown());
            fixture.assertIdle();
            System.out.printf("mixed outage HTTP %d initial_calls=3 local_rejections=%d recovery_probes=1%n",
                    status, rejected + 1);
        }
    }

    @Test
    void midstreamFailuresAndDisconnectReleaseSlotsWithoutCrossingResponses() {
        var fixture = new Fixture(4, 5, 3000);
        var failure = new SocketException("simulated disconnect");
        when(fixture.provider.stream(any(Prompt.class))).thenAnswer(invocation -> {
            Prompt prompt = invocation.getArgument(0);
            String scope = prompt.getInstructions().getFirst().getText();
            return switch (scope) {
                case "public" -> Flux.just(answer(scope));
                case "private" -> Flux.just(text(scope)).concatWith(Flux.never());
                case "reader" -> Flux.just(text(scope)).concatWith(Flux.error(failure));
                case "cancelled" -> Flux.just(text(scope)).concatWith(Flux.never());
                default -> Flux.just(answer(scope));
            };
        });
        var tasks = List.of(
                fixture.stream(1, AiDispatch.Lane.PUBLIC, "public").collectList(),
                fixture.stream(2, AiDispatch.Lane.SEARCH, "private")
                        .onErrorResume(e -> Flux.just(AiTrace.cause(e))).collectList(),
                fixture.stream(3, AiDispatch.Lane.READER, "reader")
                        .onErrorResume(e -> Flux.just(AiTrace.cause(e))).collectList(),
                fixture.stream(4, AiDispatch.Lane.DISCUSSION, "cancelled").take(1).collectList());
        var outputs = Flux.mergeSequential(tasks).collectList().block(WAIT);
        assertEquals(List.of(List.of("public"), List.of("private", "stream_timeout"),
                List.of("reader", "connection"), List.of("cancelled")), outputs);
        assertEquals(3, fixture.policy.snapshot().unknown());
        fixture.assertIdle();
        assertEquals(List.of("reconnected"), fixture.request(4, AiDispatch.Lane.DISCUSSION, "reconnected").block(WAIT));
        assertEquals(3, fixture.policy.snapshot().unknown());
        verify(fixture.provider, times(5)).stream(any(Prompt.class));
        fixture.assertIdle();
        System.out.println("mixed streams=4 normal=1 stalled=1 interrupted=1 cancelled=1 recovery=1 remaining_slots=0");
    }

    @Test
    void fullQueueRejectsAndExpiredQueueNeverSpendsModelBudget() {
        var fixture = new Fixture(1, 1, 250);
        var entered = Sinks.<Void>empty();
        var finish = Sinks.<ChatResponse>one();
        when(fixture.provider.stream(any(Prompt.class))).thenAnswer(invocation -> {
            entered.tryEmitEmpty();
            return finish.asMono().flux();
        });
        var accepted = fixture.request(1, AiDispatch.Lane.PUBLIC, "accepted").toFuture();
        entered.asMono().block(WAIT);
        var queued = fixture.request(2, AiDispatch.Lane.READER, "queued")
                .thenReturn("unexpected").onErrorResume(e -> Mono.just(AiTrace.cause(e))).toFuture();
        assertEquals(1, fixture.dispatch.snapshot().waiting());
        assertEquals("queue_full", reason(fixture.request(3, AiDispatch.Lane.SEARCH, "rejected")));
        assertEquals("queue_timeout", Mono.fromFuture(queued).block(WAIT));
        assertEquals(0, fixture.policy.snapshot().spentCny().signum());
        finish.tryEmitValue(answer("accepted"));
        assertEquals(List.of("accepted"), Mono.fromFuture(accepted).block(WAIT));
        assertEquals(0, fixture.policy.snapshot().unknown());
        verify(fixture.provider).stream(any(Prompt.class));
        fixture.assertIdle();
        System.out.println("mixed overload=3 calls=1 queue_timeout=1 queue_full=1 final_queue=0");
    }

    private static String reason(Mono<?> request) {
        return request.thenReturn("unexpected").onErrorResume(e -> Mono.just(AiTrace.cause(e))).block(WAIT);
    }

    private static ChatResponse text(String value) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage(value))));
    }

    private static ChatResponse answer(String value) {
        var usage = new DeepSeekApi.Usage(7, 23, 30, new DeepSeekApi.Usage.PromptTokensDetails(4));
        var metadata = ChatResponseMetadata.builder().usage(new DefaultUsage(23, 7, 30, usage)).build();
        return new ChatResponse(text(value).getResults(), metadata);
    }

    private static final class Fixture {
        final AiPolicySettings settings = new AiPolicySettings();
        final TestClock clock = new TestClock();
        final AiPolicy policy;
        final AiDispatch dispatch;
        final ChatModel provider = mock(ChatModel.class);
        final ObservedModel model = new ObservedModel(provider, "quick");

        Fixture(int capacity, int queue, int waitMs) {
            var limits = new DispatchLimits();
            limits.setCapacity(capacity);
            limits.setQueueCapacity(queue);
            limits.setWaitMs(waitMs);
            limits.setGlobalBurst(100);
            dispatch = new AiDispatch(limits);
            settings.setLedger("");
            settings.setIdleMs(500);
            policy = new AiPolicy(settings, clock);
        }

        Flux<String> stream(long owner, AiDispatch.Lane lane, String question) {
            var trace = new AiTrace("test", row -> {}, new AiPricing(Set.of()));
            trace.protect(policy);
            var prompt = new Prompt(question,
                    DeepSeekChatOptions.builder().model("deepseek-flash").maxTokens(100).build());
            return dispatch.stream(lane, owner, null, () -> model.stream(prompt))
                    .map(response -> response.getResult().getOutput().getText())
                    .contextWrite(trace::attach);
        }

        Mono<List<String>> request(long owner, AiDispatch.Lane lane, String question) {
            return stream(owner, lane, question).collectList();
        }

        void assertIdle() {
            var state = dispatch.snapshot();
            assertEquals(0, state.running());
            assertEquals(0, state.waiting());
            assertEquals(0, state.models());
            assertEquals(0, state.modelWaiting());
            assertEquals(0, policy.snapshot().reservedCny().signum());
        }
    }

    private static final class TestClock extends Clock {
        private final AtomicLong millis = new AtomicLong(1_800_000_000_000L);
        void advance(long durationMs) { millis.addAndGet(durationMs); }
        @Override public Instant instant() { return Instant.ofEpochMilli(millis.get()); }
        @Override public ZoneId getZone() { return ZoneId.of("UTC"); }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(instant(), zone); }
    }
}
