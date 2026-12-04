ALTER TABLE media_files
    ADD COLUMN deleted TINYINT(1) NOT NULL DEFAULT 0,
    ADD COLUMN deleted_at DATETIME(3) NULL,
    ADD COLUMN cleanup_manifest LONGTEXT NULL,
    ADD COLUMN cleanup_status VARCHAR(16) NOT NULL DEFAULT 'ACTIVE',
    ADD COLUMN cleanup_next_at DATETIME(3) NULL,
    ADD COLUMN lifecycle_version BIGINT NOT NULL DEFAULT 0,
    ADD KEY idx_media_cleanup (deleted, cleanup_status, cleanup_next_at, id);
