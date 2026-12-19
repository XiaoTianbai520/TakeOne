-- Issue #8：ComfyUI 实例任务队列、任务来源、定向取消状态、试运行预览与重启恢复索引。

ALTER TABLE media_generation_task
    ALTER COLUMN project_id DROP NOT NULL,
    ALTER COLUMN workspace_dir DROP NOT NULL;

ALTER TABLE media_generation_task
    DROP CONSTRAINT IF EXISTS media_task_status_check;

ALTER TABLE media_generation_task
    ADD CONSTRAINT media_task_status_check
        CHECK (status IN ('pending', 'submitting', 'running', 'completed', 'failed', 'cancelled'));

ALTER TABLE media_generation_task
    ADD COLUMN IF NOT EXISTS task_source VARCHAR(32) NOT NULL DEFAULT 'canvas',
    ADD COLUMN IF NOT EXISTS cancel_state VARCHAR(32),
    ADD COLUMN IF NOT EXISTS cancel_message TEXT,
    ADD COLUMN IF NOT EXISTS preview_result JSONB;

ALTER TABLE media_generation_task
    DROP CONSTRAINT IF EXISTS media_task_source_check;

ALTER TABLE media_generation_task
    ADD CONSTRAINT media_task_source_check
        CHECK (task_source IN ('canvas', 'agent', 'dry_run'));

ALTER TABLE media_generation_task
    DROP CONSTRAINT IF EXISTS media_task_cancel_state_check;

ALTER TABLE media_generation_task
    ADD CONSTRAINT media_task_cancel_state_check
        CHECK (cancel_state IS NULL OR cancel_state IN ('requested', 'confirmed', 'uncertain'));

CREATE INDEX IF NOT EXISTS media_task_user_instance_idx
    ON media_generation_task (user_id, comfyui_instance_id, created_at DESC);

CREATE INDEX IF NOT EXISTS media_task_user_service_key_idx
    ON media_generation_task (user_id, service_key, created_at DESC);

CREATE INDEX IF NOT EXISTS media_task_recovery_idx
    ON media_generation_task (status, created_at ASC)
    WHERE status IN ('pending', 'submitting', 'running');
