package com.tongji.comment;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.tongji.comment.DiscussionStore.Snapshot;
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
    private final DiscussionStore store;
    private final DiscussionWriter writer;
    private final Semaphore slots = new Semaphore(2);
    private final Cache<Snapshot, Result> cache = Caffeine.newBuilder()
            .maximumSize(128).expireAfterWrite(Duration.ofMinutes(5)).build();

    record Result(long total, int sampled, String generatedAt, String mode, List<Point> points) {}

    Result summarize(long postId) {
        Snapshot snapshot = store.read(postId);
        if (snapshot.entries().isEmpty()) return result(snapshot, "empty", List.of());
        if (snapshot.entries().size() == 1) return excerpts(snapshot);
        Result cached = cache.getIfPresent(snapshot);
        if (cached != null) return cached;

        // Share one model call per snapshot, without holding a database connection.
        Result current = cache.get(snapshot, this::generate);
        if (!snapshot.equals(store.read(postId))) {
            cache.invalidate(snapshot);
            throw new CommentStore.Problem(HttpStatus.CONFLICT, "评论有更新，请重新查看总结。");
        }
        return current;
    }

    private Result generate(Snapshot snapshot) {
        if (!slots.tryAcquire()) throw new CommentStore.Problem(HttpStatus.TOO_MANY_REQUESTS, "知光有点忙，请稍后再试。");
        try {
            List<Point> points = writer.summarize(snapshot.entries());
            return points.isEmpty() ? excerpts(snapshot) : result(snapshot, "summary", points);
        } finally {
            slots.release();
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
