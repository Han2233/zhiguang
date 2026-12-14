package com.tongji.comment;

import com.tongji.llm.rag.DiscussionWriter.Entry;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

@Repository
@RequiredArgsConstructor
class DiscussionStore {
    private static final int MAX_ENTRIES = 40;
    private static final int MAX_CHARS = 8_000;
    private static final Pattern SPACING = Pattern.compile("[\\s\\p{Z}]+");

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
    // Interleave four time slices, taking first contributions from different threads
    // before deep replies. Give author notes and possible counterexamples their own slots.
    private static final String CANDIDATES = """
            SELECT id, thread_id, parent_id, author_id, body
            FROM (
                SELECT id, COALESCE(root_id, id) AS thread_id, parent_id, author_id, body,
                       NTILE(4) OVER (ORDER BY created_at_ms, id) AS period_no,
                       ROW_NUMBER() OVER (PARTITION BY COALESCE(root_id, id) ORDER BY created_at_ms, id) AS depth_no,
                       CASE WHEN author_id = ? THEN 1
                            WHEN body LIKE '%但是%' OR body LIKE '%不过%' OR body LIKE '%不同意%'
                              OR body LIKE '%不一定%' OR body LIKE '%反例%' OR body LIKE '%相反%'
                            THEN 2 ELSE 3 END AS category
                FROM knowpost_comment
                WHERE post_id = ? AND deleted_at_ms IS NULL AND assistant_task_id IS NULL AND author_id IS NOT NULL
            ) candidates
            ORDER BY ROW_NUMBER() OVER (PARTITION BY period_no, category ORDER BY depth_no, id DESC),
                     category, period_no DESC, id DESC
            LIMIT 160
            """;

    private final JdbcTemplate jdbc;

    record Version(long postId, long creator, long revision, long total, long newest) {}
    record Snapshot(Version version, List<Entry> entries) {}

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Snapshot read(long postId) {
        Version version = jdbc.query(HEADER, (rs, row) -> new Version(postId, rs.getLong(1), rs.getLong(2),
                rs.getLong(3), rs.getLong(4)), postId).stream().findFirst()
                .orElseThrow(() -> new CommentStore.Problem(HttpStatus.NOT_FOUND, "当前讨论无法总结。"));
        if (version.total() == 0) return new Snapshot(version, List.of());
        var candidates = jdbc.query(CANDIDATES, (rs, row) -> new Entry(rs.getString(1), rs.getString(2),
                rs.getString(3), rs.getLong(4) == version.creator(), rs.getString(5)), version.creator(), postId);
        return new Snapshot(version, sample(candidates));
    }

    static List<Entry> sample(List<Entry> rows) {
        boolean limited = rows.size() > MAX_ENTRIES || rows.stream().mapToInt(r -> r.body().length()).sum() > MAX_CHARS;
        var selected = new ArrayList<Entry>();
        var seen = new HashSet<String>();
        int remaining = MAX_CHARS;
        for (Entry entry : rows) {
            if (remaining < entry.body().length()) continue;
            if (limited) {
                String normalized = SPACING.matcher(entry.body().strip()).replaceAll(" ").toLowerCase(Locale.ROOT);
                if (!seen.add(entry.isAuthor() + ":" + normalized)) continue;
            }
            selected.add(entry);
            remaining -= entry.body().length();
            if (selected.size() == MAX_ENTRIES) break;
        }
        // Comments are inserted under the article lock. Restore reply order for the model.
        selected.sort(Comparator.comparingLong(row -> Long.parseLong(row.id())));
        return List.copyOf(selected);
    }
}
