package com.tongji.llm.rag;

import com.tongji.knowpost.model.CommunitySource;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class CommunityEvidenceDepthTest {
    private static final String HASH = "a".repeat(64);

    private static CommunityLibrary.Article article(String body) {
        return new CommunityLibrary.Article(
                new CommunitySource(99L, 7L, "一篇长文", "贡献者", "", null, "unused", HASH, null, 2),
                HASH, body);
    }

    @Test
    void selectsAndCitesTailBeyondThePreviousCutoff() {
        String body = "普通说明。\n\n".repeat(8000) + "这里是末班巴士信息，十点后停止接驳。";
        var result = CommunityEvidence.select(List.of(article(body)), "末班巴士几点停止接驳？");
        assertEquals("这里是末班巴士信息，十点后停止接驳。", result.previews().getFirst().quote());
        assertEquals(16_001, result.previews().getFirst().line());
        assertTrue(result.blocks().stream().mapToInt(b -> b.passage().text().length()).sum() <= 8000);
        var quote = result.blocks().stream().map(b -> b.citation("末班十点", "十点后停止接驳"))
                .filter(java.util.Objects::nonNull).findFirst().orElseThrow();
        assertEquals(16_001, quote.line());
    }

    @Test
    void overviewIncludesEvidenceFromLateSectionsAndRemainsBudgeted() {
        String body = ("开头说明普通背景。\n\n".repeat(8000)
                + "结尾章节也有独立信息。\n\n".repeat(4000));
        var result = CommunityEvidence.select(List.of(article(body)), "请总结这篇文章");
        assertTrue(result.blocks().stream().anyMatch(b -> b.passage().text().contains("结尾章节")));
        assertTrue(result.blocks().stream().mapToInt(b -> b.passage().text().length()).sum() <= 8000);
    }

    @Test
    void findsEveryCaseInThePreviouslyDownloadedMdnPilot() throws Exception {
        Path root = Path.of("..", ".local", "corpus", "raw", "mdn");
        if (!Files.isDirectory(root)) root = Path.of(".local", "corpus", "raw", "mdn");
        org.junit.jupiter.api.Assumptions.assumeTrue(Files.isDirectory(root));
        Path path;
        try (var files = Files.list(root)) {
            path = files.filter(p -> p.toString().endsWith(".md")).filter(p -> {
                try {
                    return Files.readString(p).contains("slug: Web/HTML/Reference/Elements/input\n");
                } catch (java.io.IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
            }).findFirst().orElse(null);
        }
        org.junit.jupiter.api.Assumptions.assumeTrue(path != null);
        String raw = ReadingPassage.normalize(Files.readString(path));
        String body = raw.split("\n---\n", 2)[1].strip();
        String[][] cases = {
                {"input 设置 autofocus 时，页面加载后会发生什么？", "应该自动拥有焦点"},
                {"inputmode 属性能给手机的虚拟键盘什么提示？", "虚拟键盘配置类型"},
                {"输入框的占位符文本默认是什么颜色？", "半透明或浅灰色"},
                {"input 的 field-sizing 如何让输入框随内容调整尺寸？", "根据内容自动调整尺寸"},
                {"本地化时，为什么相同的数字有两种输入格式，请举例？", "1.000,00"},
                {"为了方便手指点击，表单输入框建议的最小交互区域尺寸是多少？", "44×44"},
        };
        var article = article(body);
        for (var item : cases) {
            var result = CommunityEvidence.select(List.of(article), item[0]);
            assertTrue(result.blocks().stream().anyMatch(b -> b.passage().text().contains(item[1])), item[0]);
        }
    }

    @Test
    void lexicalFallbackRetainsTermsAtAnUnbrokenLineBoundary() {
        String text = "甲".repeat(997) + "退款窗口仅周三开放" + "乙".repeat(10_000);
        var result = ReadingRetrieval.facts(text, "退款窗口仅周三开放", List.of(), 1);
        assertEquals(1, result.size());
        assertNotNull(result.getFirst().cite("周三", "退款窗口仅周三开放"));
    }

    @Test
    void corpusOverviewsRetainTheBeginningAndEndingWithinBudget() throws Exception {
        Path articles = Path.of("../.local/corpus/articles.jsonl");
        if (!Files.isRegularFile(articles)) articles = Path.of(".local/corpus/articles.jsonl");
        org.junit.jupiter.api.Assumptions.assumeTrue(Files.isRegularFile(articles));
        var json = new com.fasterxml.jackson.databind.ObjectMapper();
        int checked = 0;
        try (var lines = Files.newBufferedReader(articles)) {
            String line;
            while ((line = lines.readLine()) != null) {
                String body = ReadingPassage.normalize(json.readTree(line).path("body").asText());
                if (body.length() <= 8000) continue;
                var overview = ReadingRetrieval.summary(body, "概括全文");
                var passages = overview.passages();
                assertTrue(passages.size() <= 8);
                assertTrue(passages.stream().mapToInt(p -> p.text().length()).sum() <= 8000);
                assertTrue(body.stripLeading().startsWith(passages.getFirst().text().stripLeading()));
                assertTrue(body.stripTrailing().endsWith(passages.getLast().text().stripTrailing()));
                for (var p : passages) assertTrue(body.contains(p.text()));
                checked++;
            }
        }
        assertTrue(checked > 0);
        System.out.printf("Long article overview boundaries and budget verified: %d%n", checked);
    }

    @Test
    void aBlankLineBetweenHeadingAndExplanationKeepsTheOriginalCitationLocation() {
        String lead = "入场凭学生证即可打折。";
        String text = "背景材料。\n\n".repeat(6500) + "### 校园票价\n\n" + lead + "\n\n## 开放时间\n\n周末闭馆。";
        var result = CommunityEvidence.select(List.of(article(text)), "校园票价");
        var block = result.blocks().stream().filter(b -> b.passage().text().contains("校园票价")).findFirst().orElseThrow();
        assertTrue(block.passage().text().contains("校园票价\n\n" + lead));
        assertFalse(block.passage().text().contains("周末闭馆"));
        assertEquals(13003, block.citation("有优惠", lead).line());
        var best = ReadingRetrieval.facts(text, "校园票价", List.of(), 1).getFirst();
        assertEquals(13003, best.cite("有优惠", lead).line());
    }

    @Test
    void headingFollowedByAHardCutCannotLoseUnicodeOrShiftLineNumbers() {
        String body = "# 标题\n \n" + "🍎".repeat(1200) + "\n\n### 后记\n\n保留原来的行号。";
        ReadingPassage.windows(body, 800, (offset, passage) -> {
            assertTrue(body.startsWith(passage.text(), offset));
            assertEquals(1 + body.substring(0, offset).chars().filter(c -> c == '\n').count(), passage.line());
            assertTrue(passage.text().length() <= 800);
            assertFalse(Character.isHighSurrogate(passage.text().charAt(passage.text().length() - 1)));
            assertFalse(Character.isLowSurrogate(passage.text().charAt(0)));
        });
    }
}
