package com.tongji.comment;

import com.tongji.comment.CommentStore.Comment;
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
import org.springframework.transaction.annotation.EnableTransactionManagement;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class CommentStoreTest {
    private static final long POST = 388302262587494400L;
    private static final long OTHER_POST = POST + 1L;
    private final AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
    private JdbcTemplate jdbc;
    private CommentStore store;

    @BeforeEach
    void setup() throws Exception {
        var dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("CREATE TABLE users (id BIGINT PRIMARY KEY, nickname VARCHAR(64), avatar VARCHAR(100))");
        jdbc.execute("""
                CREATE TABLE know_posts (id BIGINT PRIMARY KEY, creator_id BIGINT NOT NULL,
                    status VARCHAR(16) NOT NULL, visible VARCHAR(32) NOT NULL)
                """);
        String migration = Files.readString(Path.of("db/migrations/20261215_comments.sql"));
        // Strip storage and collation directives unsupported by the H2 MySQL-compatible parser.
        jdbc.execute(migration.replace(" CHARACTER SET ascii COLLATE ascii_bin", "")
                .replace(" ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci", ""));
        jdbc.update("INSERT INTO users VALUES (1, '知文作者', '/author.jpg'), (2, '读者', '/reader.jpg')");
        jdbc.update("INSERT INTO know_posts VALUES (?, 1, 'published', 'public'), (?, 2, 'published', 'public')",
                POST, OTHER_POST);
        context.register(TransactionConfig.class);
        context.registerBean(JdbcTransactionManager.class, () -> new JdbcTransactionManager(dataSource));
        context.registerBean(CommentStore.class, () -> new CommentStore(jdbc));
        context.refresh();
        store = context.getBean(CommentStore.class);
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
}
