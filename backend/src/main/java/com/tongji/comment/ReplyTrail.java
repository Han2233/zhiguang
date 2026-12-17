package com.tongji.comment;

import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

/** The visible human messages along a bounded parent chain on a single article. */
public final class ReplyTrail {
    private ReplyTrail() {}

    public record Turn(String role, String body) {}

    // If the immediate parent is an AI reply, its parent is the human question.
    // Walk through the AI row for linkage only. FIELDS excludes all generated bodies.
    static final String JOINS = """
            LEFT JOIN knowpost_comment replied ON replied.id = q.parent_id AND replied.post_id = q.post_id
              AND COALESCE(replied.root_id, replied.id) = COALESCE(q.root_id, q.id)
            LEFT JOIN knowpost_comment older ON older.id = replied.parent_id AND older.post_id = q.post_id
              AND COALESCE(older.root_id, older.id) = COALESCE(q.root_id, q.id)
            LEFT JOIN knowpost_comment oldest ON oldest.id = older.parent_id AND oldest.post_id = q.post_id
              AND COALESCE(oldest.root_id, oldest.id) = COALESCE(q.root_id, q.id)
              AND older.assistant_task_id IS NULL AND older.deleted_at_ms IS NULL
            """;

    // A gap that already existed when the user replied truncates the trail. Any
    // subsequent deletion invalidates answers that might have used that message.
    static final String LIVE = """
            (q.parent_id IS NULL OR (replied.id IS NOT NULL AND replied.deleted_at_ms IS NULL))
            AND (replied.parent_id IS NULL
                 OR (older.id IS NOT NULL AND (older.deleted_at_ms IS NULL OR older.deleted_at_ms < q.created_at_ms)))
            AND (older.parent_id IS NULL OR older.assistant_task_id IS NOT NULL OR older.deleted_at_ms IS NOT NULL
                 OR (oldest.id IS NOT NULL AND (oldest.deleted_at_ms IS NULL OR oldest.deleted_at_ms < q.created_at_ms)))
            """;

    static final String FIELDS = """
            original.id AS root_id, CASE WHEN original.assistant_task_id IS NULL THEN original.body END AS root_body,
            original.author_id AS root_author,
            replied.id AS parent_id, CASE WHEN replied.assistant_task_id IS NULL THEN replied.body END AS parent_body,
            replied.author_id AS parent_author,
            older.id AS older_id, CASE WHEN older.deleted_at_ms IS NULL AND older.assistant_task_id IS NULL THEN older.body END AS older_body,
            older.author_id AS older_author,
            oldest.id AS oldest_id, CASE WHEN oldest.deleted_at_ms IS NULL AND oldest.assistant_task_id IS NULL THEN oldest.body END AS oldest_body,
            oldest.author_id AS oldest_author,
            post.creator_id AS post_author
            """;

    public static List<Turn> read(JdbcTemplate jdbc, long postId, long triggerId) {
        return jdbc.query("""
                SELECT q.id AS trigger_id, %s
                FROM knowpost_comment q
                JOIN knowpost_comment original ON original.id = COALESCE(q.root_id, q.id)
                  AND original.post_id = q.post_id
                JOIN know_posts post ON post.id = q.post_id
                %s
                WHERE q.post_id = ? AND q.id = ? AND q.deleted_at_ms IS NULL
                  AND original.deleted_at_ms IS NULL AND post.status = 'published' AND post.visible = 'public'
                  AND NOT EXISTS (SELECT 1 FROM knowpost_assistant_disabled d WHERE d.post_id = q.post_id)
                  AND %s
                """.formatted(FIELDS, JOINS, LIVE), (rs, row) -> map(rs), postId, triggerId)
                .stream().findFirst().orElseGet(List::of);
    }

    static List<Turn> map(ResultSet rs) throws SQLException {
        var turns = new ArrayList<Turn>(4);
        var seen = new ArrayList<Long>(5);
        seen.add(rs.getLong("trigger_id"));
        // Build nearest first so duplicate ancestors cannot displace the direct parent.
        for (String prefix : List.of("parent", "older", "oldest", "root")) {
            Long id = rs.getObject(prefix + "_id", Long.class);
            Long author = rs.getObject(prefix + "_author", Long.class);
            String body = rs.getString(prefix + "_body");
            if (id == null || author == null || body == null || body.isBlank() || seen.contains(id)) continue;
            seen.add(id);
            turns.add(new Turn(author == rs.getLong("post_author") ? "author" : "reader", body));
        }
        return List.copyOf(turns.reversed());
    }
}
