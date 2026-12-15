package com.tongji.llm.rag;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.knowpost.model.CommunitySource;
import com.tongji.llm.rag.CommunityLibrary.Article;
import com.tongji.llm.rag.CommunityLibrary.SourceChanged;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class LearningTrackTest {
    private static final List<Article> articles = new ArrayList<>();

    @BeforeAll
    static void loadSampleArticles() throws IOException {
        var mapper = new ObjectMapper();
        for (String file : List.of("engineering", "engineering-web", "campus")) {
            for (var post : mapper.readTree(Path.of("../tools/demo-community/content", file + ".json").toFile())) {
                String body = ReadingPassage.normalize(post.get("body").asText());
                String sha = ArticleBodyReader.sha256(body.getBytes(StandardCharsets.UTF_8));
                long id = 9_100_000_000_000_000L + articles.size();
                var source = new CommunitySource(id, 1L, post.get("title").asText(),
                        post.get("author").asText(), "", "", "https://example.com/" + id, sha, null, 1L);
                articles.add(new Article(source, sha, body));
            }
        }
    }

    @Test
    void everyTrackFitsTheTimeBudgetAndCitesItsCurrentArticles() {
        for (LearningTrack track : LearningTrack.values()) {
            for (boolean advanced : List.of(false, true)) {
                var shortPlan = plan(track, advanced, 1);
                var longPlan = plan(track, advanced, 2);
                assertEquals(2, shortPlan.size());
                assertEquals(3, longPlan.size());
                assertEquals(shortPlan, longPlan.subList(0, 2));
                assertEquals(30, minutesFor(longPlan, 1));
                assertEquals(30, minutesFor(longPlan, 2));
                assertNotEquals(plan(track, false, 1), plan(track, true, 1));

                for (var step : longPlan) {
                    var source = step.source();
                    var article = articles.stream().filter(item -> item.row().id().toString().equals(source.postId()))
                            .findFirst().orElseThrow();
                    assertEquals(article.pageSha(), source.contentSha256());
                    assertEquals(article.row().version(), source.version());
                    assertTrue(article.body().split("\n")[source.line() - 1].contains(source.quote()),
                            () -> track + " has a broken quote for " + step.title());
                }
            }
        }
    }

    @Test
    void verifiesTheWholePlanAfterCoachingAndKeepsWorkingWhenTipsAreUnavailable() {
        var library = mock(CommunityLibrary.class);
        var coach = mock(LearningCoach.class);
        var service = new CommunityAssistant(library, mock(CommunityWriter.class), coach);
        var track = LearningTrack.JAVA;
        var pool = articles.stream().map(Article::row).toList();
        var rows = track.select(pool, false, 2);
        var steps = plan(track, false, 2);
        when(library.current(null)).thenReturn(pool);
        when(library.read(rows)).thenReturn(Mono.just(articles.stream()
                .filter(article -> rows.contains(article.row())).toList()));
        var reply = Sinks.<List<String>>one();
        when(coach.advise(track, false, 2, "练分支", steps)).thenReturn(reply.asMono(), Mono.empty());
        var request = service.plan(1L, track, false, 2, "练分支");
        var first = request.toFuture();
        assertThrows(CommunityAssistant.Busy.class, request::block);
        reply.tryEmitValue(List.of("提示一", "提示二", "提示三"));
        var complete = first.join();
        assertEquals(steps, complete.steps());
        assertEquals(3, complete.tips().size());
        assertFalse(service.valid(2L, complete.contextId()));
        assertTrue(service.valid(1L, complete.contextId()));
        assertTrue(request.block().tips().isEmpty());
        doNothing().doThrow(new SourceChanged()).when(library).verify(rows);
        assertThrows(SourceChanged.class, request::block);
    }

    @Test
    void rejectsMissingAmbiguousOrEditedArticles() {
        var track = LearningTrack.JAVA;
        var pool = articles.stream().map(Article::row).toList();
        var selected = track.select(pool, true, 1);
        var missing = pool.stream().filter(source -> !source.equals(selected.getFirst())).toList();
        assertThrows(SourceChanged.class, () -> track.select(missing, true, 1));

        var ambiguous = new ArrayList<>(pool);
        var first = selected.getFirst();
        ambiguous.add(new CommunitySource(-1L, 9L, first.title(), "", "", "", "", "", "", 1L));
        assertThrows(SourceChanged.class, () -> track.select(ambiguous, true, 1));

        var edited = new ArrayList<>(articles);
        edited.replaceAll(source -> source.row().equals(first)
                ? new Article(first, "changed", "正文已经更新。") : source);
        assertThrows(SourceChanged.class, () -> track.plan(edited, true, 1));
    }

    private static List<LearningTrack.Step> plan(LearningTrack track, boolean advanced, int days) {
        var sources = track.select(articles.stream().map(Article::row).toList(), advanced, days);
        return track.plan(articles.stream().filter(article -> sources.contains(article.row())).toList(), advanced, days);
    }

    private static int minutesFor(List<LearningTrack.Step> steps, int day) {
        return steps.stream().filter(step -> step.day() == day).mapToInt(LearningTrack.Step::minutes).sum();
    }
}
