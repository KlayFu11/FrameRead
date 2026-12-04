ALTER TABLE failed_analysis_tasks
    ADD COLUMN replay_admission_id VARCHAR(36) NULL,
    ADD COLUMN replay_requested_at DATETIME(3) NULL,
    ADD COLUMN broker_message_id VARCHAR(64) NULL,
    ADD COLUMN notify_status VARCHAR(16) NOT NULL DEFAULT 'PENDING',
    ADD COLUMN notify_attempts INT NOT NULL DEFAULT 0,
    ADD COLUMN notify_next_at DATETIME(3) NULL,
    ADD COLUMN notify_last_error VARCHAR(1000) NULL,
    ADD COLUMN notified_at DATETIME(3) NULL,
    ADD KEY idx_failed_analysis_replay (replay_admission_id),
    ADD KEY idx_failed_analysis_notify (notify_status, notify_next_at, id);

-- 存量记录可能对应很久以前的失败，不应在升级后集中补发通知。
UPDATE failed_analysis_tasks SET notify_status = 'SENT', notified_at = updated_at;
