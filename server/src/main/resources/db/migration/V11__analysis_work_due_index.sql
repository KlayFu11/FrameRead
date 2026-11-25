ALTER TABLE agent_checkpoints
    ADD COLUMN due_at DATETIME(3) NULL,
    ADD KEY idx_agent_checkpoint_due (due_at, media_id);
