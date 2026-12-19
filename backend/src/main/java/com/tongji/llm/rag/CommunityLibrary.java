package com.tongji.llm.rag;

import com.tongji.llm.observe.AiTrace;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.tongji.knowpost.cache.PublicFeedRevision;
import com.tongji.knowpost.mapper.KnowPostMapper;
import com.tongji.knowpost.model.CommunitySource;
import com.tongji.llm.rag.CommunityRanker.Entry;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.beans.factory.annotation.Value;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.function.Function;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/** The search index proposes IDs. Only current, verified public objects may supply evidence. */
@Component
@RequiredArgsConstructor
class CommunityLibrary {
    static final int POOL_LIMIT = 300;
    private final KnowPostMapper posts;
    private final PublicFeedRevision revisions;
    private final ArticleBodyReader reader;
    private final CommunityRecall recall;
    private final Cache<String, String> rankingText = Caffeine.newBuilder()
            .expireAfterWrite(Duration.ofMinutes(15))
            .maximumWeight(5_000_000)
            .weigher((String key, String value) -> key.length() + value.length()).build();

    private final PublicEvidenceCache evidence = new PublicEvidenceCache();

    @Value("${zhiguang.ai.cache.enabled:true}")
    private boolean cacheEnabled = true;

    record Article(CommunitySource row, String pageSha, String body, PublicEvidenceCache evidence, AiTrace trace) {
        Article(CommunitySource row, String pageSha, String body) {
            this(row, pageSha, body, null, null);
        }

        void forEachWindow(int width, Consumer<Consumer<PublicEvidenceCache.Window>> scan,
                           Consumer<PublicEvidenceCache.Window> visitor) {
            if (evidence == null) scan.accept(visitor);
            else evidence.forEach(this, width, trace, scan, visitor);
        }

        @Override public final boolean equals(Object other) {
            return other instanceof Article article && Objects.equals(row, article.row)
                    && Objects.equals(pageSha, article.pageSha) && Objects.equals(body, article.body);
        }

        @Override public final int hashCode() {
            return 31 * (31 * Objects.hashCode(row) + Objects.hashCode(pageSha)) + Objects.hashCode(body);
        }
    }
    record Selection(List<CommunitySource> rows, boolean partial) {}
    static final class SourceChanged extends RuntimeException {}

    List<CommunitySource> current(List<Long> ids) {
        var rows = posts.assistantSources(ids, revisions.supportsSourceRevision());
        if (ids == null) return rows;
        var byId = rows.stream().collect(Collectors.toMap(CommunitySource::id, Function.identity()));
        if (ids.isEmpty() || !byId.keySet().equals(new HashSet<>(ids))) throw new SourceChanged();
        return ids.stream().map(byId::get).toList();
    }

    void verify(List<CommunitySource> expected) {
        if (!current(expected.stream().map(CommunitySource::id).toList()).equals(expected)) {
            throw new SourceChanged();
        }
    }

    Mono<Selection> discover(String question) {
        return Mono.defer(() -> {
            var hits = recall.find(question);
            if (hits.isPresent()) {
                // A healthy no-match should not trigger hundreds of object-store reads.
                List<Long> ids = hits.get();
                if (ids.isEmpty()) return Mono.just(new Selection(List.of(), false));
                // A stale search hit must never expose a private, draft, or deleted row.
                var eligible = posts.assistantSources(ids, revisions.supportsSourceRevision());
                return rank(question, eligible, eligible.size() != ids.size(), ids);
            }
            // A failed ES request can still use the bounded legacy pool.
            List<CommunitySource> pool = current(null);
            return rank(question, pool.subList(0, Math.min(pool.size(), POOL_LIMIT)), pool.size() > POOL_LIMIT, List.of());
        }).subscribeOn(Schedulers.boundedElastic());
    }

    private Mono<Selection> rank(String question, List<CommunitySource> candidates, boolean partial, List<Long> recallOrder) {
        return Flux.fromIterable(candidates)
                .flatMap(row -> Mono.fromCallable(() -> candidate(row, question))
                        .subscribeOn(Schedulers.boundedElastic()), 4, 1)
                .collectList()
                .map(entries -> {
                    var ranked = CommunityRanker.candidates(question, entries, recallOrder);
                    var byId = candidates.stream().collect(Collectors.toMap(CommunitySource::id, Function.identity()));
                    return new Selection(ranked.stream().map(byId::get).toList(), partial || entries.size() < candidates.size());
                });
    }

    private Entry candidate(CommunitySource row, String question) {
        String body;
        try {
            body = rankingText.get(row.version(), key -> reader.read(row.contentUrl(), row.contentSha256()));
        } catch (RuntimeException unavailable) {
            // A failed read is not cached. Only discovery may skip an unavailable document.
            return null;
        }
        if (body == null || body.isBlank()) return null;
        // Bound working memory on long posts without discarding their tail. Candidate snippets
        // are query-specific and are never used for publication or cached as the complete body.
        if (body.length() > 16_000) {
            var article = new Article(row, "", ReadingPassage.normalize(body));
            body = CommunityEvidence.select(List.of(article), question).blocks().stream()
                    .map(block -> block.passage().text()).collect(Collectors.joining("\n"));
        }
        return new Entry(row.id(), row.title(), Objects.toString(row.tags(), "") + " "
                + Objects.toString(row.description(), ""), body);
    }

    /** Re-read the selected objects and verify their bytes even on a warm ranking cache. */
    Mono<List<Article>> read(List<CommunitySource> selection) {
        return AiTrace.timed("read", Mono.deferContextual(context -> Flux.fromIterable(selection)
                .flatMapSequential(row -> Mono.fromCallable(() -> {
                    String raw;
                    try {
                        raw = reader.read(row.contentUrl(), row.contentSha256());
                    } catch (RuntimeException failed) {
                        throw new SourceChanged();
                    }
                    if (raw.isBlank()) throw new SourceChanged();
                    return new Article(row, ArticleBodyReader.sha256(raw.getBytes(StandardCharsets.UTF_8)),
                            ReadingPassage.normalize(raw), cacheEnabled ? evidence : null, AiTrace.from(context));
                }).subscribeOn(Schedulers.boundedElastic()), 4, 1)
                .collectList()));
    }
}
