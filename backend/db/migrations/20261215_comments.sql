-- Published public articles can host a discussion. Replies share a root, even when replying to another reply.
CREATE TABLE IF NOT EXISTS knowpost_comment (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    post_id BIGINT UNSIGNED NOT NULL,
    root_id BIGINT UNSIGNED NULL,
    parent_id BIGINT UNSIGNED NULL,
    author_id BIGINT UNSIGNED NOT NULL,
    request_id CHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    body VARCHAR(500) NULL,
    created_at_ms BIGINT UNSIGNED NOT NULL,
    deleted_at_ms BIGINT UNSIGNED NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_comment_author_request (author_id, request_id),
    KEY ix_comment_post_root_created (post_id, root_id, created_at_ms, id),
    KEY ix_comment_post_live (post_id, deleted_at_ms),
    CONSTRAINT fk_comment_post FOREIGN KEY (post_id) REFERENCES know_posts(id),
    CONSTRAINT fk_comment_author FOREIGN KEY (author_id) REFERENCES users(id),
    CONSTRAINT ck_comment_thread CHECK ((root_id IS NULL) = (parent_id IS NULL)),
    CONSTRAINT ck_comment_body CHECK ((body IS NULL) = (deleted_at_ms IS NOT NULL))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
