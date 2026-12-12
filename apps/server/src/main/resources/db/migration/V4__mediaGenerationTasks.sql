-- Phase 3：多模态媒体生成异步任务状态机表（支持幂等提交、刷新恢复、取消与进度追踪）。

CREATE TABLE media_generation_task (
    id VARCHAR(64) PRIMARY KEY,
    user_id BIGINT NOT NULL REFERENCES sys_user (id) ON DELETE CASCADE,
    project_id BIGINT NOT NULL REFERENCES workspace_project (id) ON DELETE CASCADE,
    workspace_dir TEXT NOT NULL,
    media_type VARCHAR(16) NOT NULL,
    provider_id VARCHAR(64) NOT NULL,
    model_id VARCHAR(200) NOT NULL,
    idempotency_key VARCHAR(128),
    status VARCHAR(16) NOT NULL DEFAULT 'pending',
    progress INTEGER NOT NULL DEFAULT 0,
    request_payload JSONB NOT NULL DEFAULT '{}'::jsonb,
    result_files JSONB NOT NULL DEFAULT '[]'::jsonb,
    external_task_id VARCHAR(256),
    error_message TEXT,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    completed_at TIMESTAMPTZ,
    CONSTRAINT media_task_type_check CHECK (media_type IN ('image', 'video', 'audio')),
    CONSTRAINT media_task_status_check CHECK (status IN ('pending', 'running', 'completed', 'failed', 'cancelled')),
    CONSTRAINT media_task_progress_check CHECK (progress BETWEEN 0 AND 100)
);

CREATE INDEX media_task_user_project_idx
    ON media_generation_task (user_id, project_id, created_at DESC);

CREATE UNIQUE INDEX media_task_user_idempotency_key
    ON media_generation_task (user_id, idempotency_key)
    WHERE idempotency_key IS NOT NULL;
