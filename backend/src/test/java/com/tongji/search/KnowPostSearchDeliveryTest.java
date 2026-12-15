package com.tongji.search;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.OpType;
import co.elastic.clients.elasticsearch.core.GetResponse;
import co.elastic.clients.elasticsearch.core.IndexRequest;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.tongji.counter.service.CounterService;
import com.tongji.knowpost.mapper.KnowPostMapper;
import com.tongji.knowpost.model.KnowPostDetailRow;
import com.tongji.knowpost.model.KnowPostFeedRow;
import co.elastic.clients.elasticsearch.core.CountResponse;
import org.springframework.http.MediaType;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;
import com.tongji.relation.event.RelationEvent;
import com.tongji.relation.outbox.CanalOutboxConsumer;
import com.tongji.relation.processor.RelationEventProcessor;
import com.tongji.search.index.SearchIndexService;
import com.tongji.search.outbox.CanalOutboxConsumerSearch;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;
import org.springframework.http.HttpStatus;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class KnowPostSearchDeliveryTest {
    private final ObjectMapper json = new ObjectMapper();
    private final ElasticsearchClient es = mock(ElasticsearchClient.class);
    private final KnowPostMapper posts = mock(KnowPostMapper.class);
    private final CounterService counters = mock(CounterService.class);
    private final SearchIndexService index = new SearchIndexService(es, posts, counters, json);
    private final CanalOutboxConsumerSearch search = new CanalOutboxConsumerSearch(json, index);
    private final Acknowledgment ack = mock(Acknowledgment.class);

    private String message(String operation) throws Exception {
        String payload = json.writeValueAsString(Map.of("entity", "knowpost", "id", "17", "op", operation));
        return json.writeValueAsString(Map.of("table", "outbox", "type", "INSERT", "data", List.of(Map.of("payload", payload))));
    }

    private KnowPostDetailRow post(String status, String visibility) {
        KnowPostDetailRow post = new KnowPostDetailRow();
        post.setId(17L);
        post.setTitle("Updated title");
        post.setDescription("Updated body");
        post.setStatus(status);
        post.setVisible(visibility);
        return post;
    }

    @SuppressWarnings("unchecked")
    private void previous(boolean found) throws IOException {
        GetResponse<Void> result = mock(GetResponse.class);
        when(result.found()).thenReturn(found);
        when(result.seqNo()).thenReturn(23L);
        when(result.primaryTerm()).thenReturn(2L);
        when(es.get(any(Function.class), eq(Void.class))).thenReturn(result);
    }

    @SuppressWarnings("unchecked")
    private IndexRequest<Map<String, Object>> indexed() throws IOException {
        ArgumentCaptor<IndexRequest<Map<String, Object>>> request = ArgumentCaptor.forClass(IndexRequest.class);
        verify(es).index(request.capture());
        return request.getValue();
    }

    @Test
    void validLongBodyIncludingTheEndIsIndexed() throws Exception {
        previous(false);
        var row = post("published", "public");
        row.setContentUrl("https://fixture.invalid/17.md");
        String text = "其他中文材料 ".repeat(10_000) + "唯一尾部关键词";
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        row.setContentSha256(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)));
        when(posts.findDetailById(17L)).thenReturn(row);
        var http = MockRestServiceServer.bindTo((RestTemplate) ReflectionTestUtils.getField(index, "http")).build();
        http.expect(requestTo(row.getContentUrl())).andRespond(withSuccess(bytes, MediaType.TEXT_PLAIN));
        index.syncKnowPost(17L);
        assertEquals(text, indexed().document().get("body"));
        http.verify();
    }

    @ParameterizedTest
    @CsvSource({"2097153,false", "100,true"})
    void oversizedOrChangedObjectFallsBackToDescription(int byteCount, boolean wrongHash) throws Exception {
        previous(false);
        var row = post("published", "public");
        row.setContentUrl("https://fixture.invalid/17.md");
        if (wrongHash) row.setContentSha256("a".repeat(64));
        when(posts.findDetailById(17L)).thenReturn(row);
        var http = MockRestServiceServer.bindTo((RestTemplate) ReflectionTestUtils.getField(index, "http")).build();
        http.expect(requestTo(row.getContentUrl()))
                .andRespond(withSuccess("x".repeat(byteCount), MediaType.TEXT_PLAIN));
        index.syncKnowPost(17L);
        assertEquals(row.getDescription(), indexed().document().get("body"));
        http.verify();
    }

    @Test
    void legacyBackfillOnlyVisitsExistingIndexWhenExplicitlyEnabled() throws Exception {
        when(es.count(any(Function.class))).thenReturn(CountResponse.of(c -> c.count(1)
                .shards(sh -> sh.total(1).successful(1).failed(0))));
        index.ensureBackfill();
        verifyNoInteractions(posts);
        previous(true);
        var feed = new KnowPostFeedRow();
        feed.setId(17L);
        when(posts.listFeedPublic(500, 0)).thenReturn(List.of(feed));
        when(posts.listFeedPublic(500, 1)).thenReturn(List.of());
        when(posts.findDetailById(17L)).thenReturn(post("published", "private"));
        ReflectionTestUtils.setField(index, "reindexExisting", true);
        index.ensureBackfill();
        var request = indexed();
        assertEquals(Map.of("content_id", 17L, "status", "deleted"), request.document());
        assertEquals(23L, request.ifSeqNo());
        assertEquals(2L, request.ifPrimaryTerm());
    }

    @Test
    void oldDeleteIndexesCurrentPublicTitleAndBodyOnFirstDelivery() throws Exception {
        previous(false);
        when(posts.findDetailById(17L)).thenReturn(post("published", "public"));
        search.onMessage(message("delete"), ack);
        var request = indexed();
        assertEquals("17", request.id());
        assertEquals(OpType.Create, request.opType());
        assertEquals("Updated title", request.document().get("title_suggest"));
        assertEquals("Updated body", request.document().get("body"));
        verify(ack).acknowledge();
    }

    @Test
    void brandNewDraftDoesNotAllocateAnIndexDocument() throws Exception {
        previous(false);
        when(posts.findDetailById(17L)).thenReturn(post("draft", "public"));
        search.onMessage(message("upsert"), ack);
        verify(es, never()).index(any(IndexRequest.class));
        verifyNoInteractions(counters);
        verify(ack).acknowledge();
    }

    @Test
    void unavailableBodyStillPublishesTitleAndDescription() throws Exception {
        previous(false);
        var published = post("published", "public");
        published.setContentUrl("https://example.invalid/post/17");
        when(posts.findDetailById(17L)).thenReturn(published);
        var http = (RestTemplate) ReflectionTestUtils.getField(index, "http");
        var mockOss = MockRestServiceServer.bindTo(http).build();
        mockOss.expect(requestTo(published.getContentUrl())).andRespond(withStatus(HttpStatus.NOT_FOUND));
        search.onMessage(message("upsert"), ack);
        var document = indexed().document();
        assertEquals("Updated title", document.get("title_suggest"));
        assertEquals("Updated body", document.get("body"));
        mockOss.verify();
        verify(ack).acknowledge();
    }

    @ParameterizedTest
    @CsvSource({"published,private", "published,unlisted", "published,followers", "published,school",
            "draft,public", "deleted,public", "missing,public"})
    void oldUpsertRemovesNonPublicContentAndSuggestions(String state, String visibility) throws Exception {
        previous(true);
        when(posts.findDetailById(17L)).thenReturn("missing".equals(state) ? null : post(state, visibility));
        search.onMessage(message("upsert"), ack);
        var request = indexed();
        assertEquals(23L, request.ifSeqNo());
        assertEquals(2L, request.ifPrimaryTerm());
        assertEquals(Map.of("content_id", 17L, "status", "deleted"), request.document());
        verifyNoInteractions(counters);
        verify(ack).acknowledge();
    }

    @Test
    void failedWriteIsRetriedWithoutAcknowledgingAndReloadsCurrentState() throws Exception {
        previous(true);
        when(posts.findDetailById(17L)).thenReturn(post("published", "public"), post("published", "private"));
        when(es.index(any(IndexRequest.class))).thenThrow(new IOException("interrupted")).thenReturn(null);
        String delivery = message("upsert");
        assertThrows(IllegalStateException.class, () -> search.onMessage(delivery, ack));
        verifyNoInteractions(ack);
        search.onMessage(delivery, ack);
        verify(posts, times(2)).findDetailById(17L);
        verify(ack).acknowledge();
    }

    @Test
    void relationConsumerSkipsSearchRowsAndProcessesLegacyRelationInSameBatch() throws Exception {
        RelationEventProcessor processor = mock(RelationEventProcessor.class);
        var listener = new CanalOutboxConsumer(json, processor);
        var envelope = json.readTree(message("upsert"));
        RelationEvent relation = new RelationEvent("FollowCreated", 7L, 9L, 90L);
        ((ArrayNode) envelope.get("data")).addObject().put("payload", json.writeValueAsString(relation));
        listener.onMessage(json.writeValueAsString(envelope), ack);
        verify(processor).process(relation);
        verifyNoMoreInteractions(processor);
        verify(ack).acknowledge();
    }
}
