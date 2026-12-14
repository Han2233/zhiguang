package com.tongji.comment;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.llm.rag.CommunityAnswer.Source;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

@Repository
@RequiredArgsConstructor
class CommentStore {
    private static final String POST = """
            SELECT creator_id FROM know_posts WHERE id = ? AND status = 'published' AND visible = 'public'
            """;
    private static final String LIVE_REPLIES = "r.post_id = c.post_id AND r.root_id = c.id AND "
            + CommentTasks.liveComment("r");
    private static final String VIEW = """
            SELECT c.id, COALESCE(c.root_id, c.id) AS root_id, c.parent_id, c.author_id, c.body,
                   c.created_at_ms, author.nickname, author.avatar, c.assistant_task_id, c.assistant_citations,
                   CASE WHEN %s THEN '已删除'
                        WHEN parent.assistant_task_id IS NOT NULL THEN '知光'
                        ELSE parent_author.nickname END AS reply_to_name,
                   CASE WHEN c.root_id IS NULL THEN (
                      SELECT COUNT(*) FROM knowpost_comment r WHERE %s
                   ) ELSE 0 END AS reply_count,
                   CASE WHEN %s THEN 0 ELSE 1 END AS hidden,
                   CASE WHEN task.state = 'succeeded' AND (result.id IS NULL OR NOT (%s)) THEN 'cancelled'
                        ELSE task.state END AS task_state,
                   CASE WHEN result.id IS NOT NULL AND %s THEN result.id END AS result_id
            FROM knowpost_comment c
            LEFT JOIN users author ON author.id = c.author_id AND c.deleted_at_ms IS NULL
            LEFT JOIN knowpost_comment parent ON parent.id = c.parent_id AND parent.post_id = c.post_id
            LEFT JOIN users parent_author ON parent_author.id = parent.author_id AND parent.deleted_at_ms IS NULL
            LEFT JOIN knowpost_comment_task task ON task.trigger_id = c.id
            LEFT JOIN knowpost_comment result ON result.assistant_task_id = task.id
            WHERE c.post_id = ?
            """.formatted("parent.id IS NOT NULL AND NOT (" + CommentTasks.liveComment("parent") + ")",
            LIVE_REPLIES, CommentTasks.liveComment("c"), CommentTasks.liveComment("result"),
            CommentTasks.liveComment("result"));
    private static final String ROW = """
            SELECT c.id, c.post_id, c.root_id, c.parent_id, c.author_id, c.body,
                   c.assistant_task_id, task.id AS queued_task_id
            FROM knowpost_comment c LEFT JOIN knowpost_comment_task task ON task.trigger_id = c.id
            """;
    private final JdbcTemplate jdbc;
    private final CommentTasks tasks;
    private final ObjectMapper json;

    record Cursor(long createdAt, long id) {}
    record Write(String body, Long parentId, String requestId, boolean askAssistant) {
        Write(String body, Long parentId, String requestId) { this(body, parentId, requestId, false); }
    }
    record Page(List<Comment> items, String nextCursor, long total, boolean assistantEnabled) {
        Page(List<Comment> items, String nextCursor, long total) { this(items, nextCursor, total, true); }
    }
    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Location(Comment root, Comment parent, Comment target, Comment assistantReply, long total) {}
    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Comment(String id, String rootId, String parentId, String authorId, String authorName,
                   String avatar, String replyToName, boolean isAuthor, boolean mine, String body,
                   boolean deleted, String createdAt, long replyCount, boolean assistant, String assistantStatus,
                   String assistantReplyId, List<Source> citations) {
        Comment(String id, String rootId, String parentId, String authorId, String authorName,
                String avatar, String replyToName, boolean isAuthor, boolean mine, String body,
                boolean deleted, String createdAt, long replyCount) {
            this(id, rootId, parentId, authorId, authorName, avatar, replyToName, isAuthor, mine, body,
                    deleted, createdAt, replyCount, false, null, null, null);
        }
    }
    private record Row(long id, long postId, Long rootId, Long parentId, Long authorId, String body,
                       Long assistantTaskId, boolean askedAssistant) {}

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Page list(long postId, Long rootId, Cursor cursor, int limit, Long viewer) {
        long creatorId = publicPost(postId, false);
        boolean roots = rootId == null;
        List<Object> args = new ArrayList<>();
        args.add(postId);
        StringBuilder query = new StringBuilder(VIEW);
        if (roots) {
            query.append(" AND c.root_id IS NULL AND (c.deleted_at_ms IS NULL OR ")
                    .append("EXISTS (SELECT 1 FROM knowpost_comment r WHERE ").append(LIVE_REPLIES).append("))");
        } else {
            Comment root = visible(postId, rootId, creatorId, viewer);
            if (!root.id().equals(root.rootId())) throw missing();
            query.append(" AND c.root_id = ? AND ").append(CommentTasks.liveComment("c"));
            args.add(rootId);
        }
        if (cursor != null) {
            query.append(roots ? " AND (c.created_at_ms < ? OR (c.created_at_ms = ? AND c.id < ?))"
                    : " AND (c.created_at_ms > ? OR (c.created_at_ms = ? AND c.id > ?))");
            args.add(cursor.createdAt());
            args.add(cursor.createdAt());
            args.add(cursor.id());
        }
        query.append(roots ? " ORDER BY c.created_at_ms DESC, c.id DESC" :
                " ORDER BY c.created_at_ms ASC, c.id ASC").append(" LIMIT ?");
        args.add(limit + 1);
        List<Comment> items = jdbc.query(query.toString(), viewMapper(creatorId, viewer), args.toArray());
        String nextCursor = null;
        if (items.size() > limit) {
            items = List.copyOf(items.subList(0, limit));
            Comment last = items.getLast();
            nextCursor = CommentCursor.encode(postId, rootId, new Cursor(Instant.parse(last.createdAt()).toEpochMilli(),
                    Long.parseLong(last.id())));
        }
        return new Page(items, nextCursor, count(postId), tasks.enabled(postId));
    }

    private long count(long postId) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM knowpost_comment c WHERE c.post_id = ? AND "
                + CommentTasks.liveComment("c"), Long.class, postId);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Location locate(long postId, long id, Long viewer) {
        long creatorId = publicPost(postId, false);
        Comment target = visible(postId, id, creatorId, viewer);
        Comment assistantReply = target.assistantReplyId() == null ? null
                : visible(postId, Long.parseLong(target.assistantReplyId()), creatorId, viewer);
        if (target.id().equals(target.rootId())) return new Location(target, null, target, assistantReply, count(postId));
        Comment root = visible(postId, Long.parseLong(target.rootId()), creatorId, viewer);
        Comment parent = target.rootId().equals(target.parentId()) ? null
                : view(postId, Long.parseLong(target.parentId()), creatorId, viewer);
        return new Location(root, parent, target, assistantReply, count(postId));
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Comment create(long postId, long authorId, Write write) {
        long creatorId = publicPost(postId, true);
        Row prior = byRequest(authorId, write.requestId(), false);
        if (prior != null) return replay(postId, creatorId, write, prior);
        Long rootId = null;
        if (write.parentId() != null) {
            Row parent = row(postId, write.parentId());
            if (parent.body() == null || (parent.assistantTaskId() != null &&
                    view(postId, parent.id(), creatorId, authorId).deleted())) {
                throw new Problem(HttpStatus.CONFLICT, "这条评论已删除，请选择其他评论。");
            }
            rootId = parent.rootId() == null ? parent.id() : parent.rootId();
            if (write.askAssistant() && row(postId, rootId).body() == null) {
                throw new Problem(HttpStatus.CONFLICT, "原评论已删除，请在其他讨论中使用 @知光。");
            }
        }

        if (write.askAssistant()) {
            // Acquire before INSERT takes a shared foreign-key lock on this user.
            jdbc.queryForList("SELECT id FROM users WHERE id = ? FOR UPDATE", Long.class, authorId);
        }
        long id;
        try {
            id = insert(postId, authorId, rootId, write);
        } catch (org.springframework.dao.DuplicateKeyException duplicate) {
            // Another transaction on a different article can reserve this account's request ID first.
            Row existing = byRequest(authorId, write.requestId(), true);
            if (existing == null) throw duplicate;
            return replay(postId, creatorId, write, existing);
        }
        if (write.askAssistant()) tasks.enqueue(postId, rootId == null ? id : rootId, id, authorId);
        return view(postId, id, creatorId, authorId);
    }

    @Transactional
    public Comment retry(long postId, long id, long authorId) {
        long creatorId = publicPost(postId, true);
        if (!Objects.equals(row(postId, id).authorId(), authorId)) throw missing();
        tasks.retry(postId, id, authorId);
        return visible(postId, id, creatorId, authorId);
    }

    @Transactional
    public void delete(long postId, long id, long authorId) {
        publicPost(postId, true);
        Row row = row(postId, id);
        if (!Objects.equals(row.authorId(), authorId)) throw missing();
        if (row.body() == null) return;
        jdbc.update("""
                UPDATE knowpost_comment SET body = NULL, deleted_at_ms = ? WHERE post_id = ? AND id = ?
                """, System.currentTimeMillis(), postId, id);
        tasks.cancelAffected(postId, id);
    }

    private long publicPost(long id, boolean lock) {
        return jdbc.query(POST + (lock ? " FOR UPDATE" : ""), (rs, i) -> rs.getLong(1), id)
                .stream().findFirst().orElseThrow(CommentStore::missing);
    }

    private long insert(long postId, long authorId, Long rootId, Write write) {
        KeyHolder key = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            PreparedStatement insert = connection.prepareStatement("""
                    INSERT INTO knowpost_comment (post_id, root_id, parent_id, author_id, request_id, body, created_at_ms)
                    VALUES (?, ?, ?, ?, ?, ?, ?)
                    """, Statement.RETURN_GENERATED_KEYS);
            insert.setLong(1, postId);
            insert.setObject(2, rootId, Types.BIGINT);
            insert.setObject(3, write.parentId(), Types.BIGINT);
            insert.setLong(4, authorId);
            insert.setString(5, write.requestId());
            insert.setString(6, write.body());
            insert.setLong(7, System.currentTimeMillis());
            return insert;
        }, key);
        return Objects.requireNonNull(key.getKey(), "missing comment ID").longValue();
    }

    private Comment replay(long postId, long creatorId, Write write, Row prior) {
        if (prior.postId() != postId || !write.body().equals(prior.body()) ||
                !Objects.equals(write.parentId(), prior.parentId()) || write.askAssistant() != prior.askedAssistant()) {
            throw new Problem(HttpStatus.CONFLICT, "这次请求已使用，请刷新评论后重试。");
        }
        return view(postId, prior.id(), creatorId, prior.authorId());
    }

    private Row byRequest(long authorId, String requestId, boolean lock) {
        return jdbc.query(ROW + " WHERE c.author_id = ? AND c.request_id = ?" + (lock ? " FOR UPDATE" : ""),
                CommentStore::mapRow, authorId, requestId).stream().findFirst().orElse(null);
    }

    private Row row(long postId, long id) {
        return jdbc.query(ROW + " WHERE c.post_id = ? AND c.id = ?", CommentStore::mapRow, postId, id)
                .stream().findFirst().orElseThrow(CommentStore::missing);
    }

    private Comment visible(long postId, long id, long creatorId, Long viewer) {
        Comment item = view(postId, id, creatorId, viewer);
        if (item.deleted() && item.replyCount() == 0) throw missing();
        return item;
    }

    private Comment view(long postId, long id, long creatorId, Long viewer) {
        return jdbc.query(VIEW + " AND c.id = ?", viewMapper(creatorId, viewer), postId, id)
                .stream().findFirst().orElseThrow(CommentStore::missing);
    }

    private static Row mapRow(ResultSet rs, int index) throws SQLException {
        return new Row(rs.getLong("id"), rs.getLong("post_id"), rs.getObject("root_id", Long.class),
                rs.getObject("parent_id", Long.class), rs.getObject("author_id", Long.class), rs.getString("body"),
                rs.getObject("assistant_task_id", Long.class), rs.getObject("queued_task_id") != null);
    }

    private RowMapper<Comment> viewMapper(long creatorId, Long viewer) {
        return (rs, index) -> {
            boolean deleted = rs.getBoolean("hidden");
            Long authorId = rs.getObject("author_id", Long.class);
            boolean assistant = !deleted && rs.getObject("assistant_task_id") != null;
            boolean mine = !deleted && authorId != null && Objects.equals(viewer, authorId);
            String authorName = deleted ? null : assistant ? "知光" : rs.getString("nickname");
            return new Comment(rs.getString("id"), rs.getString("root_id"), rs.getString("parent_id"),
                    deleted || authorId == null ? null : authorId.toString(), authorName,
                    deleted ? null : rs.getString("avatar"), deleted ? null : rs.getString("reply_to_name"),
                    !deleted && Objects.equals(creatorId, authorId), mine, deleted ? null : rs.getString("body"),
                    deleted, Instant.ofEpochMilli(rs.getLong("created_at_ms")).toString(), rs.getLong("reply_count"),
                    assistant, mine ? rs.getString("task_state") : null, rs.getString("result_id"),
                    assistant ? decodeCitations(rs.getString("assistant_citations")) : null);
        };
    }

    private List<Source> decodeCitations(String citations) {
        if (citations == null) return List.of();
        try {
            return json.readValue(citations, new TypeReference<List<Source>>() {});
        } catch (JsonProcessingException invalid) {
            throw new IllegalStateException("Invalid stored discussion citations", invalid);
        }
    }

    private static Problem missing() {
        return new Problem(HttpStatus.NOT_FOUND, "找不到文章或评论。");
    }

    static final class Problem extends RuntimeException {
        final HttpStatus status;

        Problem(HttpStatus status, String message) {
            super(message);
            this.status = status;
        }
    }
}
