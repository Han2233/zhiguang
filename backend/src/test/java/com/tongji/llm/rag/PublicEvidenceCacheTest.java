package com.tongji.llm.rag;

import com.tongji.knowpost.model.CommunitySource;
import com.tongji.llm.observe.AiTrace;
import com.tongji.llm.rag.CommunityLibrary.Article;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.*;

class PublicEvidenceCacheTest {
    @Test
    void sharedWindowsPreserveColdEvidenceAndApplyTheCurrentQuestion() {
        var cache = new PublicEvidenceCache();
        var trace = mock(AiTrace.class);
        var row = source(1);
        String body = "# 食堂\n甲窗口等了三分钟。\n\n" + "普通信息。".repeat(120)
                + "\n\n# 换锅\n十八分钟那次恰好遇上换锅。";
        var cold = new Article(row, "actual-sha", body);
        var warm = new Article(row, "actual-sha", body, cache, trace);
        assertEquals(cold, warm);
        assertEquals(cold.hashCode(), warm.hashCode());

        for (var question : List.of("甲窗口等了多久", "哪一次记录提到换锅")) {
            assertEquals(CommunityOverview.extract(cold, question, 100),
                    CommunityOverview.extract(warm, question, 100));
            assertEquals(CommunityEvidence.select(List.of(cold), question),
                    CommunityEvidence.select(List.of(warm), question));
        }
        verify(trace, times(2)).cache("evidence_miss");
        verify(trace, times(2)).cache("evidence_hit");
    }

    @Test
    void changedSourceRevisionOrActualBytesCannotReuseWindows() {
        var cache = new PublicEvidenceCache();
        var trace = mock(AiTrace.class);
        for (var article : List.of(
                new Article(source(1), "sha-1", "初稿正文。", cache, trace),
                new Article(source(2), "sha-1", "初稿正文。", cache, trace),
                new Article(source(2), "sha-2", "更新后的正文。", cache, trace))) {
            assertEquals(article.body(), CommunityOverview.extract(article, "总结", 100)
                    .excerpts().getFirst().passage().text());
        }
        verify(trace, times(3)).cache("evidence_miss");
        verify(trace, never()).cache("evidence_hit");
    }

    private static CommunitySource source(int revision) {
        return new CommunitySource(1L, 2L, "标题", "作者", "", null, "unused", null, null, revision);
    }
}
