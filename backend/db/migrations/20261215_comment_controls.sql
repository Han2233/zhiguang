-- Per-article opt-out and review queue for public assistant replies.
CREATE TABLE IF NOT EXISTS knowpost_assistant_disabled (
    post_id BIGINT UNSIGNED NOT NULL PRIMARY KEY,
    CONSTRAINT fk_disabled_post FOREIGN KEY (post_id) REFERENCES know_posts(id)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS knowpost_assistant_report (
    comment_id BIGINT UNSIGNED NOT NULL,
    reporter_id BIGINT UNSIGNED NOT NULL,
    created_at_ms BIGINT UNSIGNED NOT NULL,
    PRIMARY KEY (comment_id, reporter_id),
    KEY ix_report_time (created_at_ms),
    CONSTRAINT fk_report_comment FOREIGN KEY (comment_id) REFERENCES knowpost_comment(id),
    CONSTRAINT fk_report_user FOREIGN KEY (reporter_id) REFERENCES users(id)
) ENGINE=InnoDB;
