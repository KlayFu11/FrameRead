ALTER TABLE media_files
    ADD COLUMN source_type VARCHAR(32) NOT NULL DEFAULT 'LEGACY_UNKNOWN',
    ADD COLUMN source_identity TEXT NULL,
    ADD COLUMN source_sha256 CHAR(64) NULL;

CREATE TABLE url_import_preparations (
    id CHAR(36) NOT NULL PRIMARY KEY,
    user_id BIGINT NOT NULL,
    host_id VARCHAR(128) NOT NULL,
    owner_instance CHAR(36) NOT NULL,
    active_user_id BIGINT NULL,
    active_host_slot INT NULL,
    deadline BIGINT NOT NULL,
    state VARCHAR(16) NOT NULL DEFAULT 'PREPARING',
    media_id BIGINT NULL,
    cleanup_status VARCHAR(16) NOT NULL DEFAULT 'ACTIVE',
    next_scan_at BIGINT NULL,
    ledger TEXT NOT NULL,
    deleted TINYINT(1) NOT NULL DEFAULT 0,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    version BIGINT NOT NULL DEFAULT 0,
    UNIQUE KEY uk_url_import_user (active_user_id),
    UNIQUE KEY uk_url_import_host (host_id, active_host_slot),
    UNIQUE KEY uk_url_import_media (media_id),
    KEY idx_url_import_scan (deleted, next_scan_at, id)
);
