-- Apply after 20261119_feed_versions.sql and 20261215_comments.sql.
CREATE TABLE IF NOT EXISTS knowpost_comment_task (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    trigger_id BIGINT UNSIGNED NOT NULL,
    post_id BIGINT UNSIGNED NOT NULL,
    root_id BIGINT UNSIGNED NOT NULL,
    requester_id BIGINT UNSIGNED NOT NULL,
    state VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    attempts INT NOT NULL DEFAULT 0,
    generation BIGINT NOT NULL DEFAULT 0,
    ready_at_ms BIGINT NOT NULL,
    lease_until_ms BIGINT NULL,
    created_at_ms BIGINT NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_comment_task_trigger (trigger_id),
    KEY ix_comment_task_ready (state, ready_at_ms, id),
    KEY ix_comment_task_lease (state, lease_until_ms, id),
    KEY ix_comment_task_requester_time (requester_id, created_at_ms),
    KEY ix_comment_task_root_time (post_id, root_id, created_at_ms),
    CONSTRAINT fk_comment_task_trigger FOREIGN KEY (trigger_id) REFERENCES knowpost_comment(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS knowpost_comment_task_source (
    task_id BIGINT UNSIGNED NOT NULL,
    post_id BIGINT UNSIGNED NOT NULL,
    source_revision BIGINT NOT NULL,
    creator_id BIGINT UNSIGNED NOT NULL,
    title VARCHAR(256) NULL,
    content_url TEXT NULL,
    content_sha256 CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    content_etag VARCHAR(128) NULL,
    PRIMARY KEY (task_id, post_id),
    KEY ix_comment_task_source_post (post_id),
    CONSTRAINT fk_comment_task_source_task FOREIGN KEY (task_id) REFERENCES knowpost_comment_task(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

ALTER TABLE knowpost_comment
    MODIFY author_id BIGINT UNSIGNED NULL,
    MODIFY request_id CHAR(32) CHARACTER SET ascii COLLATE ascii_bin NULL,
    ADD assistant_task_id BIGINT UNSIGNED NULL,
    ADD assistant_citations JSON NULL,
    ADD UNIQUE KEY uk_comment_assistant_task (assistant_task_id),
    ADD CONSTRAINT ck_comment_identity CHECK (
        (assistant_task_id IS NULL AND author_id IS NOT NULL AND request_id IS NOT NULL)
        OR (assistant_task_id IS NOT NULL AND author_id IS NULL AND request_id IS NULL)
    );
