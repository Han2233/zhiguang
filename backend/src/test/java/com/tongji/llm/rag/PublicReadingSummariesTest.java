package com.tongji.llm.rag;

import com.tongji.llm.observe.AiTrace;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class PublicReadingSummariesTest {
    private static final String SHORT = "这篇文章的要点是什么？";
    private static final ReadingEvent CLAIM = new ReadingEvent("claim", "答案", "已核对的原话", 1, 1);
    private final PublicReadingSummaries cache = new PublicReadingSummaries();
    private final PublicReadingSummaries.Key key = PublicReadingSummaries.key("v1", "sha", "flash", false, true, SHORT);
    private final AiTrace trace = AiTrace.current();
    private final AtomicInteger calls = new AtomicInteger();

    private Flux<ReadingEvent> read(Flux<ReadingEvent> work, Runnable verify) {
        return cache.read(key, trace, verify, () -> {
            calls.incrementAndGet();
            return work;
        });
    }

    @Test
    void overlappingReadersOnlyShareCompletedCitationsAndRecheckIndividually() throws Exception {
        var stream = Sinks.many().unicast().<ReadingEvent>onBackpressureBuffer();
        var first = read(stream.asFlux(), () -> {}).collectList().toFuture();
        stream.tryEmitNext(ReadingEvent.message("delta", "草稿")).orThrow();
        var checks = new AtomicInteger();
        var others = IntStream.range(1, 60).parallel().mapToObj(i ->
                read(Flux.error(new AssertionError()), checks::incrementAndGet).collectList().toFuture()).toList();
        stream.tryEmitNext(CLAIM).orThrow();
        assertTrue(others.stream().noneMatch(CompletableFuture::isDone));
        others.getFirst().cancel(true);
        stream.tryEmitComplete().orThrow();
        assertEquals(2, first.join().size());
        for (var other : others.subList(1, others.size())) {
            assertEquals(List.of(CLAIM), other.get(5, TimeUnit.SECONDS));
        }
        assertEquals(58 * 2, checks.get());
        assertEquals(1, calls.get());
        assertThrows(IllegalStateException.class, () -> read(Flux.empty(), () -> {
            throw new IllegalStateException("article withdrawn");
        }).blockLast(Duration.ofSeconds(2)));
    }

    @Test
    void cancelledOwnerLeavesOnlyOneReplacement() throws Exception {
        var first = read(Flux.never(), () -> {}).subscribe();
        var others = IntStream.range(0, 2).mapToObj(i ->
                read(Flux.just(CLAIM), () -> {}).collectList().toFuture()).toList();
        first.dispose();
        for (var other : others) assertEquals(List.of(CLAIM), other.get(4, TimeUnit.SECONDS));
        assertEquals(2, calls.get());
    }

    @Test
    void errorsCancellationsAndFallbacksCannotPoisonTheNextRead() {
        var aborted = read(Flux.just(CLAIM).concatWith(Flux.never()), () -> {}).subscribe();
        aborted.dispose();
        assertThrows(IllegalArgumentException.class, () -> read(Flux.just(CLAIM)
                .concatWith(Flux.error(new IllegalArgumentException())), () -> {}).blockLast());
        for (String kind : List.of("error", "insufficient", "discard", "explanation")) {
            read(Flux.just(ReadingEvent.message(kind, "无效")), () -> {}).blockLast();
        }
        assertEquals(CLAIM, read(Flux.just(CLAIM), () -> {}).blockLast());
        assertEquals(CLAIM, read(Flux.empty(), () -> {}).blockLast());
        assertEquals(7, calls.get());
    }

    @Test
    void truncatedDraftWithValidReviewDeliversClaimsToAllCurrentReadersButIsNeverStored() {
        var ownerTrace = mock(AiTrace.class);
        when(ownerTrace.reusable()).thenReturn(false);
        var work = Sinks.many().unicast().<ReadingEvent>onBackpressureBuffer();
        var owner = cache.read(key, ownerTrace, () -> {}, work::asFlux).collectList().toFuture();
        var waiting = IntStream.range(0, 5).mapToObj(i ->
                read(Flux.error(new AssertionError()), () -> {}).collectList().toFuture()).toList();
        work.tryEmitNext(ReadingEvent.message("delta", "unfinished")).orThrow();
        work.tryEmitNext(CLAIM).orThrow();
        work.tryEmitComplete().orThrow();
        assertEquals(CLAIM, owner.join().getLast());
        for (var result : waiting) assertEquals(List.of(CLAIM), result.orTimeout(4, TimeUnit.SECONDS).join());
        assertEquals(0, calls.get());
        read(Flux.just(CLAIM), () -> {}).blockLast();
        assertEquals(1, calls.get());
    }

    @Test
    void invalidGenerationDoesNotTriggerAnAutomaticRetryPerWaiter() {
        var work = Sinks.many().unicast().<ReadingEvent>onBackpressureBuffer();
        var owner = read(work.asFlux(), () -> {}).collectList().toFuture();
        var waiting = read(Flux.just(CLAIM), () -> {}).collectList().toFuture();
        work.tryEmitNext(ReadingEvent.message("insufficient", "无法确认")).orThrow();
        work.tryEmitComplete().orThrow();
        assertEquals("insufficient", owner.join().getFirst().type());
        assertThrows(java.util.concurrent.CompletionException.class, waiting::join);
        assertEquals(1, calls.get());
        assertEquals(CLAIM, read(Flux.just(CLAIM), () -> {}).blockLast());
        assertEquals(2, calls.get());
    }

    @Test
    void keyRequiresAnExactPresetAndIncludesVersionAndModel() {
        assertNull(PublicReadingSummaries.key("v1", "sha", "flash", false, true, SHORT + "记得我上次说的。"));
        assertNull(PublicReadingSummaries.key("v1", "sha", "flash", true, true, SHORT));
        assertNotNull(PublicReadingSummaries.key("v1", "sha", "flash", true, true, "请概括这篇文章的核心内容，保留重要条件和结尾的补充。"));
        assertNotEquals(key, PublicReadingSummaries.key("v2", "sha", "flash", false, true, SHORT));
        assertNotEquals(key, PublicReadingSummaries.key("v1", "sha2", "flash", false, true, SHORT));
        assertNotEquals(key, PublicReadingSummaries.key("v1", "sha", "pro", false, true, SHORT));
        assertNotEquals(key, PublicReadingSummaries.key("v1", "sha", "flash", false, false, SHORT));
    }
}
