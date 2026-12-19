package com.tongji.llm.rag;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.tongji.llm.observe.AiTrace;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/** Verified public Markdown windows. Questions, request identity and answers are never cached. */
final class PublicEvidenceCache {
    private static final int ALGORITHM = 1;
    private static final int MAX_ARTICLE_CHARS = 100_000;
    private final Cache<Key, List<Window>> windows = Caffeine.newBuilder()
            .expireAfterAccess(Duration.ofMinutes(15))
            .maximumWeight(12 * 1024 * 1024)
            .weigher((Key key, List<Window> value) -> {
                int bytes = 192 + 2 * (key.version().length() + key.sha().length());
                for (var window : value) {
                    bytes += 128 + 2 * (window.passage().text().length() + window.section().length());
                }
                return bytes;
            }).build();

    record Window(int offset, ReadingPassage passage, String section) {}
    private record Key(long id, String version, String sha, int algorithm, int width) {}

    void forEach(CommunityLibrary.Article article, int width, AiTrace trace,
                 Consumer<Consumer<Window>> scan, Consumer<Window> visitor) {
        if (article.body().length() > MAX_ARTICLE_CHARS) {
            scan.accept(visitor);
            return;
        }
        var key = new Key(article.row().id(), article.row().version(), article.pageSha(), ALGORITHM, width);
        var present = windows.getIfPresent(key);
        if (present != null) {
            trace.cache("evidence_hit");
            present.forEach(visitor);
            return;
        }
        var computed = new AtomicBoolean();
        var value = windows.get(key, ignored -> {
            computed.set(true);
            var material = new ArrayList<Window>();
            scan.accept(material::add);
            return List.copyOf(material);
        });
        trace.cache(computed.get() ? "evidence_miss" : "evidence_join");
        value.forEach(visitor);
    }
}
