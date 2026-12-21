package com.tongji.comment;

import com.tongji.llm.observe.AiTrace;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.knowpost.model.CommunitySource;
import com.tongji.knowpost.model.KnowPostSource;
import com.tongji.llm.rag.PublicCommentAnswer;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Objects;
import java.util.TreeMap;

@Repository
@RequiredArgsConstructor
public class CommentTasks {
    static final int MAX_ATTEMPTS = 3;
    private static final long LEASE_MS = 90_000L;
    private static final long GENERATION_WINDOW_MS = 5 * 60_000L;
    private static final long MIN_REMAINING_MS = 45_000L;
    private static final long HOUR_MS = 3_600_000L;
    private static final long[] RETRY_DELAY_MS = {5_000L, 15_000L};

    // Every reader of a generated row, including lists, counts and anchors, uses these predicates.
    static final String LIVE_INPUT = """
            EXISTS (
                SELECT 1 FROM knowpost_comment q
                JOIN knowpost_comment original ON original.id = t.root_id AND original.post_id = t.post_id
                %s
                WHERE q.id = t.trigger_id AND q.post_id = t.post_id AND q.deleted_at_ms IS NULL
                  AND original.deleted_at_ms IS NULL
                  AND %s
            )
            """.formatted(ReplyTrail.JOINS, ReplyTrail.LIVE);

    private static final String LIVE_SOURCES = """
            EXISTS (SELECT 1 FROM knowpost_comment_task_source d WHERE d.task_id = t.id)
            AND NOT EXISTS (
                SELECT 1 FROM knowpost_comment_task_source d
                LEFT JOIN know_posts source ON source.id = d.post_id
                LEFT JOIN know_post_feed_versions v ON v.scope_key = CONCAT('source:', d.post_id)
                WHERE d.task_id = t.id AND (
                    source.id IS NULL OR source.status <> 'published' OR source.visible <> 'public'
                    OR source.creator_id <> d.creator_id OR COALESCE(v.revision, 0) <> d.source_revision
                    OR COALESCE(source.title, '') <> COALESCE(d.title, '')
                    OR COALESCE(source.content_url, '') <> COALESCE(d.content_url, '')
                    OR COALESCE(source.content_sha256, '') <> COALESCE(d.content_sha256, '')
                    OR COALESCE(source.content_etag, '') <> COALESCE(d.content_etag, '')
                )
            )
            """;

    static String validAssistant(String commentAlias) {
        return """
                EXISTS (SELECT 1 FROM knowpost_comment_task t
                        WHERE t.id = %s.assistant_task_id AND t.trigger_id = %s.parent_id
                          AND t.post_id = %s.post_id AND t.state = 'succeeded'
                          AND %s AND %s)
                """.formatted(commentAlias, commentAlias, commentAlias, LIVE_INPUT, LIVE_SOURCES);
    }

    static String liveComment(String commentAlias) {
        return commentAlias + ".deleted_at_ms IS NULL AND (" + commentAlias +
                ".assistant_task_id IS NULL OR " + validAssistant(commentAlias) + ")";
    }

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final ApplicationEventPublisher events;

    public record Job(long taskId, long generation, int attempt, long postId, long triggerId, long rootId,
                      String question, String parent, String root, List<ReplyTrail.Turn> trail, long readyAt) {
        public Job {
            trail = List.copyOf(trail);
        }

        public Job(long taskId, long generation, int attempt, long postId, long triggerId, long rootId,
                   String question, String parent, String root, List<ReplyTrail.Turn> trail) {
            this(taskId, generation, attempt, postId, triggerId, rootId, question, parent, root, trail, 0);
        }

        public Job(long taskId, long generation, int attempt, long postId, long triggerId, long rootId,
                   String question, String parent, String root) {
            this(taskId, generation, attempt, postId, triggerId, rootId, question, parent, root,
                    java.util.stream.Stream.of(root, parent).filter(Objects::nonNull)
                            .map(body -> new ReplyTrail.Turn("reader", body)).toList());
        }
    }

    boolean enabled(long postId) {
        return jdbc.queryForList("SELECT post_id FROM knowpost_assistant_disabled WHERE post_id = ?", postId).isEmpty();
    }

    void requireEnabled(long postId) {
        if (!enabled(postId)) throw new CommentStore.Problem(HttpStatus.CONFLICT, "这篇文章已关闭 @知光。");
    }

    void enqueue(long postId, long rootId, long triggerId, long authorId) {
        requireEnabled(postId);
        long now = System.currentTimeMillis();
        Long accountCount = jdbc.queryForObject("""
                SELECT COUNT(*) FROM knowpost_comment_task WHERE requester_id = ? AND created_at_ms >= ?
                """, Long.class, authorId, now - HOUR_MS);
        Long threadCount = jdbc.queryForObject("""
                SELECT COUNT(*) FROM knowpost_comment_task WHERE post_id = ? AND root_id = ? AND created_at_ms >= ?
                """, Long.class, postId, rootId, now - HOUR_MS);
        if (accountCount >= 12 || threadCount >= 5) {
            throw new CommentStore.Problem(HttpStatus.TOO_MANY_REQUESTS, "@知光次数较多，请稍后再试。");
        }
        jdbc.update("""
                INSERT INTO knowpost_comment_task (trigger_id, post_id, root_id, requester_id, state, ready_at_ms, created_at_ms)
                VALUES (?, ?, ?, ?, 'pending', ?, ?)
                """, triggerId, postId, rootId, authorId, now, now);
        events.publishEvent(new CommentTaskWorker.Queued());
    }

    void retry(long postId, long triggerId, long authorId) {
        requireEnabled(postId);
        int changed = jdbc.update("""
                UPDATE knowpost_comment_task t
                SET t.state = 'pending', t.attempts = 0, t.ready_at_ms = ?, t.lease_until_ms = NULL
                WHERE t.post_id = ? AND t.trigger_id = ? AND t.requester_id = ? AND t.state = 'failed'
                  AND t.generation = t.attempts AND %s
                """.formatted(LIVE_INPUT), System.currentTimeMillis(), postId, triggerId, authorId);
        if (changed != 1) throw new CommentStore.Problem(HttpStatus.CONFLICT, "这条提问目前无法重试。");
        events.publishEvent(new CommentTaskWorker.Queued());
    }

    void cancelAffected(long postId, long commentId) {
        jdbc.update("""
                UPDATE knowpost_comment_task t
                SET t.state = 'cancelled', t.lease_until_ms = NULL
                WHERE t.post_id = ? AND t.state <> 'cancelled'
                  AND (t.trigger_id = ? OR t.root_id = ? OR EXISTS (
                      SELECT 1 FROM knowpost_comment q
                      %s
                      WHERE q.id = t.trigger_id AND q.post_id = t.post_id
                        AND ? IN (replied.id, older.id, oldest.id)
                  ))
                  AND NOT (%s)
                """.formatted(ReplyTrail.JOINS, LIVE_INPUT), postId, commentId, commentId, commentId);
        jdbc.update("""
                UPDATE knowpost_comment
                SET body = NULL, assistant_citations = NULL, deleted_at_ms = ?
                WHERE post_id = ? AND deleted_at_ms IS NULL AND assistant_task_id IN (
                    SELECT id FROM knowpost_comment_task WHERE post_id = ? AND state = 'cancelled'
                )
                """, System.currentTimeMillis(), postId, postId);
    }

    // A cheap hint for idle sweeps. Only claim() may grant a lease.
    public boolean hasReadyJob() {
        long now = System.currentTimeMillis();
        return !jdbc.queryForList("""
                SELECT id FROM knowpost_comment_task
                WHERE (state = 'pending' AND ready_at_ms <= ?) OR (state = 'running' AND lease_until_ms <= ?)
                LIMIT 1
                """, Long.class, now, now).isEmpty();
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Job claim() {
        long now = System.currentTimeMillis();
        List<Long> eligible = jdbc.queryForList("""
                SELECT id FROM knowpost_comment_task
                WHERE (state = 'pending' AND ready_at_ms <= ?) OR (state = 'running' AND lease_until_ms <= ?)
                ORDER BY id LIMIT 1 FOR UPDATE SKIP LOCKED
                """, Long.class, now, now);
        if (eligible.isEmpty()) return null;
        long id = eligible.getFirst();
        List<Job> inputs = jdbc.query("""
                SELECT t.generation, t.attempts, t.post_id, t.trigger_id, q.body AS question,
                       t.ready_at_ms,
                       CASE WHEN replied.assistant_task_id IS NULL THEN replied.body END AS parent_text,
                       CASE WHEN t.root_id <> t.trigger_id AND t.root_id <> COALESCE(q.parent_id, 0)
                            THEN original.body END AS root_text,
                       %s
                FROM knowpost_comment_task t
                JOIN knowpost_comment q ON q.id = t.trigger_id
                JOIN knowpost_comment original ON original.id = t.root_id AND original.post_id = t.post_id
                JOIN know_posts post ON post.id = t.post_id
                %s
                WHERE t.id = ? AND post.status = 'published' AND post.visible = 'public'
                  AND NOT EXISTS (SELECT 1 FROM knowpost_assistant_disabled d WHERE d.post_id = t.post_id)
                  AND %s
                """.formatted(ReplyTrail.FIELDS, ReplyTrail.JOINS, LIVE_INPUT), (rs, n) -> new Job(id, rs.getLong("generation") + 1,
                rs.getInt("attempts") + 1, rs.getLong("post_id"), rs.getLong("trigger_id"),
                rs.getLong("root_id"), rs.getString("question"), rs.getString("parent_text"),
                rs.getString("root_text"), ReplyTrail.map(rs), rs.getLong("ready_at_ms")), id);
        if (inputs.isEmpty()) {
            terminal(id, "cancelled");
            return null;
        }
        Job job = inputs.getFirst();
        long deadline = job.readyAt() + GENERATION_WINDOW_MS;
        if (job.attempt() > MAX_ATTEMPTS || deadline - now < MIN_REMAINING_MS) {
            terminal(id, "failed");
            return null;
        }
        jdbc.update("""
                UPDATE knowpost_comment_task SET state = 'running', attempts = ?, generation = ?, lease_until_ms = ?
                WHERE id = ?
                """, job.attempt(), job.generation(), Math.min(now + LEASE_MS, deadline), id);
        return job;
    }

    @Transactional
    public void succeed(Job job, PublicCommentAnswer.Result result) {
        var material = new TreeMap<Long, CommunitySource>();
        for (var source : result.articles()) material.put(source.id(), source);
        if (!material.containsKey(job.postId()) || material.size() != result.articles().size() ||
                material.size() > 2 || result.body() == null || result.body().isBlank() ||
                result.body().codePointCount(0, result.body().length()) > 500 ||
                result.citations().size() > 4 ||
                result.citations().stream().anyMatch(citation -> {
                    CommunitySource source = material.get(Long.parseLong(citation.postId()));
                    return source == null || !Objects.equals(source.version(), citation.version());
                })) {
            throw new IllegalArgumentException("Invalid public discussion answer");
        }

        // Acquire article locks in numeric order. Source edits and host withdrawals share those locks.
        boolean current = true;
        for (CommunitySource source : material.values()) {
            if (!sameVersion(source)) current = false;
        }
        var trace = AiTrace.current();
        if (!ownsLease(job)) {
            trace.outcome("cancelled", "lease_lost");
            return;
        }
        if (!current || !enabled(job.postId()) || !liveInput(job.taskId())) {
            trace.outcome("cancelled", "source_changed");
            terminal(job.taskId(), "cancelled");
            return;
        }
        for (CommunitySource source : material.values()) {
            jdbc.update("""
                    INSERT INTO knowpost_comment_task_source
                      (task_id, post_id, source_revision, creator_id, title, content_url, content_sha256, content_etag)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                    """, job.taskId(), source.id(), source.revision(), source.creatorId(), source.title(),
                    source.contentUrl(), source.contentSha256(), source.contentEtag());
        }
        jdbc.update("""
                INSERT INTO knowpost_comment
                    (post_id, root_id, parent_id, body, created_at_ms, assistant_task_id, assistant_citations)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """, job.postId(), job.rootId(), job.triggerId(), result.body(), System.currentTimeMillis(),
                job.taskId(), citations(result));
        terminal(job.taskId(), "succeeded");
    }

    @Transactional
    public void fail(Job job) {
        if (!ownsLease(job)) return;
        if (job.attempt() >= MAX_ATTEMPTS) {
            terminal(job.taskId(), "failed");
            return;
        }
        jdbc.update("""
                UPDATE knowpost_comment_task SET state = 'pending', lease_until_ms = NULL, ready_at_ms = ? WHERE id = ?
                """, System.currentTimeMillis() + RETRY_DELAY_MS[job.attempt() - 1], job.taskId());
    }

    // Handled failures never trigger another background generation. An abandoned lease
    // is still recoverable after a worker exits, within the durable attempt and time limits.
    @Transactional
    public void failPermanently(Job job) {
        if (ownsLease(job)) terminal(job.taskId(), "failed");
    }

    private boolean sameVersion(CommunitySource source) {
        List<KnowPostSource> rows = jdbc.query("""
                SELECT p.creator_id, p.status, p.visible, p.title, p.content_url, p.content_sha256, p.content_etag,
                       COALESCE(v.revision, 0) AS revision
                FROM know_posts p LEFT JOIN know_post_feed_versions v ON v.scope_key = CONCAT('source:', p.id)
                WHERE p.id = ? FOR UPDATE
                """, (rs, n) -> new KnowPostSource(source.id(), rs.getLong("creator_id"), rs.getString("status"),
                rs.getString("visible"), rs.getString("title"), rs.getString("content_url"),
                rs.getString("content_sha256"), rs.getString("content_etag"), rs.getLong("revision")), source.id());
        return rows.size() == 1 && rows.getFirst().isPublic() && rows.getFirst().version().equals(source.version());
    }

    private boolean ownsLease(Job job) {
        List<Long> leases = jdbc.queryForList("""
                SELECT lease_until_ms FROM knowpost_comment_task
                WHERE id = ? AND state = 'running' AND generation = ? FOR UPDATE
                """, Long.class, job.taskId(), job.generation());
        return !leases.isEmpty() && leases.getFirst() > System.currentTimeMillis();
    }

    private boolean liveInput(long taskId) {
        return !jdbc.queryForList("""
                SELECT t.id FROM knowpost_comment_task t WHERE t.id = ? AND %s
                """.formatted(LIVE_INPUT), taskId).isEmpty();
    }

    private void terminal(long taskId, String state) {
        jdbc.update("UPDATE knowpost_comment_task SET state = ?, lease_until_ms = NULL WHERE id = ?", state, taskId);
    }

    private String citations(PublicCommentAnswer.Result result) {
        try {
            return json.writeValueAsString(result.citations());
        } catch (JsonProcessingException invalidAnswer) {
            throw new IllegalArgumentException("Could not serialize public citations", invalidAnswer);
        }
    }
}
