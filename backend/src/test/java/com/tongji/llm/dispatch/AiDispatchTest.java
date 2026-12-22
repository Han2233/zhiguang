package com.tongji.llm.dispatch;

import com.tongji.llm.dispatch.AiDispatch.Busy;
import com.tongji.llm.observe.ObservedModel;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import reactor.core.publisher.Flux;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static com.tongji.llm.dispatch.AiDispatch.Lane.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AiDispatchTest {
    private final DispatchLimits limits = new DispatchLimits();
    private final AtomicLong now = new AtomicLong();

    private static void empty(AiDispatch d) {
        var snapshot = d.snapshot();
        assertEquals(0, snapshot.running());
        assertEquals(0, snapshot.waiting());
        assertEquals(0, snapshot.models());
        assertEquals(0, snapshot.modelWaiting());
    }

    @Test
    void lendingKeepsASearchSeatAndReturnsBorrowedCapacityToOtherWaitingPools() {
        for (int extra = 0; extra <= 2; extra++) {
            limits.setReaderExtraSlots(extra);
            var d = new AiDispatch(limits);
            var readers = java.util.stream.LongStream.range(1, 7)
                    .mapToObj(id -> d.stream(READER, id, null, Flux::never).subscribe()).toList();
            assertEquals(3 + extra, d.snapshot().running());
            assertEquals(3 - extra, d.snapshot().waiting());
            var search = d.stream(SEARCH, 7L, null, Flux::never).subscribe();
            assertEquals(4 + extra, d.snapshot().running());
            var order = new ArrayList<String>();
            var batch = d.stream(WRITING, 8L, null, () -> {
                order.add("batch");
                return Flux.never();
            }).subscribe();
            readers.getFirst().dispose();
            assertEquals(List.of("batch"), order);
            assertTrue(d.snapshot().running() <= 6);
            search.dispose();
            batch.dispose();
            readers.forEach(reactor.core.Disposable::dispose);
            empty(d);
        }
    }

    @Test
    void searchAndOverviewCanShareOneExtraSeatAndYieldToOrdinarySeats() {
        var d = new AiDispatch(limits);
        var search = d.stream(SEARCH, 1L, null, Flux::never).subscribe();
        var overview = d.stream(OVERVIEW, 2L, null, Flux::never).subscribe();
        var extra = d.stream(OVERVIEW, 3L, null, Flux::never).subscribe();
        var started = new ArrayList<String>();
        var nextSearch = d.stream(SEARCH, 4L, null, () -> {
            started.add("search");
            return Flux.never();
        }).subscribe();
        assertEquals(3, d.snapshot().running());
        assertEquals(1, d.snapshot().waiting());

        var readers = java.util.stream.LongStream.range(5, 8)
                .mapToObj(id -> d.stream(READER, id, null, Flux::never).subscribe()).toList();
        var writing = d.stream(WRITING, 8L, null, () -> {
            started.add("writing");
            return Flux.never();
        }).subscribe();
        assertEquals(6, d.snapshot().running());
        assertEquals(2, d.snapshot().waiting());
        search.dispose();
        assertEquals(List.of("writing"), started);
        assertEquals(6, d.snapshot().running());
        assertEquals(1, d.snapshot().waiting());

        readers.forEach(reactor.core.Disposable::dispose);
        overview.dispose();
        extra.dispose();
        nextSearch.dispose();
        writing.dispose();
        empty(d);
    }

    @Test
    void aFollowerCanTradeSeatsWithAnIndependentReaderEvenAtQueueLimit() {
        limits.setCapacity(2);
        limits.setQueueCapacity(1);
        var d = new AiDispatch(limits);
        var leader = d.stream(READER, 1L, null, Flux::never).subscribe();
        var result = reactor.core.publisher.Sinks.<String>one();
        var park = reactor.core.publisher.Sinks.empty();
        var follower = d.stream(READER, 2L, null,
                () -> park.asMono().then(AiDispatch.waitForSummary(result.asMono())).flux()).single().toFuture();
        var independent = d.stream(READER, 3L, null, () -> Flux.just("separate")).single().toFuture();
        assertEquals(1, d.snapshot().waiting());
        park.tryEmitEmpty().orThrow();
        assertTrue(independent.isDone());
        assertEquals("separate", independent.join());
        assertEquals(1, d.snapshot().waiting());
        assertEquals(1, d.snapshot().running());
        assertEquals("account_busy", assertThrows(Busy.class, () -> d.blocking(SEARCH, 2L, () -> 1)).reason());
        result.tryEmitValue("checked").orThrow();
        assertEquals("checked", follower.join());
        leader.dispose();
        empty(d);
    }

    @Test
    void parkedReadersDoNotOverflowTheQueueWhenNobodyCanTakeTheirSeat() {
        limits.setCapacity(2);
        limits.setQueueCapacity(1);
        var d = new AiDispatch(limits);
        var shared = reactor.core.publisher.Sinks.<String>one();
        var first = d.stream(READER, 1L, null, () -> AiDispatch.waitForSummary(shared.asMono()).flux()).subscribe();
        var second = d.stream(READER, 2L, null, () -> AiDispatch.waitForSummary(shared.asMono()).flux()).subscribe();
        assertEquals(1, d.snapshot().waiting());
        assertEquals(1, d.snapshot().running());
        shared.tryEmitValue("verified").orThrow();
        first.dispose();
        second.dispose();
        empty(d);
    }

    @Test
    void sharedWaitReleasesItsSeatButRetainsTheAccountAndQueueBoundUntilResume() {
        limits.setCapacity(1);
        limits.setQueueCapacity(1);
        limits.setAccountBurst(1);
        var d = new AiDispatch(limits, now::get);
        var shared = reactor.core.publisher.Sinks.<String>one();
        var waiting = d.stream(READER, 1L, null, () -> AiDispatch.waitForSummary(shared.asMono()).flux())
                .single().toFuture();
        assertEquals(0, d.snapshot().running());
        assertEquals(1, d.snapshot().waiting());
        assertEquals("account_busy", assertThrows(Busy.class, () -> d.blocking(SEARCH, 1L, () -> 1)).reason());
        var active = d.stream(READER, 2L, null, Flux::never).subscribe();
        assertEquals("queue_full", assertThrows(Busy.class, () -> d.blocking(READER, 3L, () -> 1)).reason());
        now.addAndGet(Duration.ofSeconds(12).toNanos());
        shared.tryEmitValue("verified").orThrow();
        assertFalse(waiting.isDone());
        assertEquals(1, d.snapshot().waiting());
        active.dispose();
        assertEquals("verified", waiting.join());
        empty(d);
    }

    @Test
    void cancellingWhileSharingOrReenteringFreesOwnerAndWaitingSlot() {
        for (int i = 0; i < 100; i++) {
            var d = new AiDispatch(limits);
            var shared = reactor.core.publisher.Sinks.<String>one();
            var wait = d.stream(READER, 1L, null, () -> AiDispatch.waitForSummary(shared.asMono()).flux()).subscribe();
            var others = java.util.stream.LongStream.range(2, 5)
                    .mapToObj(id -> d.stream(READER, id, null, Flux::never).subscribe()).toList();
            var racing = CompletableFuture.runAsync(() -> shared.tryEmitEmpty());
            wait.dispose();
            racing.join();
            others.forEach(reactor.core.Disposable::dispose);
            empty(d);
        }
    }

    @Test
    void priorityIsStableAndAnOlderBatchEventuallyGoesFirst() {
        limits.setCapacity(1);
        var d = new AiDispatch(limits, now::get);
        var order = new ArrayList<String>();
        var occupied = d.stream(READER, 1L, null, Flux::never).subscribe();
        d.stream(OVERVIEW, 2L, null, () -> Flux.just("batch")).subscribe(order::add);
        d.stream(SEARCH, 3L, null, () -> Flux.just("first")).subscribe(order::add);
        d.stream(READER, 4L, null, () -> Flux.just("second")).subscribe(order::add);
        now.addAndGet(Duration.ofMillis(1500).toNanos());
        d.stream(SEARCH, 5L, null, () -> Flux.just("later")).subscribe(order::add);
        occupied.dispose();
        assertEquals(List.of("first", "second", "batch", "later"), order);
        empty(d);
    }

    @Test
    void leavesAnInteractiveSeatAndSkipsBlockedPools() {
        limits.setCapacity(3);
        var d = new AiDispatch(limits);
        var a = d.stream(OVERVIEW, 1L, null, Flux::never).subscribe();
        var b = d.stream(OVERVIEW, 2L, null, Flux::never).subscribe();
        var waiting = d.stream(SEARCH, 3L, null, Flux::never).subscribe();
        var background = d.stream(WRITING, 4L, null, Flux::never).subscribe();
        assertEquals(2, d.snapshot().waiting());
        assertEquals("ok", d.stream(READER, 5L, null, () -> Flux.just("ok")).blockLast());
        a.dispose();
        assertEquals(0, d.snapshot().waiting());
        assertEquals(3, d.snapshot().running());
        b.dispose(); waiting.dispose(); background.dispose();
        empty(d);
    }

    @Test
    void cancellationOfQueuedRequestRestoresOwnerAndSpaceAndDoesNotRunWork() {
        limits.setCapacity(1);
        limits.setQueueCapacity(1);
        var d = new AiDispatch(limits);
        var events = new ArrayList<String>();
        var first = d.stream(READER, 1L, null, Flux::never).subscribe();
        var waiting = d.stream(SEARCH, 2L, "wait", () -> Flux.just("bad")).subscribe(events::add);
        assertEquals("account_busy", assertThrows(Busy.class, () -> d.blocking(WRITING, 2L, () -> 3)).reason());
        assertEquals("queue_full", assertThrows(Busy.class, () -> d.blocking(WRITING, 3L, () -> 4)).reason());
        waiting.dispose();
        d.stream(SEARCH, 2L, null, () -> Flux.just("replacement")).subscribe(events::add);
        first.dispose();
        assertEquals(List.of("wait", "replacement"), events);
        empty(d);
    }

    @Test
    void timedOutQueueWorkIsNeverInvokedAndModelTimeoutIsIndependent() {
        limits.setCapacity(2);
        limits.setModelCapacity(1);
        limits.setWaitMs(60);
        limits.setModelWaitMs(60);
        var d = new AiDispatch(limits);
        var holding = d.stream(READER, 1L, null,
                () -> Flux.deferContextual(ctx -> AiDispatch.model(ctx, Flux::never))).subscribe();
        var waiting = d.stream(SEARCH, 2L, null, Flux::never).subscribe();
        assertEquals("queue_timeout", assertThrows(Busy.class, () ->
                d.stream(READER, 3L, null, () -> Flux.just("bad")).blockLast()).reason());
        waiting.dispose();
        assertEquals("model_queue_timeout", assertThrows(Busy.class, () ->
                d.blocking(WRITING, 3L, () -> AiDispatch.modelCall(() -> 1))).reason());
        assertEquals(2, d.snapshot().timedOut());
        holding.dispose();
        assertEquals(1, d.blocking(WRITING, 3L, () -> AiDispatch.modelCall(() -> 1)));
        empty(d);
    }

    @Test
    void perAccountAndProcessBucketsRefillAndAnonymousTrafficIsSeparate() {
        limits.setAccountBurst(1);
        limits.setGlobalBurst(3);
        limits.setGlobalPerMinute(60);
        var d = new AiDispatch(limits, now::get);
        assertEquals(1, d.blocking(WRITING, 11L, () -> 1));
        assertEquals("rate_limit", assertThrows(Busy.class, () -> d.blocking(DISCUSSION, 11L, () -> 2)).reason());
        var guest = d.stream(READER, null, null, Flux::never).subscribe();
        assertEquals("guest_busy", assertThrows(Busy.class, () -> d.blocking(DISCUSSION, null, () -> 1)).reason());
        assertEquals(1, d.blocking(WRITING, 12L, () -> 1));
        assertEquals("global_limit", assertThrows(Busy.class, () -> d.blocking(WRITING, 13L, () -> 1)).reason());
        now.addAndGet(Duration.ofSeconds(5).toNanos());
        assertEquals(1, d.blocking(WRITING, 11L, () -> 1));
        assertEquals(1, d.blocking(WRITING, 13L, () -> 1));
        assertEquals(2, d.snapshot().throttled());
        guest.dispose();
        empty(d);
    }

    @Test
    void actualChatModelBoundarySharesSeatsAcrossStreamWorkerAndSynchronousCallsWithoutTracing() throws Exception {
        limits.setModelCapacity(1);
        var d = new AiDispatch(limits);
        var client = mock(ChatModel.class);
        var model = new ObservedModel(client, "quick");
        var prompt = new Prompt("sample");
        var answer = mock(ChatResponse.class);
        when(client.stream(prompt)).thenReturn(Flux.never(), Flux.just(answer));
        when(client.call(prompt)).thenReturn(answer);
        var hold = d.stream(READER, 1L, null, () -> model.stream(prompt)).subscribe();
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var worker = executor.submit(() -> d.blocking(PUBLIC, null,
                    () -> model.stream(prompt).contextWrite(AiDispatch::attach).blockLast()));
            var writer = executor.submit(() -> d.blocking(WRITING, 2L, () -> model.call(prompt)));
            long deadline = System.nanoTime() + Duration.ofSeconds(2).toNanos();
            while (d.snapshot().modelWaiting() != 2 && System.nanoTime() < deadline) Thread.sleep(3);
            assertEquals(2, d.snapshot().modelWaiting());
            verify(client, times(1)).stream(prompt);
            verify(client, never()).call(prompt);
            hold.dispose();
            assertSame(answer, writer.get(2, TimeUnit.SECONDS));
            assertSame(answer, worker.get(2, TimeUnit.SECONDS));
        } finally { hold.dispose(); }
        empty(d);
    }

    @Test
    void failedModelReleasesBeforeRetryAndNoPermitIsHeldWhileRetrieving() {
        limits.setModelCapacity(1);
        var d = new AiDispatch(limits);
        var tries = new AtomicInteger();
        var result = d.stream(SEARCH, 7L, null, () -> Flux.deferContextual(ctx -> {
            assertEquals(0, d.snapshot().models());
            return AiDispatch.model(ctx, () -> {
                assertEquals(1, d.snapshot().models());
                if (tries.incrementAndGet() == 1) return Flux.error(new IllegalStateException("test"));
                return Flux.just("ok");
            });
        }).retry(1)).blockLast();
        assertEquals("ok", result);
        assertEquals(2, tries.get());
        assertThrows(IllegalArgumentException.class, () -> d.blocking(WRITING, 7L,
                () -> AiDispatch.modelCall(() -> { throw new IllegalArgumentException(); })));
        assertEquals(0, AiDispatch.modelCall(() -> d.snapshot().models()));
        empty(d);
    }

    @Test
    void simultaneousPromotionAndCancellationCannotLoseOrDuplicateASeat() throws Exception {
        limits.setCapacity(1);
        limits.setGlobalBurst(1000);
        var d = new AiDispatch(limits);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (long i = 1; i <= 100; i++) {
                var a = d.stream(READER, i, null, Flux::never).subscribe();
                var b = d.stream(SEARCH, i + 100L, null, Flux::never).subscribe();
                var gate = new CountDownLatch(1);
                var one = pool.submit(() -> { gate.await(); a.dispose(); return true; });
                var two = pool.submit(() -> { gate.await(); b.dispose(); return true; });
                gate.countDown();
                one.get(2, TimeUnit.SECONDS);
                two.get(2, TimeUnit.SECONDS);
                empty(d);
            }
        }
    }

    @Test
    void switchingOffDispatchRestoresTheLegacyAdmissions() {
        for (boolean enabled : List.of(true, false)) {
            try (var context = new org.springframework.context.annotation.AnnotationConfigApplicationContext()) {
                org.springframework.test.context.support.TestPropertySourceUtils.addInlinedPropertiesToEnvironment(
                        context, "zhiguang.ai.dispatch.enabled=" + enabled, "zhiguang.ai.dispatch.capacity=4");
                org.springframework.boot.context.properties.ConfigurationPropertiesBindingPostProcessor.register(context);
                context.register(DispatchLimits.class, AiDispatch.class);
                context.refresh();
                assertEquals(enabled ? 1 : 0, context.getBeansOfType(AiDispatch.class).size());
                if (enabled) assertEquals(4, context.getBean(AiDispatch.class).snapshot().capacity());
            }
        }
    }

    @Test
    void cancelledModelWaiterNeverReachesTheProvider() {
        limits.setModelCapacity(1);
        var d = new AiDispatch(limits);
        var calls = new AtomicInteger();
        var held = d.stream(SEARCH, 1L, null,
                () -> Flux.deferContextual(ctx -> AiDispatch.model(ctx, Flux::never))).subscribe();
        var next = d.stream(READER, 2L, null, () -> Flux.deferContextual(ctx ->
                AiDispatch.model(ctx, () -> Flux.just(calls.incrementAndGet())))).subscribe();
        assertEquals(1, d.snapshot().modelWaiting());
        next.dispose();
        assertEquals(0, d.snapshot().modelWaiting());
        held.dispose();
        assertEquals(0, calls.get());
        empty(d);
    }
}
