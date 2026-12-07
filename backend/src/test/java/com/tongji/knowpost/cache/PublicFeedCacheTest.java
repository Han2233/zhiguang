package com.tongji.knowpost.cache;

import com.tongji.cache.config.CacheProperties;
import com.tongji.cache.hotkey.HotKeyDetector;
import com.tongji.knowpost.mapper.KnowPostMapper;
import com.tongji.knowpost.model.KnowPostFeedRow;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class PublicFeedCacheTest {
    private final KnowPostMapper mapper = mock(KnowPostMapper.class);
    private final PublicFeedRevision revisions = mock(PublicFeedRevision.class);
    private final PublicFeedRedisCache remote = mock(PublicFeedRedisCache.class);
    private final HotKeyDetector heat = mock(HotKeyDetector.class);
    private final PublicFeedCache cache = new PublicFeedCache(mapper, revisions, remote,
            new CacheProperties(), heat, Runnable::run);

    @Test
    void oneConcurrentLoadSharesTheSameOrderedPageAndTrimsTheSentinel() throws Exception {
        when(revisions.current()).thenReturn(OptionalLong.of(11));
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(mapper.listFeedPublic(3, 0L)).thenAnswer(call -> {
            entered.countDown();
            assertTrue(release.await(3, TimeUnit.SECONDS));
            return List.of(row(30), row(20), row(10));
        });
        try (var readers = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<PublicFeedCache.Page>> results = new ArrayList<>();
            for (int i = 0; i < 8; i++) results.add(readers.submit(() -> cache.get(1, 2)));
            try {
                assertTrue(entered.await(3, TimeUnit.SECONDS));
                assertTrue(results.stream().noneMatch(Future::isDone));
            } finally {
                release.countDown();
            }
            var page = results.getFirst().get(3, TimeUnit.SECONDS);
            assertEquals(List.of(30L, 20L), page.rows().stream().map(KnowPostFeedRow::getId).toList());
            assertTrue(page.hasMore());
            for (var result : results) assertSame(page, result.get(3, TimeUnit.SECONDS));
            var key = new PublicFeedCache.Key(11, 1, 2);
            verify(remote).read(eq(key), anyInt());
            verify(remote).store(eq(key), same(page), any());
            verify(mapper).listFeedPublic(3, 0L);
            verifyNoMoreInteractions(mapper);
        }
    }

    @Test
    void revisionSeparatesLocalAndRemotePagesAndUnavailableRevisionBypassesBoth() throws Exception {
        var before = new PublicFeedCache.Page(List.of(row(15)), false);
        var after = new PublicFeedCache.Page(List.of(row(13)), false);
        var k1 = new PublicFeedCache.Key(1, 1, 3);
        var k2 = new PublicFeedCache.Key(2, 1, 3);
        when(revisions.current()).thenReturn(OptionalLong.of(1), OptionalLong.of(2),
                OptionalLong.empty(), OptionalLong.empty());
        when(remote.read(eq(k1), anyInt())).thenReturn(Optional.of(new PublicFeedRedisCache.Hit("page", before)));
        when(remote.read(eq(k2), anyInt())).thenReturn(Optional.of(new PublicFeedRedisCache.Hit("fragments", after)));
        when(mapper.listFeedPublic(4, 0L)).thenReturn(List.of(), List.of(row(12)));
        assertSame(before, cache.get(1, 3));
        assertSame(after, cache.get(1, 3));
        assertTrue(cache.get(1, 3).rows().isEmpty());
        assertEquals(12L, cache.get(1, 3).rows().getFirst().getId());
        verify(remote, times(2)).read(any(), anyInt());
        verifyNoMoreInteractions(remote);
        verify(mapper, times(2)).listFeedPublic(4, 0L);
    }

    @Test
    void aLateFillCanOnlyWriteTheGenerationThatOriginallyReadThePage() throws Exception {
        List<Runnable> background = new ArrayList<>();
        var delayed = new PublicFeedCache(mapper, revisions, remote, new CacheProperties(), heat, background::add);
        when(revisions.current()).thenReturn(OptionalLong.of(4), OptionalLong.of(5), OptionalLong.of(5));
        when(mapper.listFeedPublic(3, 0L)).thenReturn(List.of(row(42)), List.of());
        var before = delayed.get(1, 2);
        var after = delayed.get(1, 2);
        assertTrue(after.rows().isEmpty());
        assertEquals(2, background.size());
        background.getLast().run();
        background.getFirst().run();
        var writes = inOrder(remote);
        writes.verify(remote).store(eq(new PublicFeedCache.Key(5, 1, 2)), same(after), any());
        writes.verify(remote).store(eq(new PublicFeedCache.Key(4, 1, 2)), same(before), any());
        assertSame(after, delayed.get(1, 2));
        verify(mapper, times(2)).listFeedPublic(3, 0L);
    }

    @Test
    void largeOffsetStaysPositiveAndHotPagesRenewOnceWithBoundedJitter() throws Exception {
        var key = new PublicFeedCache.Key(17, Integer.MAX_VALUE, 50);
        when(revisions.current()).thenReturn(OptionalLong.of(17));
        when(heat.ttlForPublic(eq(0), anyString())).thenReturn(20);
        long offset = (Integer.MAX_VALUE - 1L) * 50;
        when(mapper.listFeedPublic(51, offset)).thenReturn(List.of(row(19)));
        var page = cache.get(Integer.MAX_VALUE, 50);
        cache.get(Integer.MAX_VALUE, 50);
        ArgumentCaptor<PublicFeedCache.Ttls> ttls = ArgumentCaptor.forClass(PublicFeedCache.Ttls.class);
        verify(remote).renew(eq(key), same(page), ttls.capture());
        assertTrue(ttls.getValue().page() >= 65 && ttls.getValue().page() < 80);
        assertTrue(ttls.getValue().members() >= 125 && ttls.getValue().members() < 140);
        assertTrue(ttls.getValue().item() >= 170 && ttls.getValue().item() < 185);
        verify(mapper).listFeedPublic(51, offset);
    }

    private static KnowPostFeedRow row(long id) {
        var row = new KnowPostFeedRow();
        row.setId(id);
        return row;
    }
}
