package com.tongji.llm.rag;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class LongReadingRetrievalTest {

    @Test
    void naturalOverviewRequestsAreScopedToReading() {
        for (var question : List.of("给同学讲讲，这篇讲了啥？", "帮我用三点说清前因后果", "这篇文章的要点是什么？",
                "我只有一分钟，帮我提炼最重要的内容", "简单概述一下")) {
            assertTrue(ReadingRetrieval.isSummary(question), question);
        }
        assertFalse(ReadingRetrieval.isSummary("下午三点能入园吗？"));
        assertFalse(CommunityRanker.isSummary("帮我用三点说清前因后果"));
    }

    @Test
    void preservesDistinctConditionsAndDoesNotMisplaceQuotesAcrossHeadings() {
        String intro = "## 借用器材\n\n";
        String same = "设备借用须知，出示学生证。\n\n".repeat(500);
        String body = intro + same + "## 有田\n\n有田分部有降噪耳机，可以外借。\n\n" + same
                + "## 能登\n\n能登分部的显示器配有支架。";
        var facts = ReadingRetrieval.facts(body, "有田有降噪耳机吗？能登的显示器呢？", List.of(), 5);
        assertTrue(facts.size() <= 5);
        for (String quote : List.of("有田分部有降噪耳机", "能登分部的显示器")) {
            var fact = facts.stream().filter(p -> p.text().contains(quote)).findFirst().orElseThrow();
            assertEquals(1 + body.substring(0, body.indexOf(quote)).chars().filter(c -> c == '\n').count(),
                    fact.cite("有", quote).line().longValue());
        }
        assertFalse(ReadingRetrieval.facts(body, "有田", List.of(), 1).isEmpty());
        assertFalse(ReadingRetrieval.facts(body, "能登", List.of(), 1).isEmpty());
        for (var p : facts) {
            assertTrue(body.contains(p.text()));
            assertTrue(p.text().length() <= 1000);
        }
    }

    @Test
    void codeAndNumberBoundariesPreventNearMatches() {
        String body = "K110 型号，1200 元。\n\n".repeat(800) + "K11 型号，120 元。";
        var facts = ReadingRetrieval.facts(body, "K11 120", List.of(), 2);
        assertEquals(1, facts.size());
        assertTrue(facts.getFirst().text().contains("K11 型号"));
        assertTrue(ReadingRetrieval.facts(body, "K1", List.of(), 1).isEmpty());
    }

    @Test
    void fragmentsRemainLiteralWithSupplementaryCharactersAndLongLines() {
        String body = "🍵".repeat(239) + "𠮷野工坊只在雨天开放。" + "🍵".repeat(5000);
        var fact = ReadingRetrieval.facts(body, "𠮷野工坊", List.of(), 1).getFirst();
        assertTrue(fact.text().contains("𠮷野工坊只在雨天开放。"));
        assertFalse(Character.isLowSurrogate(fact.text().charAt(0)));
        assertFalse(Character.isHighSurrogate(fact.text().charAt(fact.text().length() - 1)));
    }

    @Test
    void questionAboutBothEndsKeepsTheOpeningAndTheLastConditionWithAccurateLines() {
        String body = "# 导览\n\n## 序\n\n开馆需先领手环。\n\n" + "到馆后各项行程安排。\n\n".repeat(1200)
                + "离开时交回手环。\n\n## 来源\n\n整理说明";
        var blocks = ReadingRetrieval.facts(body, "开头和结尾各交代了什么？行程怎么安排？", List.of(), 8);
        assertTrue(blocks.size() <= 8);
        assertTrue(blocks.stream().mapToInt(p -> p.text().length()).sum() <= 8000);
        assertTrue(blocks.stream().anyMatch(p -> p.text().contains("开馆需先领手环")));
        var ending = blocks.stream().filter(p -> p.text().contains("离开时交回手环")).findFirst().orElseThrow();
        assertEquals(2407, ending.cite("交还", "离开时交回手环").line());
    }

    @Test
    void semanticFallbackStillWorksWhenThereIsNoWordOverlap() {
        var semantic = new ReadingPassage(3, "来自别处的经验难以直接照搬。");
        assertEquals(List.of(semantic), ReadingRetrieval.facts("段落\n\n" + semantic.text(),
                "可迁移性", List.of(semantic), 5));
    }
}
