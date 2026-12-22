package com.tongji.search.service;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.FieldValue;
import co.elastic.clients.elasticsearch.core.SearchRequest;
import co.elastic.clients.elasticsearch.core.SearchResponse;
import co.elastic.clients.elasticsearch.core.search.Hit;
import co.elastic.clients.util.ObjectBuilder;
import com.tongji.counter.service.CounterService;
import com.tongji.knowpost.api.dto.FeedItemResponse;
import com.tongji.search.service.impl.SearchServiceImpl;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.LongStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class SearchCursorTest {
    @Test
    @SuppressWarnings({"rawtypes", "unchecked"})
    void loadsViewerActionsOnceForThePageAndKeepsIndexedCounts() throws Exception {
        var es = mock(ElasticsearchClient.class);
        var counters = mock(CounterService.class);
        List<Hit<Map>> hits = List.of(
                Hit.<Map>of(h -> h.index("fixture").id("2").source(
                        Map.of("content_id", "2", "like_count", 7, "favorite_count", 3))),
                Hit.<Map>of(h -> h.index("fixture").id("1").source(Map.of("content_id", "1"))),
                Hit.<Map>of(h -> h.index("fixture").id("no-source")));
        when(es.search(any(Function.class), eq(Map.class))).thenReturn(
                SearchResponse.<Map>of(r -> r.took(1).timedOut(false)
                        .shards(s -> s.total(1).successful(1).failed(0)).hits(h -> h.hits(hits))));
        when(counters.getViewerActionsBatch("knowpost", List.of("2", "1"), 42L))
                .thenReturn(Map.of("2", new CounterService.ViewerActions(true, false),
                        "1", new CounterService.ViewerActions(false, true)));

        var search = new SearchServiceImpl(es, counters);
        var signedIn = search.search("知识", 20, null, null, 42L).items();
        assertEquals(List.of("2", "1"), signedIn.stream().map(FeedItemResponse::id).toList());
        assertTrue(signedIn.get(0).liked());
        assertFalse(signedIn.get(0).faved());
        assertFalse(signedIn.get(1).liked());
        assertTrue(signedIn.get(1).faved());
        assertEquals(7L, signedIn.get(0).likeCount());
        assertEquals(3L, signedIn.get(0).favoriteCount());

        var guest = search.search("知识", 20, null, null, null).items();
        assertTrue(guest.stream().noneMatch(item -> item.liked() || item.faved()));
        verify(counters).getViewerActionsBatch("knowpost", List.of("2", "1"), 42L);
        verifyNoMoreInteractions(counters);

        when(counters.getViewerActionsBatch("knowpost", List.of("2", "1"), 99L))
                .thenThrow(new org.springframework.data.redis.RedisConnectionFailureException("offline"));
        var offline = search.search("知识", 20, null, null, 99L).items();
        assertEquals(List.of("2", "1"), offline.stream().map(FeedItemResponse::id).toList());
        assertEquals(7L, offline.getFirst().likeCount());
        assertNull(offline.getFirst().liked());
        assertNull(offline.getFirst().faved());
        assertNull(search.search("知识", 20, null, null, 42L).items().getFirst().liked());
        assertFalse(search.search("知识", 20, null, null, null).items().getFirst().liked());
        verify(counters).getViewerActionsBatch("knowpost", List.of("2", "1"), 42L);
    }

    @Test
    @SuppressWarnings("unchecked")
    void fiveSortValuesPreserveAdjacentSnowflakeIdsAcrossThreePages() throws Exception {
        var es = mock(ElasticsearchClient.class);
        var search = new SearchServiceImpl(es, null);
        long newest = 388_302_204_823_539_712L;
        var ids = LongStream.range(0, 51).map(n -> newest - n).boxed().toList();
        var requests = new ArrayList<SearchRequest>();
        when(es.search(any(Function.class), eq(Map.class))).thenAnswer(call -> {
            Function<SearchRequest.Builder, ObjectBuilder<SearchRequest>> factory = call.getArgument(0);
            SearchRequest request = factory.apply(new SearchRequest.Builder()).build();
            requests.add(request);
            int start = 0;
            if (!request.searchAfter().isEmpty()) {
                var after = request.searchAfter();
                assertEquals(5, after.size());
                assertEquals(0.75, after.get(0).doubleValue());
                assertEquals(1_700_000_000_000L, after.get(1).longValue());
                assertEquals(7, after.get(2).longValue());
                assertEquals(19, after.get(3).longValue());
                int previous = ids.indexOf(after.get(4).longValue());
                assertTrue(previous >= 0);
                start = previous + 1;
            }
            List<Hit<Map>> hits = new ArrayList<>();
            for (long id : ids.subList(start, Math.min(start + request.size(), ids.size()))) {
                hits.add(Hit.<Map>of(h -> h.index("fixture").id(Long.toString(id))
                        .source(Map.of("content_id", Long.toString(id), "description", "摘要"))
                        .highlight("title", List.of("标题命中")).highlight("body", List.of("正文命中"))
                        .sort(List.of(FieldValue.of(0.75), FieldValue.of(1_700_000_000_000L),
                                FieldValue.of(7), FieldValue.of(19), FieldValue.of(id)))));
            }
            return SearchResponse.<Map>of(r -> r.took(1).timedOut(false)
                    .shards(s -> s.total(1).successful(1).failed(0)).hits(h -> h.hits(hits)));
        });
        String after = null;
        var all = new ArrayList<String>();
        for (int page = 0; page < 3; page++) {
            var result = search.search("知识", 20, " Java , 搜索 ", after, null);
            assertEquals(page < 2 ? 20 : 11, result.items().size());
            assertEquals(page < 2, result.hasMore());
            assertEquals("标题命中 正文命中", result.items().getFirst().description());
            all.addAll(result.items().stream().map(FeedItemResponse::id).toList());
            after = result.nextAfter();
        }
        assertEquals(ids.stream().map(String::valueOf).toList(), all);
        for (var request : requests) {
            assertEquals(List.of("body"), request.source().filter().excludes());
            assertEquals(100_000, request.highlight().maxAnalyzedOffset());
            assertEquals(150, request.highlight().fields().stream().filter(f -> "body".equals(f.name())).findFirst().orElseThrow().value().fragmentSize());
            assertTrue(request.sort().getFirst().isScore());
            assertEquals(List.of("publish_time", "like_count", "view_count", "content_id"),
                    request.sort().subList(1, 5).stream().map(s -> s.field().field()).toList());
            var query = request.query().functionScore().query().bool();
            assertEquals(List.of("title^3", "body"), query.must().getFirst().multiMatch().fields());
            assertEquals("published", query.filter().getFirst().term().value().stringValue());
            assertEquals(List.of("Java","搜索"), query.filter().get(1).terms().terms().value().stream()
                    .map(FieldValue::stringValue).toList());
        }
    }
}
