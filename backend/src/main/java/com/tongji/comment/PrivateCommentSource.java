package com.tongji.comment;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;

/** The selected public human comment and its bounded branch. No private dialogue goes into the thread. */
@Service
@RequiredArgsConstructor
public class PrivateCommentSource {
    // Use the same visibility test on streaming reads and saved-chat reopens. A saved answer
    // can paraphrase an ancestor, so checking only the ID sent by the browser is insufficient.
    private static final String VISIBLE = """
             FROM knowpost_comment q
             JOIN know_posts post ON post.id = q.post_id
             JOIN knowpost_comment original ON original.id = COALESCE(q.root_id, q.id)
               AND original.post_id = q.post_id
             %s
             WHERE post.id = ? AND post.status = 'published' AND post.visible = 'public'
               AND q.deleted_at_ms IS NULL AND q.assistant_task_id IS NULL AND q.author_id IS NOT NULL
               AND original.deleted_at_ms IS NULL AND %s
               AND NOT EXISTS (SELECT 1 FROM knowpost_assistant_disabled d WHERE d.post_id = post.id)
            """.formatted(ReplyTrail.JOINS, ReplyTrail.LIVE);
    private final JdbcTemplate jdbc;

    public record Text(String body, boolean isAuthor, List<ReplyTrail.Turn> ancestors) {
        public Text(String body, boolean isAuthor) {
            this(body, isAuthor, List.of());
        }

        public Text {
            ancestors = List.copyOf(ancestors);
        }
    }

    public Text read(long postId, long commentId) {
        return jdbc.query("SELECT q.id AS trigger_id, q.body, q.author_id = post.creator_id AS by_author, "
                        + ReplyTrail.FIELDS + VISIBLE + " AND q.id = ?",
                (rs, row) -> new Text(rs.getString("body"), rs.getBoolean("by_author"), ReplyTrail.map(rs)),
                postId, commentId).stream().findFirst().orElse(null);
    }

    public boolean allVisible(long postId, Set<Long> ids) {
        if (ids.isEmpty()) return true;
        String parameters = String.join(",", Collections.nCopies(ids.size(), "?"));
        var args = new ArrayList<Long>(ids.size() + 1);
        args.add(postId);
        args.addAll(ids);
        return jdbc.queryForObject("SELECT COUNT(*) " + VISIBLE + " AND q.id IN (" + parameters + ")",
                Long.class, args.toArray()) == ids.size();
    }
}
