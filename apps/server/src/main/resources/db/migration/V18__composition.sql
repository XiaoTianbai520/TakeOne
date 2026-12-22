-- #38 成片合成：作业状态机与输入引用追踪（独立表，不改动既有 asset_item 列结构）。
-- 成片素材本身在成功提交事务中写入 asset_item（origin='composed'，curated=false，generation_task_id=作业ID），
-- 失败/取消/中断不会留下 asset_item 记录；composition_input 保留输入素材/音频/画布来源供删除引用保护（#39）查询。
CREATE TABLE composition_job (
    id VARCHAR(36) PRIMARY KEY,
    project_id BIGINT NOT NULL,
    created_by BIGINT NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    request_hash CHAR(64) NOT NULL,
    status VARCHAR(16) NOT NULL,
    output_asset_id VARCHAR(36),
    error_code VARCHAR(64),
    error_message VARCHAR(1000),
    request_json JSONB NOT NULL,
    result_json JSONB,
    created_at TIMESTAMPTZ NOT NULL,
    started_at TIMESTAMPTZ,
    finished_at TIMESTAMPTZ,
    updated_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT ck_composition_job_status CHECK (status IN ('queued', 'running', 'succeeded', 'failed', 'cancelled')),
    CONSTRAINT uq_composition_job_user_key UNIQUE (created_by, idempotency_key)
);

CREATE INDEX idx_composition_job_project ON composition_job (project_id, created_at DESC);
CREATE INDEX idx_composition_job_status ON composition_job (status);

CREATE TABLE composition_input (
    id BIGSERIAL PRIMARY KEY,
    job_id VARCHAR(36) NOT NULL REFERENCES composition_job(id) ON DELETE CASCADE,
    role VARCHAR(16) NOT NULL,
    position INT NOT NULL,
    asset_id VARCHAR(36) NOT NULL,
    scope VARCHAR(16) NOT NULL,
    owner_user_id BIGINT,
    project_id BIGINT,
    origin VARCHAR(24) NOT NULL,
    asset_version BIGINT NOT NULL,
    object_key TEXT NOT NULL,
    start_ms BIGINT NOT NULL DEFAULT 0,
    duration_ms BIGINT,
    volume DOUBLE PRECISION,
    source_node_id VARCHAR(128),
    source_canvas_id VARCHAR(128),
    created_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT ck_composition_input_role CHECK (role IN ('video', 'audio')),
    CONSTRAINT uq_composition_input_position UNIQUE (job_id, role, position)
);

CREATE INDEX idx_composition_input_job ON composition_input (job_id);
CREATE INDEX idx_composition_input_asset ON composition_input (asset_id);
