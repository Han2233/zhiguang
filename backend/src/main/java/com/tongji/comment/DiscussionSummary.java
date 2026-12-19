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

    private record Cached(Snapshot snapshot, Result result) {}

    record Result(long total, int sampled, String generatedAt, String mode, List<Point> points) {}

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
        Cached cached = cache.getIfPresent(version);
        if (cached != null) {
            if (trace.time("verify", () -> store.matches(cached.snapshot()))) return cached.result();
            cache.asMap().remove(version, cached);
        }
        Cached current = cache.get(version, this::generate);
        // Recheck after waiting, including callers that shared another request's generation.
        if (!trace.time("verify", () -> version.equals(store.version(postId)) && store.matches(current.snapshot()))) {
            cache.asMap().remove(version, current);
            throw changed();
        }
        return current.result();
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
            if (snapshot.entries().isEmpty()) return new Cached(snapshot, result(snapshot, "empty", List.of()));
            if (snapshot.entries().size() == 1) return new Cached(snapshot, excerpts(snapshot));
            List<Point> points = writer.summarize(snapshot.entries());
            return new Cached(snapshot, points.isEmpty() ? excerpts(snapshot) : result(snapshot, "summary", points));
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
