package com.tongji.llm.rag;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class CommunityRankerTest {
    @Test
    void findsChineseBigramsAndWholeCaseInsensitiveAsciiWordsAcrossFields() {
        var corpus = List.of(
                new CommunityRanker.Entry(1, "讨论", "方案", "数据库"),
                new CommunityRanker.Entry(2, "Java", "", ""),
                new CommunityRanker.Entry(3, "开发", "JAVA21", "资料"),
                new CommunityRanker.Entry(4, "开发", "java 资料", ""),
                new CommunityRanker.Entry(5, "构建", "JavaScript", null));

        assertEquals(List.of(1L), CommunityRanker.rank("数据库方案", corpus, 5));
        assertEquals(List.of(2L, 4L), CommunityRanker.rank("JAVA", corpus, 5));
        assertEquals(List.of(3L), CommunityRanker.rank("java21", corpus, 5));
        assertEquals(List.of(), CommunityRanker.rank("数 · 库", corpus, 5));
        assertEquals(List.of(), CommunityRanker.rank("……?", corpus, 5));
    }

    @Test
    void repeatedQueryTermsDoNotChangeRanksAndTiesUseTheNumericId() {
        var corpus = List.of(
                new CommunityRanker.Entry(100, "报错", "", ""),
                new CommunityRanker.Entry(2, "报错", "", ""),
                new CommunityRanker.Entry(3, "命令", "", ""));

        assertEquals(List.of(2L, 100L), CommunityRanker.rank("报错 报错 命令外", corpus.subList(0, 2), 5));
        assertEquals(List.of(2L), CommunityRanker.rank("报错", corpus, 1));
        assertEquals(List.of(), CommunityRanker.rank("报错", corpus, 0));
        assertEquals(List.of(), CommunityRanker.rank("报错", List.of(), 5));
    }

    @Test
    void titleReferenceSkipsAmbiguousAndAlreadyRankedMatchesAndFollowsOnlyOne() {
        var corpus = List.of(
                new CommunityRanker.Entry(10, "站内文章", "",
                        "参看《名字一样的文章》《已经排上的文章》《另一次实地记录》。"),
                new CommunityRanker.Entry(20, "名字一样的文章 A", "", ""),
                new CommunityRanker.Entry(30, "名字一样的文章 B", "", ""),
                new CommunityRanker.Entry(40, "已经排上的文章", "", ""),
                new CommunityRanker.Entry(50, "另一次实地记录改订版", "", "详见《另外一份调查报告》。"),
                new CommunityRanker.Entry(60, "另外一份调查报告", "", ""));

        assertEquals(50L, CommunityRanker.referenced(List.of(10L, 40L), corpus));
        assertNull(CommunityRanker.referenced(List.of(40L), corpus));
        assertNull(CommunityRanker.referenced(List.of(999L), corpus));
    }

    @Test
    void ranksDeepEvidenceAndPassageCoverageDoesNotRewardRepeatingOneTerm() {
        var article = new CommunityRanker.Entry(1, "常规", "", "填充".repeat(16_000) + "另一个疑问");
        assertEquals(List.of(1L), CommunityRanker.rank("疑问", List.of(article), 5));
        assertEquals(0.0, CommunityRanker.scorePassage("换锅 18 分钟", "换油十五次"));
        assertTrue(CommunityRanker.scorePassage("换锅 18 分钟", "记录里换锅等了 18 分钟。")
                > CommunityRanker.scorePassage("换锅 18 分钟", "换锅 ".repeat(100)));
    }

    @Test
    void overviewFramingDoesNotDisplaceTheNamedTopic() {
        var corpus = List.of(
                new CommunityRanker.Entry(1, "综合这些文章", "", "梳理常见错误处理方式"),
                new CommunityRanker.Entry(2, "常见错误处理方式", "", "综合这些文章"),
                new CommunityRanker.Entry(3, "Promise", "", "用于异步操作"));
        assertEquals(List.of(3L), CommunityRanker.candidates("请综合这些文章，总结 Promise 的用法和常见错误处理方式。", corpus));
    }

    @Test
    void reproducesRecordedRetrievalExperimentOnTheFiftyDemoArticles() throws IOException {
        Path root = Path.of("tools", "demo-community", "content");
        if (!Files.isDirectory(root)) root = Path.of("..").resolve(root);
        var mapper = new ObjectMapper();
        var articles = new ArrayList<Fixture>();
        try (var files = Files.list(root)) {
            for (Path file : files.filter(path -> path.toString().endsWith(".json")).toList()) {
                for (var article : mapper.readTree(file.toFile())) {
                    var tags = new ArrayList<String>();
                    article.path("tags").forEach(tag -> tags.add(tag.asText()));
                    articles.add(new Fixture(article.path("slug").asText(), article.path("title").asText(),
                            String.join(" ", tags) + " " + article.path("summary").asText(),
                            article.path("body").asText()));
                }
            }
        }
        articles.sort(java.util.Comparator.comparing(Fixture::slug));
        assertEquals(50, articles.size());
        var full = new ArrayList<CommunityRanker.Entry>();
        var metadataOnly = new ArrayList<CommunityRanker.Entry>();
        Map<String, Long> ids = new HashMap<>();
        for (Fixture article : articles) {
            long id = full.size() + 1L;
            ids.put(article.slug(), id);
            full.add(new CommunityRanker.Entry(id, article.title(), article.metadata(), article.body()));
            metadataOnly.add(new CommunityRanker.Entry(id, article.title(), article.metadata(), ""));
        }

        var questions = List.of(
                new Question("零基础学 Java，先做项目还是先补基础？",
                        Set.of("java-first-book-loan", "java-foundation-trace", "java-route-diagnostic")),
                new Question("下课只剩五分钟，平时更快的那队是不是更稳？那次慢是因为换锅吗？",
                        Set.of("median-two-windows", "queue-five-waits")),
                new Question("早八下雨，自己卷饼和去食堂排队哪个更省时间？",
                        Set.of("pocket-breakfast", "canteen-early-eight")),
                new Question("报名表明明只有两个人，一位在备注里按了回车，为什么导入后多出一个人？",
                        Set.of("quoted-csv-notebook")),
                new Question("请求返回 404，为什么没进 catch？", Set.of("mdn-fetch-http-errors")),
                new Question("已经搜山里了，页面为什么又跳回海边？", Set.of("search-slow-response")),
                new Question("校园地图关掉图片后，怎么让新生找到讲堂？", Set.of("alt-campus-directions")),
                new Question("傍晚拍灯塔，怎么同时留下发光的灯和海面上的颜色？", Set.of("coast-blue-hour")),
                new Question("我连循环都跟不下来，今晚要不要硬着头皮把小系统搭起来？",
                        Set.of("java-first-book-loan", "java-foundation-trace", "java-route-diagnostic")),
                new Question("甲平常先出餐，我就剩五分钟了。那回拖了十四分钟，和另一组超时是同一个原因吗？",
                        Set.of("median-two-windows", "queue-five-waits")),
                new Question("明明就两条记录，导入却显示三个人，是不是有人报了两次？", Set.of("quoted-csv-notebook")),
                new Question("怎么才能让上一次的结果别把我刚查到的内容盖掉？", Set.of("search-slow-response")));

        int cardHits = 0;
        int bodyHits = 0;
        int fourBodyHits = 0;
        int referenceHits = 0;
        int filteredHits = 0;
        int before = 0;
        int after = 0;
        for (Question question : questions) {
            List<Long> expected = question.expected().stream().map(ids::get).toList();
            List<Long> top = CommunityRanker.rank(question.query(), full, 3);
            if (CommunityRanker.rank(question.query(), metadataOnly, 3).containsAll(expected)) cardHits++;
            if (top.containsAll(expected)) bodyHits++;
            if (CommunityRanker.rank(question.query(), full, 4).containsAll(expected)) fourBodyHits++;
            Long reference = CommunityRanker.referenced(top, full);
            var withReference = new ArrayList<>(top);
            if (reference != null) withReference.add(reference);
            if (withReference.containsAll(expected)) referenceHits++;
            List<Long> selected = CommunityRanker.candidates(question.query(), full);
            if (selected.containsAll(expected)) filteredHits++;
            before += withReference.size();
            after += selected.size();
            if (question.query().startsWith("下课只剩")) {
                assertTrue(top.contains(ids.get("java-route-diagnostic")));
                assertEquals(Set.copyOf(expected), Set.copyOf(selected));
            }
            if (question.query().startsWith("甲平常")) {
                assertEquals(ids.get("median-two-windows"), top.getFirst());
                assertFalse(top.contains(ids.get("queue-five-waits")));
                assertEquals(ids.get("queue-five-waits"), reference);
            }
        }
        assertEquals(List.of(7, 10, 10, 11), List.of(cardHits, bodyHits, fourBodyHits, referenceHits));
        assertEquals(referenceHits, filteredHits);
        assertTrue(after < before);
        System.out.printf("Reference sets found: %d/12. Candidate count across all questions: %d -> %d%n",
                filteredHits, before, after);
        for (String unknown : List.of("燃气轮机原理", "航天火星是什么", "三文鱼怎么做", "今天天气怎么样")) {
            assertEquals(List.of(), CommunityRanker.candidates(unknown, full));
        }
    }

    private record Fixture(String slug, String title, String metadata, String body) {}
    private record Question(String query, Set<String> expected) {}

    @Test
    void globalRankingCanRescueVerifiedDocumentsButCannotIntroduceUnrelatedOrUnavailableOnes() {
        var entries = new ArrayList<CommunityRanker.Entry>();
        for (long id = 1; id <= 4; id++) entries.add(new CommunityRanker.Entry(id, "机场", "", "接驳巴士"));
        entries.add(new CommunityRanker.Entry(5, "书单", "", "骑行"));
        var order = List.of(4L, 1L, 2L, 3L, 5L);
        assertEquals(List.of(1L, 2L, 3L), CommunityRanker.candidates("机场巴士", entries));
        var fused = CommunityRanker.candidates("机场巴士", entries, order);
        assertEquals(3, fused.size());
        assertTrue(fused.contains(4L));
        assertEquals(fused, CommunityRanker.candidates("机场巴士", entries.reversed(), order));
        var stale = CommunityRanker.candidates("机场巴士", entries, List.of(9L, 5L, 3L));
        assertEquals(List.of(3L), stale);
    }
}
