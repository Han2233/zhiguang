package com.tongji.llm.rag;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import com.tongji.knowpost.model.CommunitySource;
import com.tongji.llm.rag.CommunityAnswer.Claim;
import com.tongji.llm.rag.CommunityLibrary.Article;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import reactor.core.publisher.Flux;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class OverviewGroundingTest {
    private final ObjectMapper json = new ObjectMapper();
    private final ChatClient chat = mock(ChatClient.class);
    private final CommunityWriter writer = new CommunityWriter(json, chat);

    private Article article(long id, String title, String body) {
        String sha = ArticleBodyReader.sha256(body.getBytes(StandardCharsets.UTF_8));
        return new Article(new CommunitySource(id, 3L, title, "作者", "", "", null, sha, null, 0), sha, body);
    }

    private CommunityEvidence evidence() {
        return CommunityOverview.combine(List.of(
                CommunityOverview.extract(article(9, "西馆", "## 正门\n周末闭馆。"), "开馆时间", 2),
                CommunityOverview.extract(article(18, "东馆", "## 正门\n仅周六开放。"), "开馆时间", 2)));
    }

    private List<CommunityAnswer> generate(String modelOutput) {
        var request = mock(ChatClient.ChatClientRequestSpec.class, RETURNS_SELF);
        var stream = mock(ChatClient.StreamResponseSpec.class);
        when(chat.prompt()).thenReturn(request);
        when(request.stream()).thenReturn(stream);
        when(stream.content()).thenReturn(Flux.just(modelOutput), Flux.just("""
                {"text":"东馆周六开放，西馆周末闭馆。","a":1,"b":2}
                """));
        return writer.writeOverview("对比两个馆的开放时间", List.of(), evidence(), false)
                .collectList().block(Duration.ofSeconds(5));
    }

    @Test
    void multiSourceNumbersResolveToTheOriginalArticleAndExactLines() {
        var results = generate("""
                {"text":"东馆周六开放，西馆周末闭馆。","a":2,"b":1}
                """);
        var claim = assertInstanceOf(Claim.class, results.getFirst());
        var source = claim.citations().getFirst();
        assertEquals("18", source.postId());
        assertEquals("## 正门\n仅周六开放。", source.quote());
        assertEquals(1, source.line());
        assertEquals(2, source.endLine());
        assertEquals("9", claim.citations().getLast().postId());
    }

    @Test
    void badReferenceInvalidatesWholeClaimAndOrdinaryChatStillRequiresVerbatimQuotes() {
        for (String bad : List.of("\"b\":3", "\"b\":-1", "\"b\":\"1\"", "\"b\":2.0", "\"d\":1",
                "\"citations\":[1]", "\"b\":9999999999999999")) {
            var events = generate("{\"text\":\"周末开放\",\"a\":1," + bad + "}");
            assertEquals("error", events.getFirst().type(), bad);
        }
        var ordinary = writer.decode(Flux.just("{\"text\":\"周末开放\",\"citations\":[1]}"), evidence()).blockFirst();
        assertEquals("error", ordinary.type());
    }

    @Test
    void reviewCannotReferToAnUnselectedSourceOrLeakTheUnreviewedDraft() throws Exception {
        var request = mock(ChatClient.ChatClientRequestSpec.class, RETURNS_SELF);
        var stream = mock(ChatClient.StreamResponseSpec.class);
        when(chat.prompt()).thenReturn(request);
        when(request.stream()).thenReturn(stream);
        when(stream.content()).thenReturn(Flux.just("""
                {"text":"待核对的草稿","a":2}
                """), Flux.just("""
                {"text":"引用超出复核范围","a":2}
                """));
        var result = writer.writeOverview("开馆时间", List.of(), evidence(), true)
                .collectList().block(Duration.ofSeconds(5));
        assertTrue(result.stream().noneMatch(Claim.class::isInstance));
        assertFalse(json.writeValueAsString(result).contains("待核对的草稿"));
        assertEquals("error", result.getLast().type());
    }

    @Test
    void aSectionBoundaryCannotMoveAPriceToTheNextService() {
        var sample = CommunityOverview.extract(article(3, "展馆", "### 套票\n价格 50 元。\n\n### 讲解\n每次免费。"), "讲解", 2);
        assertTrue(sample.excerpts().stream().anyMatch(b -> b.section().equals("讲解")
                && b.passage().text().contains("免费") && !b.passage().text().contains("50")));
        assertTrue(sample.excerpts().stream().filter(b -> b.passage().text().contains("50"))
                .allMatch(b -> b.section().equals("套票")));
    }

    @Test
    void lastDocumentGetsExtraSpaceForAnExplicitlyNamedObjectEvenAcrossScripts() {
        String body = "## 開放時間\n場館入場最晚時間為20:30。\n## 退款規則\n退票必須提前申請。";
        var digests = IntStream.rangeClosed(1, 100)
                .mapToObj(i -> i == 100 ? article(100, "閱覽場館", body)
                        : article(i, "随记" + i, i + "号展台的介绍。".repeat(120)))
                .map(a -> CommunityOverview.extract(a, "阅览场馆最晚入场与退款规则", 100)).toList();
        var evidence = CommunityOverview.combine(digests);
        var tail = evidence.blocks().stream().filter(b -> b.article().row().id() == 100).toList();
        assertEquals(2, tail.size());
        assertTrue(tail.stream().anyMatch(b -> b.passage().text().contains("提前申請")));
        assertTrue(evidence.blocks().stream().allMatch(b -> b.passage().text().length() <= 200));
        assertEquals(100, evidence.previews().size());
    }

    @Test
    void fastModeUsesDedicatedClientAndKeepsTheRequestedModelAndStreamingProtocol() throws Exception {
        var payload = new AtomicReference<JsonNode>();
        var http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        http.createContext("/", exchange -> {
            try (exchange) {
                payload.set(json.readTree(exchange.getRequestBody()));
                exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
                exchange.sendResponseHeaders(200, 0);
                exchange.getResponseBody().write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
            }
        });
        http.start();
        try {
            writer.configureOverview("http://127.0.0.1:" + http.getAddress().getPort(), "fake", true);
            var terminal = writer.writeOverview("比较", List.of(), evidence(), true).blockLast(Duration.ofSeconds(8));
            assertInstanceOf(CommunityAnswer.Failure.class, terminal);
            var request = payload.get();
            assertNotNull(request);
            assertEquals("disabled", request.at("/thinking/type").asText());
            assertTrue(request.path("stream").asBoolean());
            assertEquals("deepseek-flash", request.path("model").asText());
            assertEquals(2048, request.path("max_tokens").asInt());
            verifyNoInteractions(chat);
        } finally {
            http.stop(0);
        }
    }
}
