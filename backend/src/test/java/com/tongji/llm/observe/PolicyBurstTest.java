package com.tongji.llm.observe;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.comment.PrivateCommentSource;
import com.tongji.knowpost.cache.PublicFeedRevision;
import com.tongji.knowpost.mapper.KnowPostMapper;
import com.tongji.knowpost.model.KnowPostSource;
import com.tongji.llm.dispatch.AiDispatch;
import com.tongji.llm.rag.ArticleBodyReader;
import com.tongji.llm.rag.RagIndexService;
import com.tongji.llm.rag.RagQueryService;
import com.tongji.llm.rag.ReadingEvent;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.deepseek.api.DeepSeekApi;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class PolicyBurstTest {
    // -Dpolicy.slowReplay=true replays the observed 20s stall with the real 5s first-text budget.
    private static final boolean FULL = Boolean.getBoolean("policy.slowReplay");
    private static final int USERS = 12;
    private static final String BODY = "到柜台取号。屏幕叫到号码后再领取材料。";
    private static final String ANSWER = "{\"text\":\"先到柜台取号。\",\"block\":1,\"quote\":\"" + BODY + "\"}\n";

    @Test
    void boundsWaitForTwelveReadersSharingOneSlowGeneration() throws Exception {
        var baseline = new Fixture(false);
        var control = baseline.burst();
        assertEquals(USERS, control.full());
        assertEquals(0, control.excerpts());
        assertEquals(1, baseline.calls.get());

        var protectedFixture = new Fixture(true);
        var protectedResult = protectedFixture.burst();
        assertEquals(0, protectedResult.full());
        assertEquals(USERS, protectedResult.excerpts());
        assertEquals(1, protectedFixture.calls.get());
        assertTrue(protectedResult.p95() < control.p95(), () -> "%s versus %s".formatted(protectedResult, control));

        // Reuse an original account so this also tests account release and a cache miss after fallback.
        protectedFixture.slow.set(false);
        assertTrue(protectedFixture.read(1).full());
        assertEquals(2, protectedFixture.calls.get());
        assertTrue(protectedFixture.read(1).full());
        assertEquals(2, protectedFixture.calls.get());
        protectedFixture.assertIdle();
    }

    @Test
    void withdrawnSourceCannotSupplyAFallbackEvenAfterReadingTheBody() throws Exception {
        var fixture = new Fixture(true);
        fixture.withdrawOnSend.set(true);
        var result = fixture.read(1);
        assertTrue(result.has("error"));
        assertFalse(result.has("excerpt"));
        assertFalse(result.has("claim"));
        assertFalse(result.has("done"));
        assertEquals("source_changed", fixture.traces.getFirst().reason());
        fixture.assertIdle();
    }

    @Test
    void specificLongSummaryUsesVerifiedExcerptsOnProviderTimeout() throws Exception {
        String condition = "末班电车夜间十一点停运，节假日除外。";
        String article = ("导览手册。\n\n").repeat(1200) + condition;
        var fixture = new Fixture(true, article);
        fixture.custom = Flux.error(new java.net.SocketTimeoutException());
        String question = "请概括结尾讲的末班电车停运时间和限制。";
        var result = fixture.read(1, question, true);
        assertFalse(result.has("claim"));
        assertTrue(result.has("done"));
        assertTrue(result.events().stream().anyMatch(event -> "excerpt".equals(event.type())
                && event.quote().contains(condition)));
        assertEquals("fallback", fixture.traces.getFirst().outcome());

        var unsigned = fixture.read(1, question, false);
        assertTrue(unsigned.has("error"));
        assertFalse(unsigned.has("excerpt"));
        fixture.assertIdle();
    }

    @Test
    void threeCompleteClaimsAllowFinalUsageButNeverWaitIndefinitelyOrExposeAFourth() throws Exception {
        for (boolean stalled : List.of(false, true)) {
            var fixture = new Fixture(true);
            var body = ANSWER + ANSWER.replace("先到", "先去") + ANSWER.replace("先到", "请到");
            var three = new ChatResponse(List.of(new Generation(new AssistantMessage(body))));
            var extra = new ChatResponse(List.of(new Generation(new AssistantMessage(ANSWER.replace("先到", "多余")))));
            var usage = new DeepSeekApi.Usage(7, 23, 30, new DeepSeekApi.Usage.PromptTokensDetails(4));
            var last = new ChatResponse(List.of(new Generation(new AssistantMessage(""))),
                    ChatResponseMetadata.builder().usage(new DefaultUsage(23, 7, 30, usage)).build());
            fixture.custom = Flux.just(three, extra).concatWith(stalled ? Mono.never()
                    : Mono.delay(Duration.ofMillis(160)).thenReturn(last));
            var result = fixture.read(1);
            assertTrue(result.full());
            assertEquals(3, result.events().stream().filter(e -> e.type().equals("claim")).count());
            assertFalse(result.events().stream().anyMatch(e -> e.text() != null && e.text().contains("多余")));
            assertTrue(result.ms() < 2500);
            var call = fixture.traces.getFirst().calls().getFirst();
            assertEquals(stalled, call.costCny() == null);
            assertEquals(stalled ? 1 : 0, fixture.policy.snapshot().unknown());
            fixture.assertIdle();
        }
    }

    private record Outcome(long ms, List<ReadingEvent> events) {
        boolean full() { return has("claim") && has("done") && !has("error"); }
        boolean excerpt() {
            return !has("claim") && has("done") && !has("error") && events.stream().anyMatch(event ->
                    "excerpt".equals(event.type()) && "原文摘录".equals(event.text())
                    && event.quote() != null && !event.quote().isBlank() && BODY.contains(event.quote())
                    && Integer.valueOf(1).equals(event.line()) && Integer.valueOf(1).equals(event.endLine()));
        }
        boolean has(String type) { return events.stream().anyMatch(event -> type.equals(event.type())); }
    }

    private record Burst(long full, long excerpts, long failures, long p50, long p95) {}

    private static final class Fixture {
        final AiDispatch dispatch = new AiDispatch();
        final AtomicBoolean slow = new AtomicBoolean(true);
        final AtomicBoolean withdrawOnSend = new AtomicBoolean();
        final AtomicInteger calls = new AtomicInteger();
        final List<AiTrace.Request> traces = new CopyOnWriteArrayList<>();
        final String sha;
        final RagQueryService service;
        final AiPolicy policy;
        volatile Flux<ChatResponse> custom;

        Fixture(boolean protect) throws Exception {
            this(protect, BODY);
        }

        Fixture(boolean protect, String article) throws Exception {
            sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(article.getBytes(StandardCharsets.UTF_8)));
            var settings = new AiPolicySettings();
            settings.setLedger("");
            if (!FULL) settings.setQuickFirstMs(350);
            policy = protect ? new AiPolicy(settings) : null;
            var posts = mock(KnowPostMapper.class);
            var reader = mock(ArticleBodyReader.class);
            when(posts.hasFeedVersionTable()).thenReturn(true);
            when(posts.findSourceById(eq(1L), anyBoolean())).thenReturn(
                    new KnowPostSource(1L, 2L, "published", "public", "取号", "article-1", sha, "etag", 1L));
            when(reader.read("article-1", sha)).thenReturn(article);
            var model = mock(ChatModel.class);
            when(model.stream(any(Prompt.class))).thenAnswer(invocation ->
                    custom != null ? custom : Mono.defer(() -> {
                        calls.incrementAndGet();
                        if (withdrawOnSend.get()) {
                            when(posts.findSourceById(eq(1L), anyBoolean())).thenReturn(null);
                            return Mono.<ChatResponse>error(new java.net.SocketTimeoutException());
                        }
                        var response = new ChatResponse(List.of(new Generation(new AssistantMessage(ANSWER))));
                        if (!slow.get()) return Mono.just(response);
                        return Mono.delay(Duration.ofMillis(FULL ? 20_000 : 1_500)).thenReturn(response);
                    }).flux());
            var chat = ObservedModel.client(model, "quick");
            service = new RagQueryService(mock(VectorStore.class), chat, mock(RagIndexService.class), posts,
                    new PublicFeedRevision(posts), reader, new ObjectMapper(), mock(PrivateCommentSource.class));
            ReflectionTestUtils.setField(service, "dispatch", dispatch);
            ReflectionTestUtils.setField(service, "focusedClient", chat);
        }

        Outcome read(long owner) {
            return read(owner, "这篇文章的要点是什么？", true);
        }

        Outcome read(long owner, String question, boolean signed) {
            long start = System.nanoTime();
            var trace = new AiTrace("reader", traces::add, new AiPricing(Set.of()));
            if (policy != null) trace.protect(policy);
            List<ReadingEvent> events;
            try (var scope = trace.bind()) {
                events = service.answerForReader(1L, question, signed ? sha : null, true, List.of(), null)
                        .contextWrite(ctx -> ctx.put(RagQueryService.READER_OWNER, owner))
                        .collectList().block(Duration.ofSeconds(35));
            } finally {
                trace.finish();
            }
            return new Outcome(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start), events);
        }

        Burst burst() throws Exception {
            var ready = new CyclicBarrier(USERS);
            List<Outcome> outcomes = new ArrayList<>();
            try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
                List<Future<Outcome>> tasks = new ArrayList<>();
                for (long account = 1; account <= USERS; account++) {
                    long owner = account;
                    tasks.add(workers.submit(() -> {
                        ready.await(5, TimeUnit.SECONDS);
                        return read(owner);
                    }));
                }
                for (var task : tasks) outcomes.add(task.get(37, TimeUnit.SECONDS));
            }
            long full = outcomes.stream().filter(Outcome::full).count();
            long excerpts = outcomes.stream().filter(Outcome::excerpt).count();
            var times = outcomes.stream().map(Outcome::ms).sorted().toList();
            var result = new Burst(full, excerpts, USERS - full - excerpts, times.get((USERS - 1) / 2),
                    times.get((int) Math.ceil(USERS * .95) - 1));
            assertEquals(USERS, traces.size());
            assertEquals(calls.get(), traces.stream().mapToInt(t -> t.calls().size()).sum());
            assertIdle();
            System.out.printf("policy burst protected=%s full=%d excerpts=%d failures=%d calls=%d p50_ms=%d p95_ms=%d%n",
                    policy != null, result.full(), result.excerpts(), result.failures(), calls.get(), result.p50(), result.p95());
            return result;
        }

        void assertIdle() {
            var state = dispatch.snapshot();
            assertEquals(0, state.running());
            assertEquals(0, state.waiting());
            assertEquals(0, state.models());
            assertEquals(0, state.modelWaiting());
        }
    }
}
