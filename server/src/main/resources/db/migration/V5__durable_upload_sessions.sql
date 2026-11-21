ALTER TABLE media_files
    ADD COLUMN upload_id CHAR(36) NULL,
    ADD COLUMN upload_total_chunks INT NULL,
    ADD UNIQUE KEY uk_media_upload_id (upload_id);

CREATE TABLE upload_sessions (
    upload_id CHAR(36) NOT NULL PRIMARY KEY,
    user_id BIGINT NOT NULL,
    filename VARCHAR(255) NOT NULL,
    total_chunks INT NOT NULL,
    state VARCHAR(16) NOT NULL,
    expires_at BIGINT NOT NULL,
    next_scan_at BIGINT NULL,
    cleanup_status VARCHAR(16) NOT NULL DEFAULT 'ACTIVE',
    ledger LONGTEXT NOT NULL,
    deleted TINYINT(1) NOT NULL DEFAULT 0,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    version BIGINT NOT NULL DEFAULT 0,
    KEY idx_upload_scan (deleted, next_scan_at, upload_id)
);
