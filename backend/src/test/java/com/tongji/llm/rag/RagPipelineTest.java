package com.tongji.llm.rag;

import com.tongji.comment.PrivateCommentSource;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.config.EsProperties;
import com.tongji.knowpost.cache.PublicFeedRevision;
import com.tongji.knowpost.model.KnowPostSource;
import com.tongji.storage.config.OssProperties;
import com.tongji.knowpost.mapper.KnowPostMapper;
import com.tongji.knowpost.model.KnowPostDetailRow;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.client.RestClientException;
import reactor.core.publisher.Flux;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class RagPipelineTest {
    private final KnowPostMapper posts = mock(KnowPostMapper.class);
    private final VectorStore vectors = mock(VectorStore.class);
    private static final String ARTICLE_URL = "https://articles.example.invalid/content/17.md";
    private final ArticleBodyReader reader = cdnReader();
    private final MockRestServiceServer http = transport(reader);
    private final RagIndexService index = new RagIndexService(vectors, posts, null, new EsProperties(), reader);

    @Test
    @SuppressWarnings("unchecked")
    void allTwentyFourMarkdownSectionsSurviveWindowingWithTheirOrderAndFingerprints() throws Exception {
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
        row.setContentSha256(sha(markdown.toString().getBytes(StandardCharsets.UTF_8)));
        when(posts.findDetailById(17L)).thenReturn(row);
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
        assertEquals(0, index.reindexSinglePost(17));
        verifyNoInteractions(vectors);
        http.verify();
    }

    @Test
    void topFiveKeepsCurrentArticlePassagesInRankedOrderAndCitesTheirActualLines() throws Exception {
        List<String> lines = new ArrayList<>();
        lines.add("导言材料".repeat(2100));
        for (int i = 0; i < 20; i++) lines.add("第" + i + "段记录了这个案例。");
        String markdown = String.join("\n", lines);
        assertTrue(markdown.length() > 8000);
        byte[] raw = markdown.getBytes(StandardCharsets.UTF_8);
        String hash = sha(raw);
        var revisions = mock(PublicFeedRevision.class);
        when(revisions.supportsSourceRevision()).thenReturn(true);
        var source = new KnowPostSource(17L, 42L, "published", "public", "章节", ARTICLE_URL, hash, "etag-17", 1);
        when(posts.findSourceById(17L, true)).thenReturn(source);
        http.expect(requestTo(ARTICLE_URL)).andRespond(withSuccess(raw, MediaType.TEXT_PLAIN));

        var candidates = new ArrayList<Document>();
        for (int i = 0; i < 20; i++) {
            String postId = i % 3 == 1 || i == 2 || i == 3 ? "17" : "23";
            String fingerprint = i == 2 ? "0".repeat(64) : hash;
            String text = i == 3 ? "这段话已经从正文中移除。" : lines.get(i + 1);
            candidates.add(new Document(text, Map.of("postId", postId, "contentSha256", fingerprint, "ragSchema", RagIndexService.SCHEMA)));
        }
        when(vectors.similaritySearch(any(SearchRequest.class))).thenReturn(candidates);
        var chat = mock(ChatClient.class);
        var request = mock(ChatClient.ChatClientRequestSpec.class, RETURNS_SELF);
        var stream = mock(ChatClient.StreamResponseSpec.class);
        when(chat.prompt()).thenReturn(request);
        when(request.stream()).thenReturn(stream);
        var json = new ObjectMapper();
        String first = json.writeValueAsString(Map.of("text", "先核对第一条。", "block", 1, "quote", lines.get(2)));
        String fifth = json.writeValueAsString(Map.of("text", "再核对第五条。", "block", 5, "quote", lines.get(14)));
        when(stream.content()).thenReturn(Flux.just(first + "\n", fifth + "\n"));
        var index = mock(RagIndexService.class);
        when(index.readyForReading(17L, hash)).thenReturn(true);
        var query = new RagQueryService(vectors, chat, index, posts, revisions, reader, json, mock(PrivateCommentSource.class));
        var events = query.answer(17, "主题", hash, 5, 1024).collectList().block();
        assertNotNull(events);
        assertEquals(List.of("progress", "claim", "claim", "done"), events.stream().map(ReadingEvent::type).toList());
        assertEquals(new ReadingEvent("claim", "先核对第一条。", lines.get(2), 3, 3), events.get(1));
        assertEquals(new ReadingEvent("claim", "再核对第五条。", lines.get(14), 15, 15), events.get(2));

        var retrieval = ArgumentCaptor.forClass(SearchRequest.class);
        verify(vectors).similaritySearch(retrieval.capture());
        assertEquals(20, retrieval.getValue().getTopK());
        var requiredFilter = SearchRequest.builder()
                .filterExpression("postId == '17' && contentSha256 == '" + hash + "' && ragSchema == '"
                        + RagIndexService.SCHEMA + "'").build().getFilterExpression();
        assertEquals(requiredFilter, retrieval.getValue().getFilterExpression());
        var prompt = ArgumentCaptor.forClass(String.class);
        verify(request).user(prompt.capture());
        var promptJson = json.readTree(prompt.getValue());
        assertEquals("主题", promptJson.path("question").asText());
        var passages = promptJson.path("passages");
        assertEquals(5, passages.size());
        for (int i = 0; i < 5; i++) {
            assertEquals(i + 1, passages.get(i).path("block").asInt());
            assertEquals(lines.get(2 + 3 * i), passages.get(i).path("content").asText());
        }
        http.verify();
    }

    @Test
    void configuredCdnVerifiesRawBytesBeforeRemovingTheUtf8Bom() throws Exception {
        String markdown = "# 原文\r\n段落😀";
        byte[] raw = ("\uFEFF" + markdown).getBytes(StandardCharsets.UTF_8);
        http.expect(requestTo(ARTICLE_URL)).andRespond(withSuccess(raw, MediaType.APPLICATION_OCTET_STREAM));
        assertEquals(markdown, reader.read(ARTICLE_URL, sha(raw).toUpperCase(Locale.ROOT)));
        http.verify();
    }

    @Test
    void bucketEndpointAndLocalFixtureUrlsReadTheSameVerifiedBytes() throws Exception {
        var oss = new OssProperties();
        oss.setBucket("articles");
        oss.setEndpoint("storage.example.invalid");
        var bucketReader = new ArticleBodyReader(oss);
        var bucketHttp = transport(bucketReader);
        String bucketUrl = "https://articles.storage.example.invalid/content/17.md";
        String fixtureUrl = "http://127.0.0.1:5173/demo-community-v1/posts/note-one/content.md";
        byte[] bytes = "同一段正文".getBytes(StandardCharsets.UTF_8);
        bucketHttp.expect(requestTo(bucketUrl)).andRespond(withSuccess(bytes, MediaType.TEXT_PLAIN));
        bucketHttp.expect(requestTo(fixtureUrl)).andRespond(withSuccess(bytes, MediaType.TEXT_PLAIN));
        String hash = sha(bytes);
        assertEquals("同一段正文", bucketReader.read(bucketUrl, hash));
        assertEquals("同一段正文", bucketReader.read(fixtureUrl, hash));
        bucketHttp.verify();
    }

    @ParameterizedTest
    @ValueSource(strings = {"https://other.example.invalid/content/17.md", "/content/17.md"})
    void unconfiguredLocationsAreRejectedBeforeAnyHttpRequest(String url) {
        assertThrows(IllegalArgumentException.class, () -> reader.read(url, "0".repeat(64)));
        http.verify();
    }

    @Test
    void missingFingerprintRejectsBeforeHttpAndChangedBytesAreNotReturned() throws Exception {
        assertThrows(IllegalArgumentException.class, () -> reader.read(ARTICLE_URL, null));
        assertThrows(IllegalArgumentException.class, () -> reader.read(ARTICLE_URL, "invalid"));
        byte[] before = "已经发布的版本".getBytes(StandardCharsets.UTF_8);
        byte[] changed = "另一版正文".getBytes(StandardCharsets.UTF_8);
        http.expect(requestTo(ARTICLE_URL)).andRespond(withSuccess(changed, MediaType.TEXT_PLAIN));
        assertThrows(RestClientException.class, () -> reader.read(ARTICLE_URL, sha(before)));
        http.verify();
    }

    private static ArticleBodyReader cdnReader() {
        var props = new OssProperties();
        props.setPublicDomain("https://articles.example.invalid/");
        return new ArticleBodyReader(props);
    }

    private static MockRestServiceServer transport(ArticleBodyReader reader) {
        var http = (RestTemplate) ReflectionTestUtils.getField(reader, "http");
        return MockRestServiceServer.bindTo(Objects.requireNonNull(http)).build();
    }

    private static String sha(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private static KnowPostDetailRow post(String status, String visibility) {
        var row = new KnowPostDetailRow();
        row.setStatus(status);
        row.setVisible(visibility);
        row.setTitle("章节");
        row.setContentUrl(ARTICLE_URL);
        row.setContentEtag("etag-17");
        return row;
    }
}
