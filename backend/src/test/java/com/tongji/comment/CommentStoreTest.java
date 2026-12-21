package com.tongji.comment;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.auth.token.JwtService;
import com.tongji.comment.CommentStore.Comment;
import com.tongji.knowpost.model.CommunitySource;
import com.tongji.llm.rag.CommunityAnswer.Source;
import com.tongji.llm.rag.PublicCommentAnswer.Result;
import com.tongji.llm.rag.DiscussionWriter;
import com.tongji.llm.rag.DiscussionWriter.Entry;
import com.tongji.comment.CommentStore.Problem;
import com.tongji.comment.CommentStore.Write;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.web.server.ResponseStatusException;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class CommentStoreTest {
    private static final long POST = 388302262587494400L;
    private static final long OTHER_POST = POST + 1L;
    private final AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
    private JdbcTemplate jdbc;
    private CommentStore store;
    private DiscussionStore discussion;
    private DiscussionSummary summaries;
    private final DiscussionWriter writer = mock(DiscussionWriter.class);
    private CommentTasks tasks;
    private CommentAssistantControls controls;
    private final JwtService jwtService = mock(JwtService.class);

    @BeforeEach
    void setup() throws Exception {
        var dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("CREATE TABLE users (id BIGINT PRIMARY KEY, nickname VARCHAR(64), avatar VARCHAR(100))");
        jdbc.execute("""
                CREATE TABLE know_posts (id BIGINT PRIMARY KEY, creator_id BIGINT NOT NULL,
                    status VARCHAR(16) NOT NULL, visible VARCHAR(32) NOT NULL,
                    title VARCHAR(256), content_url VARCHAR(512), content_sha256 VARCHAR(64), content_etag VARCHAR(128))
                """);
        migrate("20261119_feed_versions.sql");
        migrate("20261215_comments.sql");
        migrate("20261215_comment_assistant.sql");
        migrate("20261215_comment_controls.sql");
        jdbc.update("INSERT INTO users VALUES (1, '知文作者', '/author.jpg'), (2, '读者', '/reader.jpg')");
        jdbc.update("""
                INSERT INTO know_posts (id, creator_id, status, visible)
                VALUES (?, 1, 'published', 'public'), (?, 2, 'published', 'public')
                """,
                POST, OTHER_POST);
        context.register(TransactionConfig.class);
        context.registerBean(JdbcTransactionManager.class, () -> new JdbcTransactionManager(dataSource));
        var json = new ObjectMapper();
        context.registerBean(CommentTasks.class, () -> new CommentTasks(jdbc, json, context));
        context.registerBean(DiscussionStore.class, () -> new DiscussionStore(jdbc));
        context.registerBean(CommentStore.class, () -> new CommentStore(jdbc, context.getBean(CommentTasks.class), json));
        context.registerBean(CommentAssistantControls.class,
                () -> new CommentAssistantControls(jwtService, jdbc, context.getBean(CommentStore.class)));
        context.refresh();
        store = context.getBean(CommentStore.class);
        discussion = context.getBean(DiscussionStore.class);
        summaries = new DiscussionSummary(discussion, writer);
        tasks = context.getBean(CommentTasks.class);
        controls = context.getBean(CommentAssistantControls.class);
    }

    private void migrate(String fileName) throws Exception {
        String migration = Files.readString(Path.of("db/migrations", fileName));
        // H2 binds strings as JSON string literals. TEXT preserves the MySQL connector wire format.
        for (String statement : migration.replaceAll("(?m)^--.*$", "")
                .replace(" CHARACTER SET ascii COLLATE ascii_bin", "")
                .replace(" ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci", "")
                .replace(" ENGINE=InnoDB", "").replace("assistant_citations JSON", "assistant_citations TEXT")
                .split(";")) {
            if (statement.isBlank()) continue;
            if (statement.contains("MODIFY author_id") && statement.contains("ADD assistant_task_id")) {
                // MySQL accepts a comma-separated ALTER list. Apply the same schema transitions individually in H2.
                String alter = statement.substring(0, statement.indexOf("MODIFY"));
                var changes = statement.substring(statement.indexOf("MODIFY")).split(",\\s*(?=MODIFY|ADD)");
                for (String change : changes) jdbc.execute(alter + change);
            } else {
                jdbc.execute(statement);
            }
        }
    }

    @AfterEach
    void close() {
        context.close();
        jdbc.execute("SHUTDOWN");
    }

    @Test
    void flatRepliesPreserveParentAndRootAndProvideViewerSpecificMetadata() {
        Comment root = create(POST, 1, null, "我来补充一下");
        Comment child = create(POST, 2, root, "谢谢");
        Comment nested = create(POST, 1, child, "有需要再问");
        String stableRoot = root.id();

        assertEquals(stableRoot, child.rootId());
        assertEquals(stableRoot, nested.rootId());
        assertEquals(child.id(), nested.parentId());
        assertEquals("读者", nested.replyToName());

        var page = store.list(POST, null, null, 10, null);
        assertEquals(3, page.total());
        assertEquals(2, page.items().getFirst().replyCount());
        assertTrue(page.items().getFirst().isAuthor());
        assertFalse(page.items().getFirst().mine());
        var location = store.locate(POST, id(nested), 2L);
        assertEquals(root.id(), location.root().id());
        assertEquals(child.id(), location.parent().id());
        assertTrue(location.parent().mine());
        assertFalse(location.target().mine());
    }

    @Test
    void deletingClearsBodyAndKeepsOnlyNecessaryRootPlaceholder() {
        Comment root = create(POST, 1, null, "根楼");
        Comment reply = create(POST, 2, root, "我的回复");
        Comment nested = create(POST, 1, reply, "追问");
        assertStatus(HttpStatus.NOT_FOUND, () -> store.delete(POST, id(reply), 1L));
        store.delete(POST, id(reply), 2L);
        store.delete(POST, id(root), 1L);
        store.delete(POST, id(root), 1L);
        assertEquals(1, store.list(POST, null, null, 10, 1L).total());
        assertStatus(HttpStatus.NOT_FOUND, () -> store.locate(POST, id(reply), null));

        var result = store.locate(POST, id(nested), 1L);
        assertTrue(result.root().deleted());
        assertFalse(result.root().mine());
        assertNull(result.root().body());
        assertNull(result.root().authorId());
        assertNull(result.root().authorName());
        assertNull(result.root().avatar());
        assertTrue(result.parent().deleted());
        assertEquals("已删除", result.target().replyToName());
        var replies = store.list(POST, id(root), null, 10, null);
        assertEquals(List.of(nested.id()), ids(replies));

        store.delete(POST, id(nested), 1L);
        assertTrue(store.list(POST, null, null, 10, null).items().isEmpty());
        assertStatus(HttpStatus.NOT_FOUND, () -> store.locate(POST, id(root), null));
    }

    @Test
    void usesBothCursorValuesWithTiedTimestampsAndRejectsDifferentScope() {
        Comment first = create(POST, 1, null, "第一");
        Comment second = create(POST, 1, null, "第二");
        Comment a = create(POST, 2, first, "第一个回复");
        Comment b = create(POST, 2, first, "第二个回复");
        jdbc.update("UPDATE knowpost_comment SET created_at_ms = 1234567890");

        var roots = store.list(POST, null, null, 1, null);
        assertEquals(List.of(second.id()), ids(roots));
        var cursor = CommentCursor.decode(roots.nextCursor(), POST, null);
        var moreRoots = store.list(POST, null, cursor, 1, null);
        assertEquals(List.of(first.id()), ids(moreRoots));
        assertNull(moreRoots.nextCursor());
        assertStatus(HttpStatus.BAD_REQUEST, () -> CommentCursor.decode(roots.nextCursor(), POST, id(first)));
        assertStatus(HttpStatus.BAD_REQUEST, () -> CommentCursor.decode(roots.nextCursor(), OTHER_POST, null));

        var replies = store.list(POST, id(first), null, 1, null);
        assertEquals(List.of(a.id()), ids(replies));
        var more = store.list(POST, id(first), CommentCursor.decode(replies.nextCursor(), POST, id(first)), 1, null);
        assertEquals(List.of(b.id()), ids(more));
        assertNull(more.nextCursor());
    }

    @Test
    void readAndWriteStopWhenArticleIsPrivateAndCrossArticleParentsFail() {
        Comment comment = create(POST, 1, null, "公开时可读");
        assertStatus(HttpStatus.NOT_FOUND, () -> create(OTHER_POST, 2, comment, "串楼"));
        assertStatus(HttpStatus.NOT_FOUND, () -> store.locate(OTHER_POST, id(comment), 1L));
        jdbc.update("UPDATE know_posts SET visible = 'private' WHERE id = ?", POST);
        assertStatus(HttpStatus.NOT_FOUND, () -> store.list(POST, null, null, 10, 1L));
        assertStatus(HttpStatus.NOT_FOUND, () -> store.locate(POST, id(comment), 1L));
        assertStatus(HttpStatus.NOT_FOUND, () -> create(POST, 1, comment, "私密回帖"));
        assertStatus(HttpStatus.NOT_FOUND, () -> store.delete(POST, id(comment), 1L));
    }

    @Test
    void concurrentRetriesCreateOneRowAndDeletedContentCannotBeRestoredByReplay() throws Exception {
        var start = new CountDownLatch(1);
        var write = new Write("发一次", null, key());
        Comment saved;
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = executor.submit(() -> { start.await(); return store.create(POST, 1, write); });
            var second = executor.submit(() -> { start.await(); return store.create(POST, 1, write); });
            start.countDown();
            saved = first.get(5, TimeUnit.SECONDS);
            assertEquals(saved.id(), second.get(5, TimeUnit.SECONDS).id());
        }
        assertEquals(1, store.list(POST, null, null, 10, null).total());
        assertStatus(HttpStatus.CONFLICT, () -> store.create(OTHER_POST, 1, write));
        assertStatus(HttpStatus.CONFLICT, () -> store.create(POST, 1, new Write("不同内容", null, write.requestId())));
        store.delete(POST, id(saved), 1L);
        assertStatus(HttpStatus.CONFLICT, () -> store.create(POST, 1, write));
        assertNull(jdbc.queryForObject("SELECT body FROM knowpost_comment WHERE id = ?", String.class, id(saved)));
    }

    @Test
    void explicitMentionQueuesOnceAndPublishesOneCitedReply() {
        Comment noisy = create(POST, 1L, null, "只输入 @知光");
        assertNull(noisy.assistantStatus());
        assertNull(tasks.claim());

        Write explicit = new Write("怎么开始学习？", null, key(), true);
        Comment root = store.create(POST, 1L, explicit);
        assertEquals("pending", root.assistantStatus());
        assertEquals(root.id(), store.create(POST, 1L, explicit).id());
        assertStatus(HttpStatus.CONFLICT, () -> store.create(POST, 1L,
                new Write(explicit.body(), null, explicit.requestId(), false)));
        var job = tasks.claim();
        assertEquals(id(root), job.triggerId());
        assertEquals(root.body(), job.question());
        assertNull(job.root());
        assertNull(job.parent());
        assertEquals("running", store.locate(POST, id(root), 1L).target().assistantStatus());
        assertNull(store.locate(POST, id(root), 2L).target().assistantStatus());
        assertNull(tasks.claim());

        var answer = answer(POST);
        tasks.succeed(job, answer);
        tasks.succeed(job, answer);
        var location = store.locate(POST, id(root), 1L);
        assertEquals("succeeded", location.target().assistantStatus());
        assertEquals(3, location.total());
        assertEquals(1, location.root().replyCount());
        assertTrue(location.assistantReply().assistant());
        assertEquals("知光", location.assistantReply().authorName());
        assertNull(location.assistantReply().authorId());
        assertEquals(answer.citations(), location.assistantReply().citations());
        assertStatus(HttpStatus.NOT_FOUND, () -> store.delete(POST, id(location.assistantReply()), 1L));
    }

    @Test
    void withdrawalOfReplySourceOrArticleHidesPublishedAnswerFromAllReadPaths() {
        Comment context = create(POST, 2L, null, "读者的讨论");
        Comment prompt = store.create(POST, 1L, new Write("和另一篇相比？", id(context), key(), true));
        var job = tasks.claim();
        assertEquals(context.body(), job.parent());
        assertNull(job.root());
        tasks.succeed(job, answer(POST, OTHER_POST));
        Comment reply = store.locate(POST, id(prompt), null).assistantReply();
        assertNotNull(reply);
        jdbc.update("UPDATE know_posts SET visible = 'private' WHERE id = ?", OTHER_POST);
        assertEquals(2, store.list(POST, null, null, 10, null).total());
        assertStatus(HttpStatus.NOT_FOUND, () -> store.locate(POST, id(reply), null));
        var location = store.locate(POST, id(prompt), 1L);
        assertNull(location.assistantReply());
        assertEquals("cancelled", location.target().assistantStatus());
        assertEquals(1, location.root().replyCount());

        store.delete(POST, id(context), 2L);
        assertEquals(1, store.list(POST, null, null, 10, null).total());
        assertNull(jdbc.queryForObject("SELECT body FROM knowpost_comment WHERE id = ?", String.class, id(reply)));
    }

    @Test
    void followsOnlyTheActualParentChainAndWithdrawsWhenAnIntermediateIsDeleted() {
        var root = create(POST, 2L, null, "活动安排");
        var oldest = create(POST, 1L, root, "只有周六能提前进场");
        var older = create(POST, 2L, oldest, "我周六到，先走东门");
        var parent = create(POST, 1L, older, "改走北门");
        create(POST, 2L, older, "旁支走南门");
        var first = store.create(POST, 2L, new Write("为什么？", id(parent), key(), true));
        var job = tasks.claim();
        var expected = List.of(new ReplyTrail.Turn("reader", root.body()),
                new ReplyTrail.Turn("author", oldest.body()),
                new ReplyTrail.Turn("reader", older.body()),
                new ReplyTrail.Turn("author", parent.body()));
        assertEquals(expected, job.trail());
        assertEquals(expected, ReplyTrail.read(jdbc, POST, id(first)));
        assertEquals(List.of(), ReplyTrail.read(jdbc, OTHER_POST, id(first)));
        tasks.succeed(job, answer(POST));
        assertNotNull(store.locate(POST, id(first), 2L).assistantReply());

        var second = store.create(POST, 2L, new Write("我该怎么做？", id(parent), key(), true));
        var pending = tasks.claim();
        store.delete(POST, id(older), 2L);
        tasks.succeed(pending, answer(POST));
        assertNull(store.locate(POST, id(first), 2L).assistantReply());
        assertNull(store.locate(POST, id(second), 2L).assistantReply());
        assertEquals(List.of(), ReplyTrail.read(jdbc, POST, id(first)));

        // Ensure the deletion predates this new question even on a coarse clock.
        jdbc.update("UPDATE knowpost_comment SET deleted_at_ms = created_at_ms WHERE id = ?", id(older));
        store.create(POST, 2L, new Write("为什么要换门？", id(parent), key(), true));
        assertEquals(List.of(new ReplyTrail.Turn("reader", root.body()),
                new ReplyTrail.Turn("author", parent.body())), tasks.claim().trail());
    }

    @Test
    void sweepsSkipIdleQueuesAndClaimStillOwnsTheLease() {
        assertFalse(tasks.hasReadyJob());
        store.create(POST, 1L, new Write("请解释文章", null, key(), true));
        assertTrue(tasks.hasReadyJob());
        var first = tasks.claim();
        assertFalse(tasks.hasReadyJob());
        jdbc.update("UPDATE knowpost_comment_task SET lease_until_ms = 1 WHERE id = ?", first.taskId());
        assertTrue(tasks.hasReadyJob());
        assertTrue(tasks.claim().generation() > first.generation());
    }

    @Test
    void reclaimedLeaseRejectsOldCompletionAndRechecksVersionsBeforePublication() {
        Comment root = store.create(POST, 1L, new Write("请解释文章", null, key(), true));
        var first = tasks.claim();
        jdbc.update("UPDATE knowpost_comment_task SET lease_until_ms = 1 WHERE id = ?", first.taskId());
        var next = tasks.claim();
        assertTrue(next.generation() > first.generation());
        tasks.succeed(first, answer(POST));
        assertNull(store.locate(POST, id(root), 1L).assistantReply());

        var old = answer(POST);
        jdbc.update("UPDATE know_posts SET title = '新题名' WHERE id = ?", POST);
        tasks.succeed(next, old);
        var location = store.locate(POST, id(root), 1L);
        assertNull(location.assistantReply());
        assertEquals("cancelled", location.target().assistantStatus());
    }

    @Test
    void expiredTaskWindowEndsBeforeAnotherLeaseAndAllowsOneUserRetry() {
        Comment root = store.create(POST, 1L, new Write("问题", null, key(), true));
        var first = tasks.claim();
        jdbc.update("UPDATE knowpost_comment_task SET ready_at_ms = 0, lease_until_ms = 1 WHERE id = ?", first.taskId());
        assertNull(tasks.claim());
        tasks.succeed(first, answer(POST));
        assertNull(store.locate(POST, id(root), 1L).assistantReply());
        assertEquals("failed", store.locate(POST, id(root), 1L).target().assistantStatus());
        store.retry(POST, id(root), 1L);
        var manual = tasks.claim();
        assertEquals(1, manual.attempt());
        tasks.failPermanently(manual);
        assertFalse(tasks.hasReadyJob());
        assertEquals("failed", store.locate(POST, id(root), 1L).target().assistantStatus());
        assertStatus(HttpStatus.CONFLICT, () -> store.retry(POST, id(root), 1L));
    }

    @Test
    void retriesExhaustAutomaticallyAndOnlyTheRequesterCanRequeue() {
        Comment root = store.create(POST, 1L, new Write("问题", null, key(), true));
        for (int i = 1; i <= 3; i++) {
            var job = tasks.claim();
            assertEquals(i, job.attempt());
            tasks.fail(job);
            jdbc.update("UPDATE knowpost_comment_task SET ready_at_ms = ? WHERE id = ?",
                    System.currentTimeMillis() - 1, job.taskId());
        }
        assertEquals("failed", store.locate(POST, id(root), 1L).target().assistantStatus());
        assertStatus(HttpStatus.NOT_FOUND, () -> store.retry(POST, id(root), 2L));
        assertEquals("pending", store.retry(POST, id(root), 1L).assistantStatus());
        var retry = tasks.claim();
        assertEquals(1, retry.attempt());
        store.delete(POST, id(root), 1L);
        tasks.succeed(retry, answer(POST));
        assertEquals(0, store.list(POST, null, null, 10, null).total());
    }

    @Test
    void quotaAndArticleOptOutRollBackOnlyAssistantRequests() {
        Comment root = create(POST, 1L, null, "根楼");
        for (int i = 0; i < 5; i++) {
            store.create(POST, 1L, new Write("问题", id(root), key(), true));
        }
        assertStatus(HttpStatus.TOO_MANY_REQUESTS,
                () -> store.create(POST, 1L, new Write("第六个问题", id(root), key(), true)));
        assertEquals(6, store.list(POST, null, null, 10, null).total());
        jdbc.update("INSERT INTO knowpost_assistant_disabled (post_id) VALUES (?)", POST);
        assertFalse(store.list(POST, null, null, 10, null).assistantEnabled());
        assertStatus(HttpStatus.CONFLICT,
                () -> store.create(POST, 1L, new Write("关闭后不能问", null, key(), true)));
        assertNull(tasks.claim());
        assertEquals(7, store.locate(POST, id(create(POST, 1L, root, "普通回复")), null).total());
    }

    @Test
    void ownerCanDisableAndReenableWhileRevokingPendingAndRunningTasks() {
        Comment completed = store.create(POST, 2L, new Write("已回答", null, key(), true));
        tasks.succeed(tasks.claim(), answer(POST));
        Comment running = store.create(POST, 2L, new Write("进行中", null, key(), true));
        var lease = tasks.claim();
        Comment pending = store.create(POST, 2L, new Write("待处理", null, key(), true));
        Jwt owner = token(1L, "access");
        Jwt reader = token(2L, "access");

        assertControlStatus(HttpStatus.UNAUTHORIZED, () -> controls.setEnabled(POST, false, null));
        assertControlStatus(HttpStatus.NOT_FOUND, () -> controls.setEnabled(POST, false, reader));
        assertTrue(store.list(POST, null, null, 10, null).assistantEnabled());
        controls.setEnabled(POST, false, owner);
        controls.setEnabled(POST, false, owner);
        assertFalse(store.list(POST, null, null, 10, null).assistantEnabled());

        assertEquals("cancelled", store.locate(POST, id(running), 2L).target().assistantStatus());
        assertEquals("cancelled", store.locate(POST, id(pending), 2L).target().assistantStatus());
        tasks.succeed(lease, answer(POST));
        assertNull(store.locate(POST, id(running), 2L).assistantReply());
        assertNotNull(store.locate(POST, id(completed), null).assistantReply());

        controls.setEnabled(POST, true, owner);
        assertTrue(store.list(POST, null, null, 10, null).assistantEnabled());
        assertNull(tasks.claim());
        assertEquals("pending", store.create(POST, 2L, new Write("重新开启后提问", null, key(), true))
                .assistantStatus());
    }

    @Test
    void reportsRequireAnAuthenticatedReaderAndAVisibleAiReplyAndDeduplicate() {
        Comment prompt = store.create(POST, 2L, new Write("请知光解释", null, key(), true));
        tasks.succeed(tasks.claim(), answer(POST));
        long replyId = id(store.locate(POST, id(prompt), null).assistantReply());
        Jwt reader = token(2L, "access");
        assertControlStatus(HttpStatus.UNAUTHORIZED, () -> controls.report(POST, replyId, token(2L, "refresh")));
        assertControlStatus(HttpStatus.NOT_FOUND, () -> controls.report(POST, id(prompt), reader));
        assertControlStatus(HttpStatus.NOT_FOUND, () -> controls.report(OTHER_POST, replyId, reader));

        controls.report(POST, replyId, reader);
        controls.report(POST, replyId, reader);
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM knowpost_assistant_report WHERE comment_id = ?",
                Integer.class, replyId));
        controls.report(POST, replyId, token(1L, "access"));
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM knowpost_assistant_report WHERE comment_id = ?",
                Integer.class, replyId));
        store.delete(POST, id(prompt), 2L);
        assertControlStatus(HttpStatus.NOT_FOUND, () -> controls.report(POST, replyId, reader));
    }

    @Test
    void discussionOnlyIncludesVisibleHumansFromOneArticleAndDoesNotPublish() {
        assertEquals("empty", summaries.summarize(POST).mode());
        create(OTHER_POST, 1, null, "另一个讨论");
        Comment root = store.create(POST, 2L, new Write("为什么？", null, key(), true));
        tasks.succeed(tasks.claim(), answer(POST));
        Comment deleted = create(POST, 1, root, "撤回这句");
        store.delete(POST, id(deleted), 1L);
        var single = summaries.summarize(POST);
        assertEquals("quotes", single.mode());
        assertEquals(1, single.total());
        assertEquals("为什么？", single.points().getFirst().sources().getFirst().quote());
        verifyNoInteractions(writer);
        Comment child = create(POST, 1, root, "我来补充");
        var snapshot = discussion.read(POST);
        assertEquals(List.of(new Entry(root.id(), root.id(), null, false, root.body()),
                new Entry(child.id(), root.id(), root.id(), true, child.body())), snapshot.entries());
        when(writer.summarize(snapshot.entries())).thenReturn(List.of(new DiscussionWriter.Point("author",
                "作者有补充", List.of(new DiscussionWriter.Source(child.id(), child.body(), true)))));
        var result = summaries.summarize(POST);
        assertEquals("summary", result.mode());
        assertEquals(2, result.sampled());
        assertSame(result, summaries.summarize(POST));
        assertEquals(3, store.list(POST, null, null, 10, null).total());
        store.delete(POST, id(child), 1);
        create(POST, 2, root, "新回复");
        var replacement = summaries.summarize(POST);
        assertEquals("quotes", replacement.mode());
        assertEquals("新回复", replacement.points().getFirst().sources().getFirst().quote());
    }

    @Test
    void retriesAfterDegradedQuotesAndCachesAValidSummary() {
        create(POST, 1, null, "作者说明");
        var comment = create(POST, 2, null, "读者建议");
        var points = List.of(new DiscussionWriter.Point("reader", "读者提出了一个建议",
                List.of(new DiscussionWriter.Source(comment.id(), comment.body(), false))));
        when(writer.summarize(anyList())).thenReturn(List.of(), points);

        assertEquals("quotes", summaries.summarize(POST).mode());
        var ready = summaries.summarize(POST);
        assertEquals("summary", ready.mode());
        assertSame(ready, summaries.summarize(POST));
        verify(writer, times(2)).summarize(anyList());
    }

    @Test
    void invalidatesInFlightSummariesEvenIfAnUncitedCommentWasDeleted() {
        var removed = create(POST, 1, null, "过期内容");
        create(POST, 2, null, "会留下");
        when(writer.summarize(anyList())).thenAnswer(invocation -> {
            store.delete(POST, id(removed), 1L);
            return List.of();
        });
        assertStatus(HttpStatus.CONFLICT, () -> summaries.summarize(POST));
        assertEquals(1, summaries.summarize(POST).total());
    }

    @Test
    void cachedDiscussionRespectsAuthorSwitchPublicationAndSourceRevision() {
        create(POST, 1, null, "第一条");
        create(POST, 2, null, "第二条");
        var initial = summaries.summarize(POST);
        var owner = token(1L, "access");
        controls.setEnabled(POST, false, owner);
        assertStatus(HttpStatus.NOT_FOUND, () -> summaries.summarize(POST));
        controls.setEnabled(POST, true, owner);
        jdbc.update("UPDATE know_posts SET visible='private' WHERE id=?", POST);
        assertStatus(HttpStatus.NOT_FOUND, () -> summaries.summarize(POST));
        jdbc.update("UPDATE know_posts SET visible='public',status='draft' WHERE id=?", POST);
        assertStatus(HttpStatus.NOT_FOUND, () -> summaries.summarize(POST));
        jdbc.update("UPDATE know_posts SET status='published' WHERE id=?", POST);
        jdbc.update("INSERT INTO know_post_feed_versions VALUES (?,1)", "source:" + POST);
        assertNotSame(initial, summaries.summarize(POST));
    }

    @Test
    void busyDiscussionIncludesOlderAndNewerThreadsQuestionsDissentAndAuthorWithinBudget() {
        var old = create(POST, 2, null, "第一楼？");
        for (int i = 0; i < 41; i++) create(POST, 2, old, "重复意见");
        var dissent = create(POST, 2, old, "不过我实际遇到了相反的情况");
        var clarification = create(POST, 1, dissent, "我会这样处理");
        for (int i = 0; i < 44; i++) create(POST, 2, old, "留言" + i + "哈".repeat(320));
        var recent = create(POST, 2, null, "新楼");
        var sample = discussion.read(POST);
        assertEquals(89, sample.version().total());
        var rows = sample.entries();
        assertTrue(rows.size() <= 40);
        assertTrue(rows.stream().mapToInt(e -> e.body().length()).sum() <= 8000);
        assertTrue(rows.stream().map(Entry::id).toList().containsAll(
                List.of(old.id(), dissent.id(), clarification.id(), recent.id())));
        assertEquals(1, rows.stream().filter(e -> e.body().equals("重复意见")).count());
    }

    @Test
    void privateReadingCanOnlyUseLiveHumansInTheSameEnabledPublicDiscussion() {
        var source = new PrivateCommentSource(jdbc);
        var root = store.create(POST, 2L, new Write("请知光解释", null, key(), true));
        tasks.succeed(tasks.claim(), answer(POST));
        var ai = store.locate(POST, id(root), null).assistantReply();
        var reply = create(POST, 1L, root, "作者补充");
        var ids = java.util.Set.of(id(root), id(reply));
        assertEquals(new PrivateCommentSource.Text(root.body(), false), source.read(POST, id(root)));
        assertEquals(new PrivateCommentSource.Text(reply.body(), true,
                List.of(new ReplyTrail.Turn("reader", root.body()))), source.read(POST, id(reply)));
        assertNull(source.read(POST, id(ai)));
        assertNull(source.read(OTHER_POST, id(root)));
        assertTrue(source.allVisible(POST, ids));
        assertFalse(source.allVisible(OTHER_POST, ids));
        assertFalse(source.allVisible(POST, java.util.Set.of(id(ai))));
        var owner = token(1L, "access");
        controls.setEnabled(POST, false, owner);
        assertNull(source.read(POST, id(reply)));
        assertFalse(source.allVisible(POST, ids));
        controls.setEnabled(POST, true, owner);
        store.delete(POST, id(reply), 1L);
        assertFalse(source.allVisible(POST, ids));
        assertNull(source.read(POST, id(reply)));
        jdbc.update("UPDATE know_posts SET visible='private' WHERE id=?", POST);
        assertNull(source.read(POST, id(root)));
        assertFalse(source.allVisible(POST, java.util.Set.of(id(root))));
    }

    private Jwt token(long userId, String type) {
        Jwt jwt = mock(Jwt.class);
        when(jwtService.extractUserId(jwt)).thenReturn(userId);
        when(jwtService.extractTokenType(jwt)).thenReturn(type);
        return jwt;
    }

    private static void assertControlStatus(HttpStatus expected, Runnable action) {
        assertEquals(expected, assertThrows(ResponseStatusException.class, action::run).getStatusCode());
    }

    private static Result answer(Long... ids) {
        List<CommunitySource> sources = java.util.Arrays.stream(ids)
                .map(id -> new CommunitySource(id, id == POST ? 1L : 2L, null, null, null,
                        null, null, null, null, 0L))
                .toList();
        var source = sources.getFirst();
        return new Result("作者建议从借书台开始。",
                List.of(new Source(source.id().toString(), "题名", "作者", source.version(),
                        "a".repeat(64), "借书台项目", 1, 1)), sources);
    }

    private Comment create(long post, long author, Comment parent, String text) {
        return store.create(post, author, new Write(text, parent == null ? null : id(parent), key()));
    }

    private static String key() {
        return UUID.randomUUID().toString().replace("-", "");
    }

    private static long id(Comment comment) {
        return Long.parseLong(comment.id());
    }

    private static List<String> ids(CommentStore.Page page) {
        return page.items().stream().map(Comment::id).toList();
    }

    private static void assertStatus(HttpStatus expected, Runnable action) {
        assertEquals(expected, assertThrows(Problem.class, action::run).status);
    }

    @EnableTransactionManagement(proxyTargetClass = true)
    static class TransactionConfig {}

    @Test
    void selectionKeepsAnUnmarkedExceptionWithItsOwnParentInsteadOfFillingSlotsWithCopies() {
        for (int place : List.of(3, 527, 1997)) {
            var entries = new ArrayList<Entry>();
            for (int i = 1; i <= 2000; i++) {
                String id = Integer.toString(i);
                String parent = Integer.toString(place - 1);
                if (i == place) entries.add(new Entry(id, parent, parent, false, "晚上的接驳站临时关了，请绕到北门。"));
                else if (i == place - 1) entries.add(new Entry(id, id, null, false, "返程在哪儿坐车？"));
                else if (i == 19) entries.add(new Entry(id, id, null, true, "更新，只限周日。"));
                else entries.add(new Entry(id, id, null, false, "坐车比步行方便。"));
            }
            var kept = DiscussionStore.sample(entries);
            assertTrue(kept.stream().map(Entry::id).toList().containsAll(
                    List.of(Integer.toString(place), Integer.toString(place - 1), "19")));
            assertEquals(1, kept.stream().filter(e -> e.body().equals("坐车比步行方便。")).count());
            assertEquals(kept, DiscussionStore.sample(entries));
        }
    }

    @Test
    void overflowQueryRetainsEarlyAuthorAndRecentHumanWhileReportingFullSize() {
        jdbc.update("""
                INSERT INTO knowpost_comment(post_id, author_id, request_id, body, created_at_ms)
                SELECT ?, CASE WHEN x=3 THEN 1 ELSE 2 END, LPAD(CAST(x AS VARCHAR),32,'0'),
                CASE WHEN x=3 THEN '改到周六上午。' WHEN x=10051 THEN '门口有一段台阶。'
                     ELSE '路上有树荫。' END, x FROM SYSTEM_RANGE(1,10051)
                """, POST);
        var snapshot = discussion.read(POST);
        assertEquals(10051, snapshot.version().total());
        assertTrue(snapshot.entries().stream().anyMatch(Entry::isAuthor));
        assertTrue(snapshot.entries().stream().anyMatch(e -> e.body().contains("台阶")));
        assertTrue(discussion.matches(snapshot));
        assertTrue(snapshot.entries().size() <= 40);
    }

    @Test
    void rechecksCachedQuotesEvenIfARedactionDidNotChangeTheThreadCounters() {
        Comment reader = create(POST, 2, null, "之前的原话");
        create(POST, 1, null, "另一条补充");
        // Exercise a genuinely cached response, not the retryable multi-comment fallback.
        when(writer.summarize(discussion.read(POST).entries())).thenReturn(List.of(
                new DiscussionWriter.Point("reader", "读者有补充",
                        List.of(new DiscussionWriter.Source(reader.id(), reader.body(), false)))));
        var before = summaries.summarize(POST);
        assertEquals("summary", before.mode());
        assertSame(before, summaries.summarize(POST));
        jdbc.update("UPDATE knowpost_comment SET body='新内容' WHERE id=?", id(reader));
        var refreshed = summaries.summarize(POST);
        assertNotSame(before, refreshed);
        assertTrue(refreshed.points().stream().flatMap(point -> point.sources().stream())
                .anyMatch(source -> source.quote().equals("新内容")));
    }

    @Test
    void privateMaterialAndSavedChatDependOnAncestorsButNotTheAdjacentBranch() {
        var source = new PrivateCommentSource(jdbc);
        var root = create(POST, 2L, null, "两个入口都能走吗");
        var older = create(POST, 1L, root, "周末北门关闭，改走西门");
        var target = create(POST, 2L, older, "那我照这个办");
        var other = create(POST, 1L, root, "另一个展览从东门进");
        var ids = java.util.Set.of(id(target));
        assertEquals(List.of(new ReplyTrail.Turn("reader", root.body()),
                new ReplyTrail.Turn("author", older.body())), source.read(POST, id(target)).ancestors());
        store.delete(POST, id(other), 1L);
        assertTrue(source.allVisible(POST, ids));
        store.delete(POST, id(older), 1L);
        assertFalse(source.allVisible(POST, ids));
        assertNull(source.read(POST, id(target)));
    }

    @Test
    void followingAnAssistantReplyUsesItsHumanQuestionButNotTheGeneratedText() {
        var root = create(POST, 1L, null, "周末活动");
        var original = store.create(POST, 2L, new Write("该从哪个入口进？", id(root), key(), true));
        tasks.succeed(tasks.claim(), answer(POST));
        var ai = store.locate(POST, id(original), null).assistantReply();
        var next = store.create(POST, 2L, new Write("为什么？", id(ai), key(), true));
        var claimed = tasks.claim();
        assertEquals(List.of(new ReplyTrail.Turn("author", root.body()),
                new ReplyTrail.Turn("reader", original.body())), claimed.trail());
        store.delete(POST, id(original), 2L);
        tasks.succeed(claimed, answer(POST));
        assertNull(store.locate(POST, id(next), 2L).assistantReply());
    }
}
