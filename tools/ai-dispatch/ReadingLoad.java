package com.tongji.llm.rag;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.comment.PrivateCommentSource;
import com.tongji.knowpost.cache.PublicFeedRevision;
import com.tongji.knowpost.mapper.KnowPostMapper;
import com.tongji.knowpost.model.KnowPostSource;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.vectorstore.VectorStore;
import reactor.core.publisher.Flux;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.stream.Collectors;
import static org.mockito.Mockito.*;

public class ReadingLoad {
    static final ObjectMapper JSON = new ObjectMapper();
    static final Duration WAIT = Duration.ofSeconds(20);
    static final String SHA = "0".repeat(64);

    static class Fixture {
        final int dbMs = Integer.getInteger("mock.db.ms", 15);
        final AtomicInteger reads = new AtomicInteger();
        final AtomicInteger active = new AtomicInteger();
        final AtomicInteger peak = new AtomicInteger();
        final AtomicInteger cancelled = new AtomicInteger();
        final AtomicLong revoked = new AtomicLong();
        final AtomicBoolean failModel = new AtomicBoolean();
        final RagQueryService service;

        Fixture(int chunks, long tokenMs, boolean hang) {
            var posts = mock(KnowPostMapper.class);
            var chat = mock(ChatClient.class);
            var reader = mock(ArticleBodyReader.class);
            when(posts.hasFeedVersionTable()).thenReturn(true);
            when(posts.findSourceById(anyLong(), anyBoolean())).thenAnswer(call -> {
                long id = call.getArgument(0);
                reads.incrementAndGet();
                if (dbMs > 0) Thread.sleep(dbMs);
                return new KnowPostSource(id, 10L, "published", id == revoked.get() ? "private" : "public",
                        "取号", "article-" + id, SHA, "etag", 1L);
            });
            when(reader.read(anyString(), eq(SHA))).thenAnswer(call -> quote(call.getArgument(0)));
            when(chat.prompt()).thenAnswer(_call -> {
                var request = mock(ChatClient.ChatClientRequestSpec.class, RETURNS_SELF);
                var stream = mock(ChatClient.StreamResponseSpec.class);
                var input = new AtomicReference<String>();
                when(request.user(anyString())).thenAnswer(call -> {
                    input.set(call.getArgument(0));
                    return request;
                });
                when(request.stream()).thenReturn(stream);
                when(stream.content()).thenAnswer(call -> Flux.defer(() -> {
                    peak.accumulateAndGet(active.incrementAndGet(), Math::max);
                    try {
                        var prompt = JSON.readTree(input.get());
                        String evidence = prompt.path("passages").get(0).path("content").asText();
                        var parts = new ArrayList<String>();
                        parts.add("{\"text\":\"请先取号并查看");
                        for (int i = 1; i < chunks; i++) parts.add("屏幕。");
                        parts.add("\",\"block\":1,\"quote\":\"" + evidence + "\"}\n");
                        Flux<String> tokens = Flux.fromIterable(parts);
                        if (tokenMs > 0) tokens = tokens.delayElements(Duration.ofMillis(tokenMs));
                        if (failModel.get()) tokens = Flux.error(new IllegalStateException("provider-detail-must-stay-private"));
                        return (hang ? tokens.concatWith(Flux.<String>never()) : tokens)
                                .doOnCancel(cancelled::incrementAndGet)
                                .doFinally(_signal -> active.decrementAndGet());
                    } catch (Exception e) {
                        active.decrementAndGet();
                        return Flux.error(e);
                    }
                }));
                return request;
            });
            service = new RagQueryService(mock(VectorStore.class), chat, mock(RagIndexService.class), posts,
                    new PublicFeedRevision(posts), reader, JSON, mock(PrivateCommentSource.class));
            if (Boolean.getBoolean("dispatch.enabled")) {
                try {
                    var dispatch = Class.forName("com.tongji.llm.dispatch.AiDispatch").getDeclaredConstructor();
                    dispatch.setAccessible(true);
                    var field = RagQueryService.class.getDeclaredField("dispatch");
                    field.setAccessible(true);
                    field.set(service, dispatch.newInstance());
                } catch (ReflectiveOperationException exception) {
                    throw new AssertionError("Candidate scheduler was not connected", exception);
                }
            }
        }

        Flux<ReadingEvent> ask(long id) {
            return ask(id, id);
        }

        Flux<ReadingEvent> ask(long id, long owner) {
            return service.answerForReader(id, "原文说要怎么取号？", null, true, List.of("提问者-" + id), null)
                    .contextWrite(ctx -> ctx.put("zhiguang.reader.owner", owner));
        }
    }

    static String quote(String url) {
        return url + "的用户请先到柜台取号。";
    }

    record Result(long id, long firstMs, long endMs, List<ReadingEvent> events) {}
    static long elapsed(long since) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - since);
    }

    static Result run(Fixture fixture, long id) {
        long start = System.nanoTime();
        var first = new AtomicLong(-1);
        var events = fixture.ask(id).doOnNext(event -> {
            if ("delta".equals(event.type()) || "claim".equals(event.type())) {
                first.compareAndSet(-1, elapsed(start));
            }
        }).collectList().block(WAIT);
        return new Result(id, first.get(), elapsed(start), events);
    }

    static boolean ended(Result result, String type) {
        return type.equals(result.events().getLast().type());
    }

    static long percentile(List<Long> samples, double rank) {
        if (samples.isEmpty()) return -1;
        return samples.stream().sorted().toList().get((int) Math.ceil(rank * samples.size()) - 1);
    }

    static void burst(int count, long spacingMs) throws Exception {
        var fixture = new Fixture(10, 70, false);
        var start = new CountDownLatch(1);
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var tasks = new ArrayList<Future<Result>>();
            for (long id = 1; id <= count; id++) {
                long request = id;
                tasks.add(workers.submit(() -> {
                    start.await();
                    if (spacingMs > 0) Thread.sleep((request - 1) * spacingMs);
                    return run(fixture, request);
                }));
            }
            start.countDown();
            var results = new ArrayList<Result>();
            for (var task : tasks) results.add(task.get(25, TimeUnit.SECONDS));
            var done = results.stream().filter(r -> ended(r, "done")).toList();
            long busy = results.stream().filter(r -> ended(r, "error")
                    && (r.events().getLast().text().contains("同时提问")
                    || r.events().getLast().text().contains("提问的人有点多")
                    || r.events().getLast().text().contains("提问有点快"))).count();
            long matching = done.stream().filter(r -> r.events().stream().anyMatch(e -> "claim".equals(e.type())
                    && quote("article-" + r.id()).equals(e.quote()))).count();
            if (matching != done.size()) throw new AssertionError("Cross-request source mismatch");
            until(() -> fixture.active.get() == 0);
            System.out.printf("burst users=%d spacing_ms=%d done=%d busy=%d other=%d reads=%d peak_model=%d matching=%d p95_first_ms=%d p95_end_ms=%d%n",
                    count, spacingMs, done.size(), busy, count - busy - done.size(), fixture.reads.get(),
                    fixture.peak.get(), matching, percentile(done.stream().map(Result::firstMs).toList(), .95),
                    percentile(done.stream().map(Result::endMs).toList(), .95));
            var errors = results.stream().filter(r -> ended(r, "error"))
                    .collect(Collectors.groupingBy(r -> r.events().getLast().text(), TreeMap::new, Collectors.counting()));
            if (!errors.isEmpty()) System.out.printf("burst_error_messages users=%d messages=%s%n", count, errors);
        }
    }

    static void until(java.util.function.BooleanSupplier condition) throws Exception {
        long start = System.nanoTime();
        while (!condition.getAsBoolean() && elapsed(start) < 5000) Thread.sleep(5);
        if (!condition.getAsBoolean()) throw new AssertionError("Condition timed out");
    }

    static void cancelAndReplace() throws Exception {
        var fixture = new Fixture(1, 0, true);
        var a = fixture.ask(1).subscribe();
        var b = fixture.ask(2).subscribe();
        var c = fixture.ask(3).subscribe();
        try {
            until(() -> fixture.active.get() == 3);
            String blocked = fixture.ask(4).filter(e -> "error".equals(e.type())).blockFirst(WAIT).type();
            long start = System.nanoTime();
            b.dispose();
            until(() -> fixture.active.get() == 2);
            var replacement = fixture.ask(4).subscribe();
            try {
                until(() -> fixture.active.get() == 3);
                System.out.printf("cancel fourth_first_event=%s replacement_started_ms=%d upstream_cancels=%d%n",
                        blocked, elapsed(start), fixture.cancelled.get());
            } finally {
                replacement.dispose();
            }
        } finally {
            a.dispose();
            b.dispose();
            c.dispose();
        }
        until(() -> fixture.active.get() == 0);
        System.out.printf("cancel final_active=%d upstream_cancels=%d%n", fixture.active.get(), fixture.cancelled.get());
    }

    static void sameOwner() throws Exception {
        var fixture = new Fixture(1, 0, true);
        var initial = fixture.ask(1, 77).subscribe();
        try {
            until(() -> fixture.active.get() == 1);
            var firstEvent = new AtomicReference<ReadingEvent>();
            var terminal = new AtomicReference<ReadingEvent>();
            var second = fixture.ask(2, 77).subscribe(e -> {
                firstEvent.compareAndSet(null, e);
                if ("error".equals(e.type()) || "done".equals(e.type())) terminal.set(e);
            });
            try {
                until(() -> terminal.get() != null || fixture.active.get() == 2);
                int sameOwnerActive = fixture.active.get();
                var separate = fixture.ask(3, 78).subscribe();
                try {
                    until(() -> fixture.active.get() > sameOwnerActive);
                    System.out.printf("same_owner second_first_event=%s second_terminal=%s same_owner_active=%d with_separate_owner=%d%n",
                            firstEvent.get().type(), terminal.get() == null ? "none" : terminal.get().text(),
                            sameOwnerActive, fixture.active.get());
                } finally {
                    separate.dispose();
                }
            } finally {
                second.dispose();
            }
        } finally {
            initial.dispose();
        }
    }

    static void queuedRequests() throws Exception {
        var fixture = new Fixture(1, 0, true);
        var active = List.of(fixture.ask(1).subscribe(), fixture.ask(2).subscribe(), fixture.ask(3).subscribe());
        try {
            until(() -> fixture.active.get() == 3);
            long started = System.nanoTime();
            var attempts = new ArrayList<CompletableFuture<ReadingEvent>>();
            var times = new ArrayList<AtomicLong>();
            for (long id = 4; id <= 8; id++) {
                var elapsed = new AtomicLong(-1);
                times.add(elapsed);
                attempts.add(fixture.ask(id).filter(e -> "error".equals(e.type()) || "done".equals(e.type())).next().doOnNext(e -> elapsed.set(elapsed(started))).toFuture());
            }
            for (int i = 0; i < attempts.size(); i++) {
                var event = attempts.get(i).get(15, TimeUnit.SECONDS);
                System.out.printf("hold_queue contender=%d terminal=%s elapsed_ms=%d message=%s%n",
                        i + 1, event.type(), times.get(i).get(), event.text());
            }
            System.out.printf("hold_queue active_models=%d peak_models=%d%n", fixture.active.get(), fixture.peak.get());
        } finally {
            active.forEach(reactor.core.Disposable::dispose);
        }
    }

    static void cancelWhileWaiting() throws Exception {
        var fixture = new Fixture(1, 0, true);
        var active = List.of(fixture.ask(1).subscribe(), fixture.ask(2).subscribe(), fixture.ask(3).subscribe());
        try {
            until(() -> fixture.active.get() == 3);
            int reads = fixture.reads.get();
            var waiter = fixture.ask(4, 77).subscribe();
            waiter.dispose();
            active.getFirst().dispose();
            var next = fixture.ask(5, 77).subscribe();
            try {
                until(() -> fixture.active.get() == 3 && fixture.reads.get() > reads);
                System.out.printf("cancel_waiter same_account_replacement=true active=%d%n", fixture.active.get());
            } finally {
                next.dispose();
            }
        } finally {
            active.forEach(reactor.core.Disposable::dispose);
        }
        until(() -> fixture.active.get() == 0);
    }

    static void modelFailure() throws Exception {
        var fixture = new Fixture(10, 70, false);
        fixture.failModel.set(true);
        var failure = run(fixture, 1);
        until(() -> fixture.active.get() == 0);
        fixture.failModel.set(false);
        var retry = run(fixture, 2);
        System.out.printf("provider_failure terminal=%s detail_exposed=%s retry_terminal=%s active=%d%n",
                failure.events().getLast().type(), failure.events().toString().contains("provider-detail"),
                retry.events().getLast().type(), fixture.active.get());
    }

    public static void main(String[] args) throws Exception {
        run(new Fixture(1, 0, false), 1);
        int cadence = Integer.getInteger("mock.model.ms", 65);
        System.out.printf("config db_ms=%d model_cadence_ms=%d%n", Integer.getInteger("mock.db.ms", 15), cadence);
        for (int n : new int[]{1, 10, 50, 100}) {
            var fixture = new Fixture(n, cadence, false);
            var result = run(fixture, 1);
            long deltas = result.events().stream().filter(e -> "delta".equals(e.type())).count();
            System.out.printf("stream increments=%d deltas=%d reads=%d first_ms=%d end_ms=%d terminal=%s%n",
                    n, deltas, fixture.reads.get(), result.firstMs(), result.endMs(), result.events().getLast().type());
        }
        for (int n : new int[]{1, 12, 60}) burst(n, 0);
        burst(60, 250);
        cancelAndReplace();
        cancelWhileWaiting();
        modelFailure();
        sameOwner();
        queuedRequests();
        var fixture = new Fixture(10, 70, false);
        AtomicInteger deltas = new AtomicInteger();
        var events = fixture.ask(1).doOnNext(e -> {
            if ("delta".equals(e.type()) && deltas.incrementAndGet() == 1) fixture.revoked.set(1);
        }).collectList().block(WAIT);
        System.out.printf("revoke deltas_before_terminal=%d reads=%d terminal=%s message=%s%n",
                deltas.get(), fixture.reads.get(), events.getLast().type(), events.getLast().text());
    }
}
