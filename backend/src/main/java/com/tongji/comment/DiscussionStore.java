package com.tongji.comment;

import com.tongji.llm.rag.DiscussionWriter.Entry;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;

@Repository
@RequiredArgsConstructor
class DiscussionStore {
    private static final int SCAN_LIMIT = 10_000;

    // Visible human rows are append-only apart from soft deletes. Count and newest ID
    // catch changes outside the sample, including a delete and insert with equal counts.
    private static final String HEADER = """
            SELECT p.creator_id, COALESCE(v.revision, 0), COUNT(c.id), COALESCE(MAX(c.id), 0)
            FROM know_posts p
            LEFT JOIN know_post_feed_versions v ON v.scope_key = CONCAT('source:', p.id)
            LEFT JOIN knowpost_comment c ON c.post_id = p.id AND c.deleted_at_ms IS NULL
                AND c.assistant_task_id IS NULL AND c.author_id IS NOT NULL
            WHERE p.id = ? AND p.status = 'published' AND p.visible = 'public'
                AND NOT EXISTS (SELECT 1 FROM knowpost_assistant_disabled d WHERE d.post_id = p.id)
            GROUP BY p.creator_id, v.revision
            """;
    // The application assigns auto-increment IDs under the post lock. Skip the window
    // sort on normal threads. Above the scan limit, interleave chronological bands.
    private static final String VISIBLE = """
            FROM knowpost_comment WHERE post_id = ? AND deleted_at_ms IS NULL
                AND assistant_task_id IS NULL AND author_id IS NOT NULL
            """;
    private static final String ALL = """
            SELECT id, COALESCE(root_id, id), parent_id, author_id, body
            """ + VISIBLE + " ORDER BY id LIMIT " + SCAN_LIMIT;
    private static final String LARGE = """
            SELECT id, COALESCE(root_id, id), parent_id, author_id, body FROM (
                SELECT id, root_id, parent_id, author_id, body,
                       NTILE(64) OVER (ORDER BY id) AS band
            """ + VISIBLE + """
            ) candidates
            ORDER BY ROW_NUMBER() OVER (PARTITION BY band ORDER BY
                CASE WHEN author_id = ? THEN 0 ELSE 1 END, id DESC), band DESC
            """ + " LIMIT " + SCAN_LIMIT;

    private final JdbcTemplate jdbc;

    record Version(long postId, long creator, long revision, long total, long newest) {}
    record Snapshot(Version version, List<Entry> entries) {}

    Version version(long postId) {
        return jdbc.query(HEADER, (rs, row) -> new Version(postId, rs.getLong(1), rs.getLong(2),
                rs.getLong(3), rs.getLong(4)), postId).stream().findFirst()
                .orElseThrow(() -> new CommentStore.Problem(HttpStatus.NOT_FOUND, "当前讨论无法总结。"));
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Snapshot read(long postId) {
        Version version = version(postId);
        if (version.total() == 0) return new Snapshot(version, List.of());
        boolean bounded = version.total() > SCAN_LIMIT;
        var candidates = jdbc.query(bounded ? LARGE : ALL, (rs, row) -> new Entry(rs.getString(1), rs.getString(2),
                rs.getString(3), rs.getLong(4) == version.creator(), rs.getString(5)),
                bounded ? new Object[]{postId, version.creator()} : new Object[]{postId});
        return new Snapshot(version, sample(candidates));
    }

    // A hot read checks at most forty bodies, not the full discussion. Protect against
    // replacement or redaction of a sampled row even if count and latest ID didn't move.
    boolean matches(Snapshot snapshot) {
        if (snapshot.entries().isEmpty()) return true;
        var expected = new HashMap<String, Entry>();
        var args = new ArrayList<Long>();
        args.add(snapshot.version().postId());
        for (Entry e : snapshot.entries()) {
            expected.put(e.id(), e);
            args.add(Long.parseLong(e.id()));
        }
        String marks = String.join(",", Collections.nCopies(expected.size(), "?"));
        var actual = jdbc.query("SELECT id, COALESCE(root_id, id), parent_id, author_id, body " +
                VISIBLE + " AND id IN (" + marks + ")", (rs, row) -> {
            var e = expected.get(rs.getString(1));
            return e != null && e.rootId().equals(rs.getString(2))
                    && java.util.Objects.equals(e.parentId(), rs.getString(3))
                    && e.isAuthor() == (rs.getLong(4) == snapshot.version().creator())
                    && e.body().equals(rs.getString(5));
        }, args.toArray());
        return actual.size() == expected.size() && !actual.contains(false);
    }

    static List<Entry> sample(List<Entry> rows) {
        return DiscussionSelector.select(rows);
    }
}
