package com.tongji.llm.rag;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.knowpost.model.CommunitySource;
import com.tongji.llm.rag.CommunityLibrary.Article;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.client.ChatClient;
import reactor.core.publisher.Flux;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class EvidenceSpansTest {
    private final ObjectMapper json = new ObjectMapper();
    private static final String QUOTE = "票价 **¥ 19**。\n仅限周三。";

    @Test
    void spansAreContiguousAndKeepUnicodeAndOriginalLineNumbers() {
        for (String body : List.of("一".repeat(201), "小".repeat(119) + "🍋".repeat(66),
                ("规则。\n" + "请保留票根，".repeat(35) + "\n\n下雨天除外。").repeat(3))) {
            int offset = 0;
            for (var part : EvidenceSpans.split(new ReadingPassage(8, body))) {
                assertEquals(8 + body.substring(0, offset).chars().filter(c -> c == '\n').count(), part.line());
                assertTrue(part.text().length() <= 200 && part.text().length() >= 4);
                assertFalse(Character.isLowSurrogate(part.text().charAt(0)));
                assertFalse(Character.isHighSurrogate(part.text().charAt(part.text().length() - 1)));
                assertTrue(body.startsWith(part.text(), offset));
                offset += part.text().length();
            }
            assertEquals(body.length(), offset);
        }
    }

    @Test
    void readerDiscardsAStreamedInvalidIdAndUsesTheVerifiedMarkdown() {
        var claims = new ReadingClaims(json, List.of(new ReadingPassage(3, "\n" + QUOTE)));
        var events = claims.decode(Flux.just("{\"text\":\"错误的编号不能保留\",",
                "\"ref\":999}\n{\"text\":\"周三票价19元\",\"ref\":1}"), true).collectList().block();
        assertNotNull(events);
        assertTrue(events.stream().anyMatch(e -> "discard".equals(e.type())));
        assertEquals(List.of(new ReadingEvent("claim", "周三票价19元", QUOTE, 4, 5)),
                events.stream().filter(e -> "claim".equals(e.type())).toList());
    }

    @Test
    void wrongTypeUncitableOrMixedFieldsCannotCommitAnAnswer() {
        var claims = new ReadingClaims(json, List.of(new ReadingPassage(3, QUOTE), new ReadingPassage(5, "仅")));
        for (String ref : List.of("0", "-1", "1.0", "\"1\"", "2", "4294967297", "null", "{}", "1,\"quote\":\"自写\"")) {
            var output = "{\"text\":\"不可信\",\"ref\":" + ref + "}\n{\"insufficient\":true}";
            assertEquals("insufficient", claims.decode(Flux.just(output), false).single().block().type(), ref);
        }
    }

    private CommunityEvidence.Block block(long id, String body) {
        String sha = "a".repeat(64);
        var row = new CommunitySource(id, 7L, "标题", "作者", "", null, "unused", sha, null, 2);
        return new CommunityEvidence.Block(new Article(row, sha, body), new ReadingPassage(1, body), 1);
    }

    private final CommunityEvidence evidence = new CommunityEvidence(List.of(),
            List.of(block(1, QUOTE), block(2, "周四的价格未公布。")));

    @Test
    void searchRetainsSourceIdentityAndRejectsAnEntireMixedClaim() {
        var writer = new CommunityWriter(json, null);
        for (String refs : List.of("[1,3]", "[1,1]", "[1,2,2,1]", "[1,\"2\"]", "1", "[]",
                "[0],\"citations\":[{\"block\":1,\"quote\":\"仅限周三。\"}]")) {
            var row = "{\"text\":\"无效\",\"refs\":" + refs + "}";
            assertEquals("insufficient", writer.decode(Flux.just(row), evidence).single().block().type(), refs);
        }
        var result = writer.decode(Flux.just("{\"text\":\"只有周三公布了价格\",\"refs\":[2,1]}"), evidence)
                .single().block();
        var citations = assertInstanceOf(CommunityAnswer.Claim.class, result).citations();
        assertEquals(List.of("2", "1"), citations.stream().map(CommunityAnswer.Source::postId).toList());
        assertEquals(QUOTE, citations.getLast().quote());
        assertEquals(evidence.blocks().getFirst().article().row().version(), citations.getLast().version());
    }

    @Test
    void publicComparisonNeedsBothArticles() {
        var service = new PublicCommentAnswer(null, json, null);
        var rows = evidence.blocks().stream().map(b -> b.article().row()).toList();
        String answer = "{\"text\":\"周三19元，周四还不确定。\",\"refs\":[1,2]}";
        assertEquals(2, service.verifyAnswer(answer, evidence, rows).citations().size());
        for (String ids : List.of("1", "2,2", "1,3", "1,null")) {
            assertThrows(IllegalStateException.class,
                    () -> service.verifyAnswer(answer.replace("1,2", ids), evidence, rows));
        }
    }

    @Test
    void reviewCanRecoverAConditionOnlyFromTheSameCitedSource() throws Exception {
        var client = mock(ChatClient.class);
        var prompt = mock(ChatClient.ChatClientRequestSpec.class, RETURNS_SELF);
        var stream = mock(ChatClient.StreamResponseSpec.class);
        when(client.prompt()).thenReturn(prompt);
        when(prompt.stream()).thenReturn(stream);
        when(stream.content()).thenReturn(Flux.just("{\"text\":\"周三有活动\",\"a\":1}"),
                Flux.just("{\"text\":\"有预约才能进场\",\"a\":2}"));
        var article = block(1, "周三有活动。\n仅限已预约读者。\n东门开放。\n从北门离场。").article();
        var blocks = new java.util.ArrayList<CommunityEvidence.Block>();
        int line = 1;
        for (String text : article.body().split("\n")) {
            blocks.add(new CommunityEvidence.Block(article, new ReadingPassage(line++, text), 1));
        }
        blocks.add(block(2, "其他文章不需要预约。"));
        var result = new CommunityWriter(json, client).writeOverview("周三有什么限制？", List.of(),
                new CommunityEvidence(List.of(), blocks), false).single().block();
        var source = assertInstanceOf(CommunityAnswer.Claim.class, result).citations().getFirst();
        assertEquals(2, source.line());
        assertEquals("仅限已预约读者。", source.quote());
        var sent = ArgumentCaptor.forClass(String.class);
        verify(prompt, times(2)).user(sent.capture());
        assertEquals(3, json.readTree(sent.getValue()).path("passages").size());
        assertFalse(sent.getValue().contains("其他文章不需要预约"));
    }
}
