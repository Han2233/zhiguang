package com.tongji.comment;

import com.tongji.llm.dispatch.AiDispatch;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.tongji.comment.DiscussionStore.Snapshot;
import com.tongji.comment.DiscussionStore.Version;
import com.tongji.llm.observe.AiTrace;
import com.tongji.llm.rag.DiscussionWriter;
import com.tongji.llm.rag.DiscussionWriter.Entry;
import com.tongji.llm.rag.DiscussionWriter.Point;
import com.tongji.llm.rag.DiscussionWriter.Source;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;

@Service
@RequiredArgsConstructor
class DiscussionSummary {
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private AiDispatch dispatch;
    private final DiscussionStore store;
    private final DiscussionWriter writer;
    private final Semaphore slots = new Semaphore(2);
    private final Cache<Version, Cached> cache = Caffeine.newBuilder()
            .maximumSize(128).expireAfterWrite(Duration.ofMinutes(5)).build();

    private final ConcurrentHashMap<Version, CompletableFuture<Cached>> inFlight = new ConcurrentHashMap<>();

    private record Cached(Snapshot snapshot, Result result, boolean cacheable) {}

    record Result(long total, int sampled, String generatedAt, String mode, List<Point> points) {
        @com.fasterxml.jackson.annotation.JsonProperty("degraded")
        public boolean degraded() { return sampled > 1 && "quotes".equals(mode); }
    }

    Result summarize(long postId) {
        if (dispatch == null) return load(postId);
        try {
            return dispatch.blocking(AiDispatch.Lane.DISCUSSION, AiDispatch.account(), () -> load(postId));
        } catch (AiDispatch.Busy busy) {
            throw new CommentStore.Problem(HttpStatus.TOO_MANY_REQUESTS, busy.getMessage());
        }
    }

    private Result load(long postId) {
        // Check visibility even on cache hits. Only a miss scans the whole candidate pool.
        var trace = AiTrace.current();
        Version version = trace.time("retrieval", () -> store.version(postId));
        Cached cached = findValid(postId, version, trace);
        if (cached != null) return cached.result();

        var mine = new CompletableFuture<Cached>();
        var existing = inFlight.putIfAbsent(version, mine);
        if (existing != null) {
            trace.cache("summary_join");
            Cached shared = trace.time("cache_wait", () -> await(existing));
            verify(postId, version, shared, trace);
            if (!shared.cacheable()) trace.outcome("fallback", "none");
            return shared.result();
        }

        try {
            // A previous generation can complete between the first lookup and ownership.
            cached = findValid(postId, version, trace);
            if (cached == null) {
                trace.cache("summary_miss");
                cached = generate(version);
                verify(postId, version, cached, trace);
                if (cached.cacheable() && trace.reusable()) cache.put(version, cached);
            }
            mine.complete(cached);
            return cached.result();
        } catch (RuntimeException | Error failure) {
            mine.completeExceptionally(failure);
            throw failure;
        } finally {
            inFlight.remove(version, mine);
        }
    }

    private Cached findValid(long postId, Version version, AiTrace trace) {
        Cached cached = cache.getIfPresent(version);
        if (cached == null) return null;
        if (trace.time("verify", () -> version.equals(store.version(postId)) && store.matches(cached.snapshot()))) {
            trace.cache("summary_hit");
            return cached;
        }
        cache.asMap().remove(version, cached);
        return null;
    }

    private void verify(long postId, Version version, Cached cached, AiTrace trace) {
        if (!trace.time("verify", () -> version.equals(store.version(postId)) && store.matches(cached.snapshot()))) {
            cache.asMap().remove(version, cached);
            throw changed();
        }
    }

    private static Cached await(CompletableFuture<Cached> existing) {
        try {
            return existing.get(AiTrace.current().remainingMs(45_000L), TimeUnit.MILLISECONDS);
        } catch (TimeoutException timeout) {
            AiTrace.current().outcome("busy", "cache_timeout");
            throw new CommentStore.Problem(HttpStatus.SERVICE_UNAVAILABLE, "评论总结还在生成，请稍后再试。");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            AiTrace.current().outcome("cancelled", "downstream");
            throw new CommentStore.Problem(HttpStatus.SERVICE_UNAVAILABLE, "已停止等待评论总结。");
        } catch (ExecutionException failure) {
            if (failure.getCause() instanceof RuntimeException runtime) throw runtime;
            if (failure.getCause() instanceof Error error) throw error;
            throw new IllegalStateException(failure);
        }
    }

    private static CommentStore.Problem changed() {
        return new CommentStore.Problem(HttpStatus.CONFLICT, "评论有更新，请重新查看总结。");
    }

    private Cached generate(Version version) {
        if (dispatch == null && !slots.tryAcquire()) {
            AiTrace.current().outcome("busy", "capacity");
            throw new CommentStore.Problem(HttpStatus.TOO_MANY_REQUESTS, "知光有点忙，请稍后再试。");
        }
        try {
            Snapshot snapshot = AiTrace.current().time("retrieval", () -> store.read(version.postId()));
            if (!version.equals(snapshot.version())) throw changed();
            if (snapshot.entries().isEmpty()) return new Cached(snapshot, result(snapshot, "empty", List.of()), true);
            if (snapshot.entries().size() == 1) return new Cached(snapshot, excerpts(snapshot), true);
            List<Point> points = writer.summarize(snapshot.entries());
            if (points.isEmpty()) return new Cached(snapshot, excerpts(snapshot), false);
            return new Cached(snapshot, result(snapshot, "summary", List.copyOf(points)), true);
        } finally {
            if (dispatch == null) slots.release();
        }
    }

    private static Result excerpts(Snapshot snapshot) {
        return result(snapshot, "quotes", snapshot.entries().reversed().stream().limit(3)
                .map(DiscussionSummary::excerpt).toList());
    }

    private static Point excerpt(Entry entry) {
        String body = entry.body();
        int length = Math.min(body.codePointCount(0, body.length()), 76);
        String quote = body.substring(0, body.offsetByCodePoints(0, length));
        return new Point(entry.isAuthor() ? "author" : "reader", "",
                List.of(new Source(entry.id(), quote, entry.isAuthor())));
    }

    private static Result result(Snapshot snapshot, String mode, List<Point> points) {
        return new Result(snapshot.version().total(), snapshot.entries().size(), Instant.now().toString(), mode, points);
    }
}
