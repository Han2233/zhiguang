package com.tongji.comment;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Set;

/** Only the selected human comment is material for a private reading question. */
@Service
@RequiredArgsConstructor
public class PrivateCommentSource {
    private static final String VISIBLE = """
             FROM knowpost_comment c
             JOIN know_posts p ON p.id = c.post_id
             WHERE p.id = ? AND p.status = 'published' AND p.visible = 'public'
               AND c.deleted_at_ms IS NULL AND c.assistant_task_id IS NULL AND c.author_id IS NOT NULL
               AND NOT EXISTS (SELECT 1 FROM knowpost_assistant_disabled d WHERE d.post_id = p.id)
            """;
    private final JdbcTemplate jdbc;

    public record Text(String body, boolean isAuthor) {}

    public Text read(long postId, long commentId) {
        return jdbc.query("SELECT c.body, c.author_id = p.creator_id " + VISIBLE + " AND c.id = ?",
                (rs, row) -> new Text(rs.getString(1), rs.getBoolean(2)), postId, commentId)
                .stream().findFirst().orElse(null);
    }

    // A conversation may include several comments. Check the entire set in one read.
    public boolean allVisible(long postId, Set<Long> ids) {
        if (ids.isEmpty()) return true;
        String parameters = String.join(",", Collections.nCopies(ids.size(), "?"));
        var args = new ArrayList<Long>(ids.size() + 1);
        args.add(postId);
        args.addAll(ids);
        return jdbc.queryForObject("SELECT COUNT(*) " + VISIBLE + " AND c.id IN (" + parameters + ")",
                Long.class, args.toArray()) == ids.size();
    }
}
