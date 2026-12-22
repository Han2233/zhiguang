package com.tongji.knowpost.service.impl;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.counter.service.CounterService;
import com.tongji.knowpost.api.dto.FeedItemResponse;
import com.tongji.knowpost.cache.PublicFeedCache;
import com.tongji.knowpost.cache.PublicFeedRevision;
import com.tongji.knowpost.mapper.KnowPostMapper;
import com.tongji.knowpost.api.dto.FeedPageResponse;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.tongji.cache.hotkey.HotKeyDetector;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import com.tongji.knowpost.model.KnowPostFeedRow;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.OptionalLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class PublicFeedTest {
    private final KnowPostMapper posts = mock(KnowPostMapper.class);
    private final CounterService counters = mock(CounterService.class);
    private final PublicFeedCache shared = mock(PublicFeedCache.class);
    private final PublicFeedRevision revisions = mock(PublicFeedRevision.class);
    private final KnowPostFeedServiceImpl feed = new KnowPostFeedServiceImpl(posts, null, new ObjectMapper(),
            counters, null, null, shared, revisions);

    @Test
    void optionalCountersCanFailWithoutReusingActionsOrDroppingArticleChecks() {
        when(shared.get(1, 2)).thenReturn(new PublicFeedCache.Page(List.of(row(31)), true));
        when(counters.getCountsBatch(anyString(), anyList(), anyList()))
                .thenThrow(new org.springframework.dao.QueryTimeoutException("redis stalled"));
        var one = feed.getPublicFeed(1, 2, 1L);
        var two = feed.getPublicFeed(1, 2, 2L);
        for (var page : List.of(one, two)) {
            assertTrue(page.hasMore());
            var item = page.items().getFirst();
            assertEquals("31", item.id());
            assertNull(item.likeCount());
            assertNull(item.favoriteCount());
            assertNull(item.liked());
            assertNull(item.faved());
        }
        verify(counters).getCountsBatch(anyString(), anyList(), anyList());
        verifyNoMoreInteractions(counters);
        verify(shared, times(2)).get(1, 2);
        when(shared.get(1, 2)).thenThrow(new org.springframework.dao.QueryTimeoutException("revision"));
        assertThrows(org.springframework.dao.QueryTimeoutException.class, () -> feed.getPublicFeed(1, 2, 2L));
    }

    @Test
    void queriesOnlyTheCurrentPageAndKeepsCountsSeparateFromViewerActions() {
        var first = row(31);
        var second = row(22);
        when(shared.get(1, 2)).thenReturn(new PublicFeedCache.Page(List.of(first, second), true));
        var ids = List.of("31", "22");
        var metrics = List.of("like", "fav");
        when(counters.getCountsBatch("knowpost", ids, metrics)).thenReturn(Map.of(
                "31", Map.of("like", 140L, "fav", 4L), "22", Map.of("like", 3L, "fav", 5L)));
        when(counters.getViewerActionsBatch("knowpost", ids, 1L)).thenReturn(
                Map.of("31", new CounterService.ViewerActions(true, false)));
        when(counters.getViewerActionsBatch("knowpost", ids, 2L)).thenReturn(
                Map.of("22", new CounterService.ViewerActions(false, true)));

        var mine = feed.getPublicFeed(0, 2, 1L);
        var yours = feed.getPublicFeed(1, 2, 2L);
        var anon = feed.getPublicFeed(1, 2, null);
        assertTrue(mine.hasMore());
        assertEquals(List.of("31", "22"), mine.items().stream().map(FeedItemResponse::id).toList());
        assertEquals(List.of("Java"), mine.items().getFirst().tags());
        assertEquals("/cover.jpg", mine.items().getFirst().coverImage());
        assertNull(mine.items().getFirst().isTop());
        assertEquals(140L, mine.items().getFirst().likeCount());
        assertTrue(mine.items().getFirst().liked());
        assertFalse(yours.items().getFirst().liked());
        assertTrue(yours.items().get(1).faved());
        assertTrue(anon.items().stream().noneMatch(item -> item.liked() || item.faved()));
        verify(counters, times(3)).getCountsBatch("knowpost", ids, metrics);
        verify(counters, times(3)).getViewerActionsBatch(eq("knowpost"), eq(ids), nullable(Long.class));
        verifyNoMoreInteractions(counters);
    }

    @Test
    void emptyPageDoesNotReadCounters() {
        when(shared.get(Integer.MAX_VALUE, 50)).thenReturn(new PublicFeedCache.Page(List.of(), false));
        var page = feed.getPublicFeed(Integer.MAX_VALUE, 300, 1L);
        assertFalse(page.hasMore());
        assertTrue(page.items().isEmpty());
        assertEquals(50, page.size());
        verify(shared).get(Integer.MAX_VALUE, 50);
        verifyNoInteractions(counters);
    }

    @Test
    @SuppressWarnings("unchecked")
    void bothMineCachesRefreshCountsAndStatesAndMissingRevisionBypassesOldPages() throws Exception {
        var redis = mock(StringRedisTemplate.class);
        ValueOperations<String,String> values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        var local = Caffeine.newBuilder().<String, FeedPageResponse>build();
        var json = new ObjectMapper();
        var mine = new KnowPostFeedServiceImpl(posts, redis, json, counters, local, mock(HotKeyDetector.class),
                shared, revisions);
        var stale = new FeedItemResponse("31", null, null, null, List.of(), null, null, null,
                555L, 888L, true, true, true);
        var cached = new FeedPageResponse(List.of(stale), 1, 10, false);
        var key = "feed:mine:v3:r7:1:10:1";
        when(values.get(key)).thenReturn(json.writeValueAsString(cached));
        when(revisions.currentForAuthor(1L)).thenReturn(OptionalLong.of(7), OptionalLong.of(7), OptionalLong.empty());
        when(counters.getCountsBatch("knowpost", List.of("31"), List.of("like","fav")))
                .thenReturn(Map.of("31", Map.of("like", 5L)), Map.of("31", Map.of("like", 6L)));
        when(counters.getViewerActionsBatch("knowpost", List.of("31"), 1L)).thenReturn(Map.of(),
                Map.of("31", new CounterService.ViewerActions(true,false)));
        var redisHit = mine.getMyPublished(1L, 1, 10).items().getFirst();
        var localHit = mine.getMyPublished(1L, 1, 10).items().getFirst();
        assertEquals(5L, redisHit.likeCount());
        assertFalse(redisHit.liked());
        assertEquals(6L, localHit.likeCount());
        assertTrue(localHit.liked());
        assertFalse(localHit.faved());
        assertTrue(localHit.isTop());
        verifyNoInteractions(posts);
        when(posts.listMyPublished(1L, 11, 0)).thenReturn(List.of());
        assertTrue(mine.getMyPublished(1L, 1, 10).items().isEmpty());
        verify(values).get(key);
        verifyNoMoreInteractions(values);
    }

    private static KnowPostFeedRow row(long id) {
        var row = new KnowPostFeedRow();
        row.setId(id);
        row.setTags("[\"Java\"]");
        row.setImgUrls("[\"/cover.jpg\"]");
        row.setIsTop(true);
        return row;
    }
}
