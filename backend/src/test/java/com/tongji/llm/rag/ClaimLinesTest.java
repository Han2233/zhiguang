package com.tongji.llm.rag;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;

import java.time.Duration;
import java.util.List;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

class ClaimLinesTest {
    private final ObjectMapper json = new ObjectMapper();
    private final ReadingClaims reader = new ReadingClaims(json, List.of(new ReadingPassage(2, "核对这一段原文。")));
    private static final String END = "\",\"block\":1,\"quote\":\"这一段原文\"}";

    private List<ReadingEvent> events(String... chunks) {
        return reader.decode(Flux.fromArray(chunks), true).collectList().block(Duration.ofSeconds(3));
    }

    @Test
    void characterBoundariesIncludingEscapesDoNotLeakSyntaxQuotesOrSplitEmoji() {
        String body = "甲说：\\\"乙\\\"。\\\\\\t\\n \\u4E2D\\uD83D\\uDE03🌿";
        String row = "  { \"text\" : \"" + body + END;
        var events = reader.decode(Flux.range(0, row.length()).map(i -> row.substring(i, i + 1)), true)
                .collectList().block();
        var beforeClaim = events.subList(0, events.size() - 1);
        assertTrue(beforeClaim.stream().allMatch(e -> e.type().equals("delta") && e.quote() == null
                && e.text().codePoints().noneMatch(cp -> cp >= 0xd800 && cp <= 0xdfff)));
        assertEquals("甲说：\"乙\"。\\\t\n 中😃🌿", beforeClaim.stream().map(ReadingEvent::text).collect(Collectors.joining()));
        assertEquals("claim", events.getLast().type());
        assertEquals("这一段原文", events.getLast().quote());
    }

    @Test
    void malformedUnverifiedAndDuplicateDraftsAreDiscardedWithoutCountingTowardTheLimit() {
        String start = "{\"text\":\"";
        var events = events(start + "错", END.replace("这一段原文", "不存在的引文") + "\r\n" + start + "破",
                "\\z\"}\n" + start + "甲" + END + "\n" + start + "甲", END + "\n",
                start + "乙" + END + "\n" + start + "丙" + END + "\n" + start + "不应出现");
        assertEquals(List.of("delta","discard","delta","discard","claim","delta","discard","claim","claim"),
                events.stream().map(ReadingEvent::type).toList());
        assertEquals(List.of("甲","乙","丙"), events.stream().filter(e -> e.type().equals("claim"))
                .map(ReadingEvent::text).toList());
    }

    @Test
    void metadataNestedTextAndDuplicateKeysNeverCommitAndRefusalClearsPendingText() {
        var events = events("{\"citations\":[{\"text\":\"嵌套值", "\"}]}\n{\"quote\":\"原文",
                "\"}\n{\"text\":\"临时", "\",\"text\":\"覆盖" + END + "\n{\"insufficient\":true}\n");
        assertEquals(List.of("delta", "discard", "insufficient"), events.stream().map(ReadingEvent::type).toList());
        assertEquals("临时", events.getFirst().text());
        assertFalse(events.toString().contains("嵌套值"));
    }

    @Test
    void reusingDecoderDoesNotMixSubscribersAndLegacyCallHasNoPreviews() {
        var parts = Flux.just("{\"text\":\"前", "后", END);
        var result = reader.decode(parts, true);
        var first = result.collectList().block();
        assertEquals(List.of("delta","delta","claim"), first.stream().map(ReadingEvent::type).toList());
        assertEquals(first, result.collectList().block());
        assertEquals(List.of(first.getLast()), reader.decode(parts, false).collectList().block());
    }

    @Test
    void capsDraftSizeAndFailsClosedOnOversizedRows() {
        var events = events("{\"text\":\"小", "大".repeat(400), END + "\n{\"insufficient\":true}");
        assertEquals(List.of("delta","discard","insufficient"), events.stream().map(ReadingEvent::type).toList());
        assertThrows(IllegalStateException.class, () -> events("a".repeat(16385)));
    }
}
