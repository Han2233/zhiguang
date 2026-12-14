package com.tongji.llm.rag;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.tongji.knowpost.cache.PublicFeedRevision;
import com.tongji.knowpost.mapper.KnowPostMapper;
import com.tongji.knowpost.model.CommunitySource;
import com.tongji.llm.rag.CommunityRanker.Entry;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;

/** Bounded lexical retrieval for the small community. Ranking text is never used as evidence. */
@Component
@RequiredArgsConstructor
class CommunityLibrary {
    static final int POOL_LIMIT = 300;
    private static final int SEARCH_CHARS = 32_000;
    private final KnowPostMapper posts;
    private final PublicFeedRevision revisions;
    private final ArticleBodyReader reader;
    private final Cache<String, String> rankingText = Caffeine.newBuilder()
            .expireAfterWrite(Duration.ofMinutes(15))
            .maximumWeight(5_000_000)
            .weigher((String key, String value) -> key.length() + value.length()).build();

    record Article(CommunitySource row, String pageSha, String body) {}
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
        List<CommunitySource> pool = current(null);
        List<CommunitySource> recent = pool.subList(0, Math.min(pool.size(), POOL_LIMIT));
        return Flux.fromIterable(recent)
                .flatMapSequential(row -> Mono.fromCallable(() -> candidate(row))
                        .subscribeOn(Schedulers.boundedElastic()), 4, 1)
                .collectList()
                .map(entries -> {
                    var ranked = new ArrayList<>(CommunityRanker.rank(question, entries, 3));
                    Long extra = CommunityRanker.referenced(ranked, entries);
                    if (extra != null) ranked.add(extra);
                    var byId = recent.stream().collect(Collectors.toMap(CommunitySource::id, Function.identity()));
                    return new Selection(ranked.stream().map(byId::get).toList(), entries.size() < pool.size());
                });
    }

    private Entry candidate(CommunitySource row) {
        String body;
        try {
            body = rankingText.get(row.version(), key -> {
                String raw = reader.read(row.contentUrl(), row.contentSha256());
                return raw.substring(0, Math.min(raw.length(), SEARCH_CHARS));
            });
        } catch (RuntimeException unavailable) {
            // A failed read is not cached. Only discovery may skip an unavailable document.
            return null;
        }
        if (body == null || body.isBlank()) return null;
        return new Entry(row.id(), row.title(), Objects.toString(row.tags(), "") + " "
                + Objects.toString(row.description(), ""), body);
    }

    /** Re-read the selected objects and verify their bytes even on a warm ranking cache. */
    Mono<List<Article>> read(List<CommunitySource> selection) {
        return Flux.fromIterable(selection)
                .flatMapSequential(row -> Mono.fromCallable(() -> {
                    String raw;
                    try {
                        raw = reader.read(row.contentUrl(), row.contentSha256());
                    } catch (RuntimeException failed) {
                        throw new SourceChanged();
                    }
                    if (raw.isBlank()) throw new SourceChanged();
                    return new Article(row, ArticleBodyReader.sha256(raw.getBytes(StandardCharsets.UTF_8)),
                            ReadingPassage.normalize(raw));
                }).subscribeOn(Schedulers.boundedElastic()), 4, 1)
                .collectList();
    }
}
