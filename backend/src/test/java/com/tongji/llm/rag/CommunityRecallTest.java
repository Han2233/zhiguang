package com.tongji.llm.rag;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch.core.SearchRequest;
import co.elastic.clients.elasticsearch.core.SearchResponse;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class CommunityRecallTest {
    private final ElasticsearchClient es = mock(ElasticsearchClient.class);
    private final CommunityRecall recall = new CommunityRecall(es);

    @Test
    void requestsOnlyPublishedIdsAndMatchesBodyAsWellAsTitle() {
        var request = CommunityRecall.request("请总结这 50 篇关于「机场接驳」的知文，整理共同发现。");
        assertEquals(List.of("zhiguang_content_index"), request.index());
        assertEquals(24, request.size());
        assertFalse(request.source().fetch());
        var query = request.query().bool();
        assertEquals("published", query.filter().getFirst().term().value().stringValue());
        var match = query.must().getFirst().multiMatch();
        assertEquals("机场接驳", match.query());
        assertTrue(match.fields().containsAll(List.of("title^4", "body")));
    }

    @Test
    void returnsDistinctNumericIdsInOrderAndRejectsIncompleteResults() throws Exception {
        var call = when(es.search(any(SearchRequest.class), eq(Void.class)));
        call.thenReturn(response(false, 0)).thenReturn(response(true, 0)).thenReturn(response(false, 1))
                .thenThrow(new IOException("offline"));
        assertEquals(Optional.of(List.of(450L, 4L)), recall.find("机场接驳"));
        for (int i = 0; i < 3; i++) assertTrue(recall.find("机场接驳").isEmpty());
    }

    private static SearchResponse<Void> response(boolean timeout, int failed) {
        return SearchResponse.of(r -> r.took(3).timedOut(timeout)
                .shards(s -> s.total(2).failed(failed).successful(2 - failed))
                .hits(h -> h.hits(a -> a.index("test").id("450")).hits(a -> a.index("test").id("4"))
                        .hits(a -> a.index("test").id("not-a-post")).hits(a -> a.index("test").id("4"))));
    }
}
