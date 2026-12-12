package com.tongji.llm.rag;

import com.tongji.config.EsProperties;
import com.tongji.knowpost.mapper.KnowPostMapper;
import com.tongji.knowpost.model.KnowPostDetailRow;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;
import reactor.core.publisher.Flux;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class RagPipelineTest {
    private final KnowPostMapper posts = mock(KnowPostMapper.class);
    private final VectorStore vectors = mock(VectorStore.class);
    private final RagIndexService index = new RagIndexService(vectors, posts, null, new EsProperties());

    @Test
    @SuppressWarnings("unchecked")
    void allTwentyFourMarkdownSectionsSurviveWindowingWithTheirOrderAndFingerprints() {
        StringBuilder markdown = new StringBuilder();
        List<String> sections = new ArrayList<>();
        Random rng = new Random(20261212);
        for (int chapter = 1; chapter <= 24; chapter++) {
            StringBuilder section = new StringBuilder("# 第%02d节\n".formatted(chapter));
            for (int ch = 0; ch < 2000; ch++) section.append((char) ('一' + rng.nextInt(300)));
            section.append('\n');
            sections.add(section.toString());
            markdown.append(section);
        }
        assertEquals(48_192, markdown.length());
        var row = post("published", "public");
        when(posts.findDetailById(17L)).thenReturn(row);
        var http = MockRestServiceServer.bindTo((RestTemplate) ReflectionTestUtils.getField(index, "http")).build();
        http.expect(requestTo(row.getContentUrl())).andRespond(withSuccess(markdown.toString(),
                MediaType.parseMediaType("text/markdown;charset=UTF-8")));
        assertEquals(72, index.reindexSinglePost(17));
        ArgumentCaptor<List<Document>> captured = ArgumentCaptor.forClass(List.class);
        verify(vectors).add(captured.capture());
        List<Document> docs = captured.getValue();
        assertEquals(72, docs.size());
        for (int i = 0; i < docs.size(); i++) {
            Document doc = docs.get(i);
            String section = sections.get(i / 3);
            int offset = 700 * (i % 3);
            assertEquals(section.substring(offset, Math.min(offset + 800, section.length())), doc.getText());
            assertEquals("17#" + i, doc.getMetadata().get("chunkId"));
            assertEquals(i, doc.getMetadata().get("position"));
            assertEquals("17", doc.getMetadata().get("postId"));
            assertEquals(row.getContentSha256(), doc.getMetadata().get("contentSha256"));
            assertEquals(row.getContentEtag(), doc.getMetadata().get("contentEtag"));
        }
        http.verify();
    }

    @ParameterizedTest
    @CsvSource({"draft,public", "deleted,public", "published,private", "published,followers", "published,school"})
    void onlyPublicPublishedArticlesEnterTheIndex(String status, String visibility) {
        when(posts.findDetailById(17L)).thenReturn(post(status, visibility));
        var http = MockRestServiceServer.bindTo((RestTemplate) ReflectionTestUtils.getField(index, "http")).build();
        assertEquals(0, index.reindexSinglePost(17));
        verifyNoInteractions(vectors);
        http.verify();
    }

    @Test
    void topFiveKeepsOnlyTheRequestedArticleAndItsRankedOrder() {
        var candidates = new ArrayList<Document>();
        for (int i = 0; i < 20; i++) {
            boolean own = i % 3 == 1;
            candidates.add(new Document((own ? "本篇-" : "别篇-") + i + "。", Map.of("postId", own ? "17" : "23")));
        }
        when(vectors.similaritySearch(any(SearchRequest.class))).thenReturn(candidates);
        var chat = mock(ChatClient.class);
        var request = mock(ChatClient.ChatClientRequestSpec.class, RETURNS_SELF);
        var stream = mock(ChatClient.StreamResponseSpec.class);
        when(chat.prompt()).thenReturn(request);
        when(request.stream()).thenReturn(stream);
        when(stream.content()).thenReturn(Flux.just("测试", "回答"));
        var query = new RagQueryService(vectors, chat, mock(RagIndexService.class));
        assertEquals(List.of("测试","回答"), query.streamAnswerFlux(17L, "主题", 5, 1024).collectList().block());
        var retrieval = ArgumentCaptor.forClass(SearchRequest.class);
        verify(vectors).similaritySearch(retrieval.capture());
        assertEquals(20, retrieval.getValue().getTopK());
        var prompt = ArgumentCaptor.forClass(String.class);
        verify(request).user(prompt.capture());
        String expected = String.join("\n\n---\n\n", List.of("本篇-1。","本篇-4。","本篇-7。","本篇-10。","本篇-13。"));
        assertTrue(prompt.getValue().contains(expected));
        assertFalse(prompt.getValue().contains("别篇"));
        assertFalse(prompt.getValue().contains("本篇-16。"));
    }

    private static KnowPostDetailRow post(String status, String visibility) {
        var row = new KnowPostDetailRow();
        row.setStatus(status);
        row.setVisible(visibility);
        row.setTitle("章节");
        row.setContentUrl("https://example.invalid/posts/17.md");
        row.setContentSha256("a".repeat(64));
        row.setContentEtag("etag-17");
        return row;
    }
}
