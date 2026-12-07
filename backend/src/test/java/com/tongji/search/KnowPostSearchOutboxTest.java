package com.tongji.search;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.knowpost.cache.PublicFeedRevision;
import com.tongji.cache.hotkey.HotKeyDetector;
import com.tongji.counter.service.CounterService;
import com.tongji.counter.service.UserCounterService;
import com.tongji.knowpost.id.SnowflakeIdGenerator;
import com.tongji.knowpost.mapper.KnowPostMapper;
import com.tongji.knowpost.service.impl.KnowPostServiceImpl;
import com.tongji.llm.rag.RagIndexService;
import com.tongji.relation.outbox.OutboxMapper;
import com.tongji.storage.config.OssProperties;
import com.github.benmanes.caffeine.cache.Caffeine;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.core.StringRedisTemplate;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class KnowPostSearchOutboxTest {
    private final KnowPostMapper posts = mock(KnowPostMapper.class);
    private final SnowflakeIdGenerator ids = mock(SnowflakeIdGenerator.class);
    private final OutboxMapper outbox = mock(OutboxMapper.class);
    private final ObjectMapper json = new ObjectMapper();
    private final PublicFeedRevision revision = mock(PublicFeedRevision.class);
    private final KnowPostServiceImpl service = new KnowPostServiceImpl(posts, ids, json, mock(OssProperties.class),
            mock(CounterService.class), mock(UserCounterService.class), mock(StringRedisTemplate.class),
            Caffeine.newBuilder().build(), mock(HotKeyDetector.class), mock(RagIndexService.class), outbox, revision);

    @Test
    void successfulMutationsAllEnqueueAnEventForTheSamePost() throws Exception {
        when(ids.nextId()).thenReturn(17L, 31L, 32L, 33L, 34L, 35L, 36L, 37L);
        when(outbox.insert(anyLong(), eq("knowpost"), eq(17L), eq("KnowPostChanged"), anyString())).thenReturn(1);
        when(posts.updateContent(any())).thenReturn(1);
        when(posts.updateMetadata(any())).thenReturn(1);
        when(posts.publish(17L, 7L)).thenReturn(1);
        when(posts.updateVisibility(17L, 7L, "private")).thenReturn(1);
        when(posts.updateTop(17L, 7L, true)).thenReturn(1);
        when(posts.softDelete(17L, 7L)).thenReturn(1);
        assertEquals(17L, service.createDraft(7));
        service.confirmContent(7, 17, "body", null, null, null);
        service.updateMetadata(7, 17, "new", null, null, null, null, null, null);
        service.publish(7, 17);
        service.updateVisibility(7, 17, "private");
        service.updateTop(7, 17, true);
        service.delete(7, 17);
        verify(revision, times(6)).advancePost(17L, 7L);
        var payloads = ArgumentCaptor.forClass(String.class);
        verify(outbox, times(7)).insert(anyLong(), eq("knowpost"), eq(17L), eq("KnowPostChanged"), payloads.capture());
        for (var payload : payloads.getAllValues()) {
            assertEquals("knowpost", json.readTree(payload).path("entity").textValue());
            assertEquals(17L, json.readTree(payload).path("id").longValue());
        }
        assertEquals("delete", json.readTree(payloads.getValue()).path("op").textValue());
    }

    @Test
    void failedEnqueueFailsTheTransactionalMutation() {
        when(posts.updateVisibility(17L, 7L, "private")).thenReturn(1);
        when(outbox.insert(anyLong(), eq("knowpost"), eq(17L), anyString(), anyString())).thenReturn(0);
        assertThrows(IllegalStateException.class, () -> service.updateVisibility(7, 17, "private"));
    }
}
