package com.tongji.llm.rag;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.knowpost.model.CommunitySource;
import com.tongji.llm.rag.CommunityAnswer.*;
import com.tongji.llm.rag.CommunityLibrary.Article;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.client.ChatClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class CommunityOverviewTest {
    private final ObjectMapper json = new ObjectMapper();
    private final CommunityLibrary library = mock(CommunityLibrary.class);
    private final ChatClient chat = mock(ChatClient.class);
    private final CommunityAssistant service = new CommunityAssistant(library, new CommunityWriter(json, chat));
    private static final Duration TIMEOUT = Duration.ofSeconds(8);
    private final List<Article> articles = IntStream.rangeClosed(1, 100)
            .mapToObj(i -> article(i, "旅行" + i, i + "号线有机场快车。\n\n只在周末运营。")).toList();
    private final List<CommunitySource> rows = articles.stream().map(Article::row).toList();
    private final List<Long> ids = rows.stream().map(CommunitySource::id).toList();

    private static Article article(long id, String title, String body) {
        String sha = ArticleBodyReader.sha256(body.getBytes(StandardCharsets.UTF_8));
        return new Article(new CommunitySource(id, 2L, title, "作者", "", null, "unused", sha, null, 1), sha, body);
    }

    private ChatClient.ChatClientRequestSpec prepare() {
        when(library.current(ids)).thenReturn(rows);
        when(library.read(anyList())).thenAnswer(invocation -> {
            List<CommunitySource> batch = invocation.getArgument(0);
            assertTrue(batch.size() <= 4);
            return Mono.just(batch.stream().map(r -> articles.get(r.id().intValue() - 1)).toList());
        });
        var prompt = mock(ChatClient.ChatClientRequestSpec.class, RETURNS_SELF);
        var stream = mock(ChatClient.StreamResponseSpec.class);
        when(chat.prompt()).thenReturn(prompt);
        when(prompt.stream()).thenReturn(stream);
        var draft = Flux.just("""
                {"text":"注意周末限制。","citations":[{"block":100,"quote":"只在周末运营"}]}
                """);
        var checked = Flux.just("""
                {"text":"周末才有这条线。","a":1}
                """);
        when(stream.content()).thenReturn(draft, checked, draft, checked);
        return prompt;
    }

    @Test
    void hundredArticleSseCanCiteTheLastSourceAndKeepAllForFollowup() throws Exception {
        var prompt = prepare();
        var events = service.overview(18, "总结这 100 篇关于「机场」的知文", ids, true).collectList().block(TIMEOUT);
        assertNotNull(events);
        var sources = events.stream().filter(Sources.class::isInstance).map(Sources.class::cast).findFirst().orElseThrow();
        assertEquals(ids.stream().map(String::valueOf).toList(), sources.sources().stream().map(Source::postId).toList());
        assertTrue(json.writeValueAsString(sources).length() < 128_000);
        var claim = events.stream().filter(Claim.class::isInstance).map(Claim.class::cast).findFirst().orElseThrow();
        assertEquals("100", claim.citations().getFirst().postId());
        assertEquals(3, claim.citations().getFirst().line());
        var done = assertInstanceOf(Done.class, events.getLast());
        assertFalse(service.valid(19, done.contextId()));
        assertTrue(service.valid(18, done.contextId()));
        var sent = ArgumentCaptor.forClass(String.class);
        verify(prompt, times(2)).user(sent.capture());
        assertEquals(100, json.readTree(sent.getAllValues().getFirst()).get("passages").size());
        var review = json.readTree(sent.getValue()).get("passages");
        assertEquals(1, review.size());
        assertEquals("只在周末运营", review.get(0).get("content").asText());
        assertEquals("周末才有这条线。", claim.text());
        assertFalse(json.writeValueAsString(events).contains("注意周末限制"));
        var followUp = service.answer(18, "那周一呢", null, done.contextId()).collectList().block(TIMEOUT);
        assertNotNull(followUp);
        assertInstanceOf(Done.class, followUp.getLast());
        verify(library, times(50)).read(anyList());
        verify(library, never()).discover(any());
    }

    @Test
    void aMissingBatchNeverReachesTheModelOrCreatesAContext() {
        prepare();
        when(library.read(rows.subList(4, 8))).thenReturn(Mono.error(new CommunityLibrary.SourceChanged()));
        var events = service.overview(18, "总结", ids, true).collectList().block(TIMEOUT);
        assertNotNull(events);
        assertEquals("SOURCE_CHANGED", assertInstanceOf(Failure.class, events.getLast()).code());
        assertTrue(events.stream().noneMatch(e -> e instanceof Sources || e instanceof Done));
        verifyNoInteractions(chat);
    }

    @Test
    void sourceChangeBeforeGenerationRevokesEvenAnUncitedDocument() {
        prepare();
        doThrow(new CommunityLibrary.SourceChanged()).when(library).verify(rows);
        var events = service.overview(18, "总结", ids, false).collectList().block(TIMEOUT);
        assertNotNull(events);
        assertEquals("SOURCE_CHANGED", assertInstanceOf(Failure.class, events.getLast()).code());
        assertTrue(events.stream().noneMatch(Sources.class::isInstance));
        verifyNoInteractions(chat);
    }

    @Test
    void longEndingIsPreservedAndDuplicateBodiesDoNotMultiplyEvidence() {
        String body = "机场交通需提前准备。".repeat(5000) + "\n\n但是，节假日停止接驳。";
        var samples = List.of(CommunityOverview.extract(article(1, "甲", body), "节假日停止接驳", 100),
                CommunityOverview.extract(article(2, "乙", body), "节假日停止接驳", 100));
        var evidence = CommunityOverview.combine(samples);
        assertEquals(2, evidence.previews().size());
        assertTrue(evidence.blocks().stream().allMatch(b -> b.article().row().id() == 1 && b.article().body().isEmpty()));
        assertTrue(evidence.blocks().stream().anyMatch(b -> b.citation("节假日暂停", "节假日停止接驳") != null));
        assertTrue(evidence.blocks().stream().mapToInt(b -> b.passage().text().length()).sum() <= 240);
    }

    @Test
    void frozenBatchesRetainOneVerifiableContributionPerDistinctSource() throws Exception {
        Path home = Path.of("../.local/corpus");
        if (!Files.exists(home)) home = Path.of(".local/corpus");
        org.junit.jupiter.api.Assumptions.assumeTrue(Files.exists(home.resolve("cohorts.json")));
        var frozen = json.readTree(home.resolve("cohorts.json").toFile());
        Map<String, Article> pool = new HashMap<>();
        try (var lines = Files.newBufferedReader(home.resolve("articles.jsonl"))) {
            String line;
            while ((line = lines.readLine()) != null) {
                JsonNode row = json.readTree(line);
                pool.put(row.get("id").asText(), article(pool.size() + 1L,
                        row.get("title").asText(), row.get("body").asText()));
            }
        }
        assertTrue(pool.size() >= 500);
        assertTrue(frozen.get("queries").size() >= 2);
        for (var scenario : frozen.get("queries")) {
            for (int n : List.of(5, 20, 50, 100)) {
                var samples = new ArrayList<CommunityOverview.Digest>();
                var byId = new HashMap<Long, Article>();
                for (int i = 0; i < n; i++) {
                    var row = scenario.get("top100").get(i);
                    var document = pool.get(row.get("id").asText());
                    assertEquals(row.get("sha256").asText(), document.pageSha());
                    byId.put(document.row().id(), document);
                    samples.add(CommunityOverview.extract(document, scenario.get("query").asText(), n));
                }
                var evidence = CommunityOverview.combine(samples);
                assertEquals(n, evidence.previews().size());
                assertEquals(n, evidence.blocks().stream().map(b -> b.article().row().id()).distinct().count());
                assertTrue(evidence.blocks().stream().mapToInt(b -> b.passage().text().length()).sum() <= 24_000);
                for (var b : evidence.blocks()) {
                    var body = byId.get(b.article().row().id()).body();
                    assertTrue(body.contains(b.passage().text()));
                    assertTrue(b.passage().text().isBlank() || !b.preview().quote().isBlank());
                }
            }
        }
    }

    @Test
    void hardWindowsOverlapAndPreserveOriginalLineNumbers() {
        var sample = CommunityOverview.extract(article(1, "甲",
                "第一行\n" + "甲".repeat(114) + "退款窗口仅周三开放" + "乙".repeat(300)), "退款窗口仅周三开放", 100);
        assertTrue(sample.excerpts().stream().anyMatch(block -> {
            var citation = block.citation("周三", "退款窗口仅周三开放");
            return citation != null && citation.line() == 2 && citation.endLine() == 2;
        }));
    }

    @Test
    void aWithdrawalDuringStreamingDropsTheNextBatchAndTheContext() {
        prepare();
        doNothing().doNothing().doThrow(new CommunityLibrary.SourceChanged()).when(library).verify(rows);
        var events = service.overview(18, "总结", ids, true).collectList().block(TIMEOUT);
        assertNotNull(events);
        assertEquals("SOURCE_CHANGED", assertInstanceOf(Failure.class, events.getLast()).code());
        assertFalse(events.stream().anyMatch(e -> e instanceof Done || e instanceof Claim || e instanceof Notice notice && "delta".equals(notice.type())));
    }

    @Test
    void cancellingEarlyStopsFurtherReadsAndAllowsAnotherQuestion() {
        prepare();
        var events = service.overview(18, "总结", ids, true).take(2).collectList().block(TIMEOUT);
        assertNotNull(events);
        assertEquals(2, events.size());
        verify(library).read(anyList());
        verifyNoInteractions(chat);
        var next = service.overview(18, "重新总结", ids, false).collectList().block(TIMEOUT);
        assertNotNull(next);
        assertInstanceOf(Done.class, next.getLast());
    }
}
