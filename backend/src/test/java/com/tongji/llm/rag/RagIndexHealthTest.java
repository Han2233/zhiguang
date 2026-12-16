package com.tongji.llm.rag;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch.core.SearchResponse;
import co.elastic.clients.elasticsearch.indices.ElasticsearchIndicesClient;
import co.elastic.clients.elasticsearch.indices.RefreshResponse;
import com.tongji.config.EsProperties;
import com.tongji.knowpost.mapper.KnowPostMapper;
import com.tongji.knowpost.model.KnowPostDetailRow;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.document.Document;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionSynchronizationUtils;
import org.springframework.ai.vectorstore.VectorStore;

import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class RagIndexHealthTest {
    private final ElasticsearchClient es = mock(ElasticsearchClient.class);
    private final ElasticsearchIndicesClient indices = mock(ElasticsearchIndicesClient.class);
    private final KnowPostMapper mapper = mock(KnowPostMapper.class);
    private final ArticleBodyReader reader = mock(ArticleBodyReader.class);
    private final VectorStore vectors = mock(VectorStore.class);
    private final EsProperties config = new EsProperties();
    private final RagIndexService service = new RagIndexService(vectors, mapper, es, config, reader);
    private final String sha = "a".repeat(64);

    RagIndexHealthTest() throws Exception {
        config.setIndex("test-vector");
        var row = new KnowPostDetailRow();
        row.setStatus("published");
        row.setVisible("public");
        row.setContentUrl("https://unit.test/17.md");
        row.setContentSha256(sha);
        when(mapper.findDetailById(17L)).thenReturn(row);
        when(reader.read(row.getContentUrl(), sha)).thenReturn("原".repeat(1000));
        when(es.indices()).thenReturn(indices);
        when(indices.refresh(any(Function.class))).thenReturn(RefreshResponse.of(
                r -> r.shards(s -> s.total(1).successful(1).failed(0))));
    }

    @Test
    @SuppressWarnings("unchecked")
    void missingOrStaleIndexIsReadOnlyDuringQuestions() throws Exception {
        when(es.search(any(Function.class), eq(Map.class))).thenReturn(counted(1), counted(2));
        assertFalse(service.readyForReading(17, sha));
        assertTrue(service.readyForReading(17, sha));
        verifyNoInteractions(mapper, reader, vectors);
        verify(indices, never()).refresh(any(Function.class));
    }

    @Test
    @SuppressWarnings("unchecked")
    void partialVersionIsRebuiltAndReadinessRequiresTheCompleteCount() throws Exception {
        when(es.search(any(Function.class), eq(Map.class))).thenReturn(counted(1), counted(2));
        assertTrue(service.ensureCurrentIndex(17));
        ArgumentCaptor<List<Document>> docs = ArgumentCaptor.forClass(List.class);
        verify(vectors).add(docs.capture());
        assertEquals(2, docs.getValue().size());
        assertEquals("17#" + sha + "#" + RagIndexService.SCHEMA + "#1", docs.getValue().get(1).getId());
        verify(es, never()).deleteByQuery(any(Function.class));
    }

    @Test
    @SuppressWarnings("unchecked")
    void silentBulkFailureLeavesReadinessFalseAndRetainsExistingData() throws Exception {
        when(es.search(any(Function.class), eq(Map.class))).thenReturn(counted(1));
        assertFalse(service.ensureCurrentIndex(17));
        verify(vectors).add(anyList());
        verify(es, never()).deleteByQuery(any(Function.class));
    }

    @Test
    @SuppressWarnings("unchecked")
    void completeVersionSkipsReadingAndEmbeddingAgain() throws Exception {
        when(es.search(any(Function.class), eq(Map.class))).thenReturn(counted(2));
        assertTrue(service.ensureCurrentIndex(17));
        verifyNoInteractions(reader, vectors);
    }

    @Test
    @SuppressWarnings("unchecked")
    void incompleteSearchResponsesNeverTriggerEmbedding() throws Exception {
        var hits = counted(1).hits();
        var timeout = SearchResponse.<Map>of(r -> r.took(31).timedOut(true).hits(hits)
                .shards(s -> s.total(1).successful(1).failed(0)));
        var failedShard = SearchResponse.<Map>of(r -> r.took(1).timedOut(false).hits(hits)
                .shards(s -> s.total(2).successful(1).failed(1)));
        when(es.search(any(Function.class), eq(Map.class))).thenReturn(timeout, failedShard);
        assertFalse(service.ensureCurrentIndex(17));
        assertFalse(service.ensureCurrentIndex(17));
        verifyNoInteractions(reader, vectors);
    }

    @Test
    @SuppressWarnings("unchecked")
    void connectionFailureNeverTriggersEmbedding() throws Exception {
        when(es.search(any(Function.class), eq(Map.class))).thenThrow(new java.io.IOException("offline"));
        assertFalse(service.ensureCurrentIndex(17));
        verifyNoInteractions(reader, vectors);
    }

    private SearchResponse<Map> counted(long actual) {
        return SearchResponse.of(s -> s.took(0).timedOut(false)
                .shards(sh -> sh.total(1).successful(1).failed(0))
                .hits(h -> h.total(t -> t.value(actual).relation(co.elastic.clients.elasticsearch.core.search.TotalHitsRelation.Eq))
                        .hits(hit -> hit.index("test-vector").id("17")
                                .source(Map.of("metadata", Map.of("chunkCount", 2))))));
    }

    @Test
    void rollbackSkipsWarmupAndCommitRunsItOffThePublishingThread() throws Exception {
        var publisher = Thread.currentThread();
        var ran = new java.util.concurrent.CompletableFuture<Thread>();
        when(mapper.findDetailById(21L)).thenAnswer(invocation -> {
            ran.complete(Thread.currentThread());
            return null;
        });
        TransactionSynchronizationManager.initSynchronization();
        try {
            service.preIndexAfterCommit(20);
            TransactionSynchronizationUtils.triggerAfterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK);
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
        TransactionSynchronizationManager.initSynchronization();
        try {
            service.preIndexAfterCommit(21);
            verify(mapper, never()).findDetailById(anyLong());
            TransactionSynchronizationUtils.triggerAfterCommit();
            assertNotSame(publisher, ran.get(5, java.util.concurrent.TimeUnit.SECONDS));
            verify(mapper, never()).findDetailById(20L);
            verifyNoInteractions(reader, vectors);
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
            service.close();
        }
    }

    @Test
    void busyOrClosedQueueCannotFailACommittedPublish() {
        service.close();
        assertDoesNotThrow(() -> service.preIndexAfterCommit(23));
        verifyNoInteractions(reader, vectors);
    }
}
