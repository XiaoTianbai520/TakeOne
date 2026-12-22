-- Issue #40：存量本地目录（个人素材 / 技能 / 项目工作区文件 / 助手历史引用）向对象存储+新元数据的可重试迁移、
-- 校验清单与一次性切换。只新增迁移与切换状态表，不改写 V1–V11 已发布的表结构。

CREATE TABLE storage_migration_job (
    id VARCHAR(36) PRIMARY KEY,
    status VARCHAR(16) NOT NULL,
    source_root TEXT NOT NULL,
    target_namespace TEXT NOT NULL,
    summary JSONB NOT NULL DEFAULT '{}'::jsonb,
    report JSONB NOT NULL DEFAULT '{}'::jsonb,
    created_by BIGINT NOT NULL,
    started_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    finished_at TIMESTAMPTZ,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT storage_migration_job_status_check CHECK (
        status IN ('running', 'failed', 'verified', 'cutover', 'rolled_back')
    )
);

-- 同一时刻只允许一条有效迁移链路（失败/已验证/已切换）；只有回滚后才可重新建任务。
CREATE UNIQUE INDEX storage_migration_job_single_active_idx
    ON storage_migration_job (status)
    WHERE status IN ('running', 'failed', 'verified', 'cutover');

CREATE TABLE storage_migration_entry (
    id BIGSERIAL PRIMARY KEY,
    job_id VARCHAR(36) NOT NULL REFERENCES storage_migration_job (id) ON DELETE CASCADE,
    item_kind VARCHAR(32) NOT NULL,
    source_ref TEXT NOT NULL,
    owner_user_id BIGINT,
    project_id BIGINT,
    target_id VARCHAR(64),
    target_object_key TEXT,
    status VARCHAR(16) NOT NULL DEFAULT 'pending',
    size_bytes BIGINT NOT NULL DEFAULT 0,
    sha256 VARCHAR(64),
    detail JSONB NOT NULL DEFAULT '{}'::jsonb,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT storage_migration_entry_status_check CHECK (
        status IN ('pending', 'migrated', 'failed', 'blocked')
    ),
    CONSTRAINT storage_migration_entry_key UNIQUE (job_id, item_kind, source_ref)
);

CREATE INDEX storage_migration_entry_job_idx ON storage_migration_entry (job_id, id);

CREATE TABLE storage_migration_issue (
    id BIGSERIAL PRIMARY KEY,
    job_id VARCHAR(36) NOT NULL REFERENCES storage_migration_job (id) ON DELETE CASCADE,
    entry_id BIGINT REFERENCES storage_migration_entry (id) ON DELETE CASCADE,
    severity VARCHAR(16) NOT NULL,
    code VARCHAR(64) NOT NULL,
    source_ref TEXT NOT NULL,
    message TEXT NOT NULL,
    detail JSONB NOT NULL DEFAULT '{}'::jsonb,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT storage_migration_issue_severity_check CHECK (severity IN ('blocking', 'warning'))
);

CREATE INDEX storage_migration_issue_job_idx ON storage_migration_issue (job_id, id);

-- 一次性切换开关（单例行）：legacy 仍走旧目录；cutover 后旧本地读接口停用；rolled_back 回退到旧目录。
CREATE TABLE storage_migration_state (
    id SMALLINT PRIMARY KEY DEFAULT 1,
    phase VARCHAR(16) NOT NULL DEFAULT 'legacy',
    job_id VARCHAR(36) REFERENCES storage_migration_job (id) ON DELETE SET NULL,
    updated_by BIGINT,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    cutover_at TIMESTAMPTZ,
    rolled_back_at TIMESTAMPTZ,
    CONSTRAINT storage_migration_state_singleton CHECK (id = 1),
    CONSTRAINT storage_migration_state_phase_check CHECK (phase IN ('legacy', 'cutover', 'rolled_back'))
);

INSERT INTO storage_migration_state (id, phase) VALUES (1, 'legacy') ON CONFLICT (id) DO NOTHING;
