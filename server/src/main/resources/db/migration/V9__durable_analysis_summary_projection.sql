ALTER TABLE media_files
    ADD COLUMN analysis_summary_sequence BIGINT NOT NULL DEFAULT 0,
    ADD COLUMN analysis_summary_applied_sequence BIGINT NOT NULL DEFAULT 0,
    ADD COLUMN analysis_summary_pending_sequence BIGINT NULL,
    ADD COLUMN analysis_summary_pending_payload LONGTEXT NULL,
    ADD COLUMN analysis_summary_pending_scope VARCHAR(256) NULL,
    ADD COLUMN analysis_summary_next_attempt_at DATETIME(3) NULL,
    ADD COLUMN analysis_summary_attempts INT NOT NULL DEFAULT 0,
    ADD COLUMN analysis_summary_last_error VARCHAR(1000) NULL,
    ADD KEY idx_media_summary_due (deleted, analysis_summary_next_attempt_at, id);
