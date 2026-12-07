package com.tongji.knowpost.service.impl;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.counter.service.CounterService;
import com.tongji.knowpost.api.dto.FeedItemResponse;
import com.tongji.knowpost.mapper.KnowPostMapper;
import com.tongji.knowpost.model.KnowPostFeedRow;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class PublicFeedTest {
    private final KnowPostMapper posts = mock(KnowPostMapper.class);
    private final CounterService counters = mock(CounterService.class);
    private final KnowPostFeedServiceImpl feed = new KnowPostFeedServiceImpl(posts, null, new ObjectMapper(),
            counters, null, null);

    @Test
    void queriesOnlyTheCurrentPageAndKeepsCountsSeparateFromViewerActions() {
        var first = row(31);
        var second = row(22);
        when(posts.listFeedPublic(3, 0L)).thenReturn(List.of(first, second, row(3)));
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
    void laterPageUsesLongOffsetAndEmptyPageDoesNotTouchRedis() {
        long offset = (Integer.MAX_VALUE - 1L) * 50;
        when(posts.listFeedPublic(51, offset)).thenReturn(List.of());
        var page = feed.getPublicFeed(Integer.MAX_VALUE, 300, 1L);
        assertFalse(page.hasMore());
        assertTrue(page.items().isEmpty());
        assertEquals(50, page.size());
        verify(posts).listFeedPublic(51, offset);
        verifyNoInteractions(counters);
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
