package com.tongji.llm.rag;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

@Repository
@RequiredArgsConstructor
class SavedChatStore {
    private static final int MAX_CHATS = 500;
    private final JdbcTemplate jdbc;

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Entry(String id, long updatedAt, int count, String title, String postId, String articleTitle) {}
    record Stored(long updatedAt, String postId, String json) {}
    record Write(Long postId, String title, String articleTitle, int count, Long expectedUpdatedAt, JsonNode data) {}

    List<Entry> list(long owner) {
        return jdbc.query("""
                SELECT chat_id, updated_at_ms, turn_count, title, post_id, article_title
                FROM assistant_saved_chat WHERE owner_id = ?
                ORDER BY updated_at_ms DESC, chat_id DESC
                """, (rs, index) -> new Entry(rs.getString("chat_id"), rs.getLong("updated_at_ms"),
                rs.getInt("turn_count"), rs.getString("title"), rs.getString("post_id"),
                rs.getString("article_title")), owner);
    }

    Stored find(long owner, String id) {
        return jdbc.query("""
                SELECT updated_at_ms, post_id, snapshot
                FROM assistant_saved_chat WHERE owner_id = ? AND chat_id = ?
                """, (rs, index) -> new Stored(rs.getLong("updated_at_ms"), rs.getString("post_id"),
                rs.getString("snapshot")), owner, id).stream().findFirst().orElseThrow(SavedChatStore::missing);
    }

    @Transactional
    public Entry put(long owner, String id, Write write) {
        long now = System.currentTimeMillis();
        Long previous = write.expectedUpdatedAt();
        if (previous == null) {
            // Serialize only new conversations for the same account to enforce its quota.
            if (jdbc.queryForList("SELECT id FROM users WHERE id = ? FOR UPDATE", Long.class, owner).isEmpty()) {
                throw new Problem(HttpStatus.UNAUTHORIZED, "登录已失效，请重新登录。");
            }
            if (exists(owner, id)) throw conflict();
            int count = jdbc.queryForObject("SELECT COUNT(*) FROM assistant_saved_chat WHERE owner_id = ?",
                    Integer.class, owner);
            if (count >= MAX_CHATS) throw new Problem(HttpStatus.CONFLICT, "已保存 500 条对话，请先删除不需要的记录。");
            try {
                jdbc.update("""
                        INSERT INTO assistant_saved_chat
                            (owner_id, chat_id, post_id, title, article_title, turn_count, updated_at_ms, snapshot)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                        """, owner, id, write.postId(), write.title(), write.articleTitle(), write.count(), now,
                        write.data().toString());
            } catch (DuplicateKeyException duplicate) {
                throw conflict();
            }
        } else {
            now = Math.max(now, previous + 1);
            int changed = jdbc.update("""
                    UPDATE assistant_saved_chat
                    SET title = ?, article_title = ?, turn_count = ?, updated_at_ms = ?, snapshot = ?
                    WHERE owner_id = ? AND chat_id = ? AND updated_at_ms = ? AND post_id <=> ?
                    """, write.title(), write.articleTitle(), write.count(), now, write.data().toString(),
                    owner, id, previous, write.postId());
            if (changed == 0) throw missingOrConflict(owner, id);
        }
        return new Entry(id, now, write.count(), write.title(), write.postId() == null ? null : write.postId().toString(),
                write.articleTitle());
    }

    void delete(long owner, String id, long expectedUpdatedAt) {
        int changed = jdbc.update("""
                DELETE FROM assistant_saved_chat WHERE owner_id = ? AND chat_id = ? AND updated_at_ms = ?
                """, owner, id, expectedUpdatedAt);
        if (changed == 0) throw missingOrConflict(owner, id);
    }

    private Problem missingOrConflict(long owner, String id) {
        return exists(owner, id) ? conflict() : missing();
    }

    private boolean exists(long owner, String id) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM assistant_saved_chat WHERE owner_id = ? AND chat_id = ?)
                """, Boolean.class, owner, id));
    }

    private static Problem conflict() {
        return new Problem(HttpStatus.CONFLICT, "这条对话已更新，请重新打开。");
    }

    private static Problem missing() {
        return new Problem(HttpStatus.NOT_FOUND, "找不到这条对话。");
    }

    static final class Problem extends RuntimeException {
        final HttpStatus status;

        Problem(HttpStatus status, String message) {
            super(message);
            this.status = status;
        }
    }
}
