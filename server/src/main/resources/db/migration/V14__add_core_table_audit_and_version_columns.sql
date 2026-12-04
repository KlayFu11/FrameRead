-- 为 V1 早期核心表补齐标准逻辑删除、创建时间、更新时间与乐观锁版本字段。
-- media_files 已在 V4 具备 deleted 与乐观锁 lifecycle_version，此处补齐 created_at / updated_at 并回填存量时间。
ALTER TABLE users
    ADD COLUMN deleted TINYINT(1) NOT NULL DEFAULT 0,
    ADD COLUMN created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    ADD COLUMN updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    ADD COLUMN version BIGINT NOT NULL DEFAULT 0;

ALTER TABLE media_files
    ADD COLUMN created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    ADD COLUMN updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3);

UPDATE media_files
SET created_at = upload_time
WHERE created_at <> upload_time;

ALTER TABLE agent_checkpoints
    ADD COLUMN deleted TINYINT(1) NOT NULL DEFAULT 0,
    ADD COLUMN created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    ADD COLUMN version BIGINT NOT NULL DEFAULT 0;

ALTER TABLE failed_analysis_tasks
    ADD COLUMN deleted TINYINT(1) NOT NULL DEFAULT 0,
    ADD COLUMN version BIGINT NOT NULL DEFAULT 0;
