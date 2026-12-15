package com.tongji.llm.rag;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.ElasticsearchException;
import co.elastic.clients.elasticsearch._types.SortOrder;
import co.elastic.clients.elasticsearch.core.SearchRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.List;
import java.util.Optional;

/** Search across the public index; only untrusted numeric hints leave this layer. */
@Component
@RequiredArgsConstructor
@Slf4j
class CommunityRecall {
    static final int CANDIDATES = 24;
    private final ElasticsearchClient es;

    static SearchRequest request(String query) {
        String topic = CommunityRanker.topic(query);
        return SearchRequest.of(s -> s.index("zhiguang_content_index")
                .size(CANDIDATES).source(source -> source.fetch(false))
                .timeout("3s").trackTotalHits(t -> t.enabled(false))
                .query(q -> q.bool(b -> b
                        .filter(f -> f.term(t -> t.field("status").value("published")))
                        .must(m -> m.multiMatch(mm -> mm.query(topic.isBlank() ? query : topic)
                                .fields("title^4", "description^2", "tags^2", "body")))))
                .sort(sort -> sort.score(score -> score.order(SortOrder.Desc)))
                .sort(sort -> sort.field(f -> f.field("content_id").order(SortOrder.Asc))));
    }

    Optional<List<Long>> find(String query) {
        try {
            var result = es.search(request(query), Void.class);
            if (result.timedOut() || result.shards().failed().intValue() != 0) {
                return Optional.empty();
            }
            return Optional.of(result.hits().hits().stream()
                    .map(hit -> hit.id()).filter(id -> id != null && id.matches("[1-9][0-9]{0,18}"))
                    .map(Long::parseLong).distinct().limit(CANDIDATES).toList());
        } catch (IOException | ElasticsearchException | IllegalArgumentException unavailable) {
            log.warn("Full index unavailable, using bounded local recall ({})", unavailable.getClass().getSimpleName());
            return Optional.empty();
        }
    }
}
