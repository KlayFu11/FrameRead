ALTER TABLE media_files
    ADD COLUMN fixed_materials_fingerprint CHAR(64) NULL,
    ADD COLUMN fixed_materials_attempt_id VARCHAR(36) NULL,
    ADD COLUMN fixed_materials_adoption TEXT NULL,
    ADD COLUMN fixed_materials_at DATETIME(3) NULL;

CREATE INDEX idx_media_candidate_cleanup ON media_files(cleanup_status, cleanup_next_at, id);
