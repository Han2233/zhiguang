CREATE TABLE IF NOT EXISTS know_post_feed_versions (
    scope_key VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    revision BIGINT NOT NULL,
    PRIMARY KEY (scope_key)
) ENGINE=InnoDB;
