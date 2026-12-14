-- Private conversations explicitly saved in the user's account.
CREATE TABLE IF NOT EXISTS assistant_saved_chat (
    owner_id BIGINT UNSIGNED NOT NULL,
    chat_id VARCHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    post_id BIGINT UNSIGNED NULL,
    title VARCHAR(400) NOT NULL,
    article_title VARCHAR(256) NULL,
    turn_count SMALLINT UNSIGNED NOT NULL,
    updated_at_ms BIGINT NOT NULL,
    snapshot JSON NOT NULL,
    PRIMARY KEY (owner_id, chat_id),
    KEY ix_assistant_chat_recent (owner_id, updated_at_ms, chat_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
