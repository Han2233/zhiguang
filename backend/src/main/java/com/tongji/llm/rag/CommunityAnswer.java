package com.tongji.llm.rag;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.tongji.llm.rag.CommunityLibrary.Article;

import java.util.List;
import java.util.Objects;

/** Wire types. Article IDs remain strings all the way to the browser. */
public sealed interface CommunityAnswer {
    String type();

    record Source(String postId, String title, String author, String version, String contentSha256,
                  String quote, int line, int endLine) {
        static Source of(Article article, String quote, int line, int endLine) {
            var row = article.row();
            String title = row.title() == null || row.title().isBlank() ? "未命名知文" : row.title();
            return new Source(row.id().toString(), title, Objects.toString(row.author(), ""),
                    row.version(), article.pageSha(), quote, line, endLine);
        }
    }

    record Notice(String type, String text) implements CommunityAnswer {}
    record Sources(String type, List<Source> sources) implements CommunityAnswer {}
    record Claim(String type, String text, List<Source> citations) implements CommunityAnswer {}
    record Failure(String type, String code, String text) implements CommunityAnswer {}
    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Done(String type, String contextId) implements CommunityAnswer {}
}
