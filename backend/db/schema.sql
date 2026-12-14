-- MySQL 8.0 schema for ZhiGuang authentication service

CREATE TABLE IF NOT EXISTS users (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    phone VARCHAR(32) NULL,
    email VARCHAR(128) NULL,
    password_hash VARCHAR(128) NULL,
    nickname VARCHAR(64) NOT NULL,
    avatar TEXT NULL,
    bio VARCHAR(512) NULL,
    zg_id VARCHAR(64) NULL,
    gender VARCHAR(16) NULL,
    birthday DATE NULL,
    school VARCHAR(128) NULL,
    tags_json JSON NULL,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    UNIQUE KEY uk_users_phone (phone),
    UNIQUE KEY uk_users_email (email),
    UNIQUE KEY uk_users_zg_id (zg_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS login_logs (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    user_id BIGINT UNSIGNED NULL,
    identifier VARCHAR(128) NOT NULL,
    channel VARCHAR(32) NOT NULL,
    ip VARCHAR(45) NULL,
    user_agent VARCHAR(512) NULL,
    status VARCHAR(16) NOT NULL,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    KEY ix_login_logs_user_created_at (user_id, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 知文（KnowPost）主表
-- 说明：
-- - id 使用雪花算法在业务层生成（非自增）；
-- - tags、img_urls 使用 JSON 存储，兼容多标签/多图片；
-- - content 存储在 OSS，仅记录 URL 与校验信息；
-- - 一期类型仅 image_text，可扩展；
-- - 状态包含草稿/审核中/已发布，预留 rejected/deleted；
CREATE TABLE IF NOT EXISTS know_posts (
    id BIGINT UNSIGNED NOT NULL,
    tag_id BIGINT UNSIGNED NULL COMMENT '主分类/内容分类ID',
    tags JSON NULL COMMENT '标签名数组，例如 ["java","编程"]',
    title VARCHAR(256) NULL,
    description VARCHAR(50) NULL COMMENT '摘要/描述，最多50字',
    content_url TEXT NULL COMMENT '正文存储于OSS的访问URL或签名URL',
    content_object_key VARCHAR(512) NULL COMMENT 'OSS对象Key',
    content_etag VARCHAR(128) NULL COMMENT 'OSS ETag（用于校验）',
    content_size BIGINT UNSIGNED NULL COMMENT '正文字节大小',
    content_sha256 CHAR(64) NULL COMMENT '正文SHA-256哈希（hex）',
    creator_id BIGINT UNSIGNED NOT NULL,
    is_top TINYINT(1) NOT NULL DEFAULT 0,
    type VARCHAR(32) NOT NULL DEFAULT 'image_text',
    visible VARCHAR(32) NOT NULL DEFAULT 'public',
    img_urls JSON NULL COMMENT '图片URL数组或对象数组',
    video_url TEXT NULL COMMENT '视频URL（一期不使用）',
    status VARCHAR(16) NOT NULL DEFAULT 'draft',
    create_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    update_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    publish_time TIMESTAMP NULL DEFAULT NULL,
    PRIMARY KEY (id),
    KEY ix_know_posts_creator_ct (creator_id, create_time),
    KEY ix_know_posts_status_ct (status, create_time),
    KEY ix_know_posts_tag_ct (tag_id, create_time),
    KEY ix_know_posts_top_ct (is_top, create_time),
    KEY ix_know_posts_creator_status_pub (creator_id, status, publish_time),
    CONSTRAINT fk_know_posts_creator FOREIGN KEY (creator_id) REFERENCES users(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS outbox (
    id BIGINT UNSIGNED NOT NULL,
    aggregate_type VARCHAR(64) NOT NULL,
    aggregate_id BIGINT UNSIGNED NULL,
    type VARCHAR(64) NOT NULL,
    payload JSON NOT NULL,
    created_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    KEY ix_outbox_agg (aggregate_type, aggregate_id),
    KEY ix_outbox_ct (created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS following (
    id BIGINT UNSIGNED NOT NULL,
    from_user_id BIGINT UNSIGNED NOT NULL,
    to_user_id BIGINT UNSIGNED NOT NULL,
    rel_status TINYINT NOT NULL DEFAULT 1,
    created_at DATETIME(3) NOT NULL,
    updated_at DATETIME(3) NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_from_to (from_user_id, to_user_id),
    KEY idx_from_created (from_user_id, created_at, to_user_id, rel_status),
    KEY idx_to (to_user_id, from_user_id, rel_status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS follower (
    id BIGINT UNSIGNED NOT NULL,
    to_user_id BIGINT UNSIGNED NOT NULL,
    from_user_id BIGINT UNSIGNED NOT NULL,
    rel_status TINYINT NOT NULL DEFAULT 1,
    created_at DATETIME(3) NOT NULL,
    updated_at DATETIME(3) NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_to_from (to_user_id, from_user_id),
    KEY idx_to_created (to_user_id, created_at, from_user_id, rel_status),
    KEY idx_from (from_user_id, to_user_id, rel_status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS relation_projection_lock (
    user_id BIGINT UNSIGNED NOT NULL PRIMARY KEY
) ENGINE=InnoDB;

-- Transactional cache generations for the public and author feeds.
CREATE TABLE IF NOT EXISTS know_post_feed_versions (
    scope_key VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    revision BIGINT NOT NULL,
    PRIMARY KEY (scope_key)
) ENGINE=InnoDB;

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

-- Published public articles can host a discussion. Replies share a root, even when replying to another reply.
CREATE TABLE IF NOT EXISTS knowpost_comment (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    post_id BIGINT UNSIGNED NOT NULL,
    root_id BIGINT UNSIGNED NULL,
    parent_id BIGINT UNSIGNED NULL,
    author_id BIGINT UNSIGNED NULL,
    request_id CHAR(32) CHARACTER SET ascii COLLATE ascii_bin NULL,
    body VARCHAR(500) NULL,
    assistant_task_id BIGINT UNSIGNED NULL,
    assistant_citations JSON NULL,
    created_at_ms BIGINT UNSIGNED NOT NULL,
    deleted_at_ms BIGINT UNSIGNED NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_comment_author_request (author_id, request_id),
    UNIQUE KEY uk_comment_assistant_task (assistant_task_id),
    KEY ix_comment_post_root_created (post_id, root_id, created_at_ms, id),
    KEY ix_comment_post_live (post_id, deleted_at_ms),
    CONSTRAINT fk_comment_post FOREIGN KEY (post_id) REFERENCES know_posts(id),
    CONSTRAINT fk_comment_author FOREIGN KEY (author_id) REFERENCES users(id),
    CONSTRAINT ck_comment_thread CHECK ((root_id IS NULL) = (parent_id IS NULL)),
    CONSTRAINT ck_comment_identity CHECK (
        (assistant_task_id IS NULL AND author_id IS NOT NULL AND request_id IS NOT NULL)
        OR (assistant_task_id IS NOT NULL AND author_id IS NULL AND request_id IS NULL)
    ),
    CONSTRAINT ck_comment_body CHECK ((body IS NULL) = (deleted_at_ms IS NOT NULL))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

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
