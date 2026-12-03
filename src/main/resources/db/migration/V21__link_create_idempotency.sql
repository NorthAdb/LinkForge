CREATE TABLE lf_link_create_idempotency (
    tenant_id           BIGINT        NOT NULL,
    user_id             BIGINT        NOT NULL,
    key_hash            BINARY(32)    NOT NULL,
    request_fingerprint CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    link_id             BIGINT        NULL,
    code                VARCHAR(16)   NULL,
    original_url        VARCHAR(2048) NULL,
    expires_at          DATETIME(6)   NULL,
    PRIMARY KEY (tenant_id, user_id, key_hash),
    KEY idx_link_create_idempotency_expires (expires_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
