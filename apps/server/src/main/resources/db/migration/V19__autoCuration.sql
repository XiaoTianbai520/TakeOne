-- #36 自动整理、人工纠错与授权后模型分析。
-- 仅新增表，不改写 V1–V18 既有表结构；规则阶段绝不写分析请求/不触发模型调用。

-- 一次“授权后模型分析”的申请、授权记录与任务状态（同一行承载记录 + 状态机）。
-- 授权绑定：发起人 created_by、空间(scope/owner_user_id/project_id)、模型(provider_id/model_id/protocol)、
-- 对象范围 asset_ids + items + scope_hash、费用估算 estimate、过期 expires_at、一次性状态迁移。
CREATE TABLE curation_analysis_request (
    id VARCHAR(36) PRIMARY KEY,
    scope VARCHAR(16) NOT NULL,
    owner_user_id BIGINT NULL,
    project_id BIGINT NULL,
    created_by BIGINT NOT NULL,
    provider_id VARCHAR(128) NOT NULL,
    model_id VARCHAR(160) NOT NULL,
    protocol VARCHAR(48) NOT NULL,
    model_label VARCHAR(200) NOT NULL,
    asset_ids JSONB NOT NULL,
    items JSONB NOT NULL,
    asset_count INT NOT NULL,
    scope_hash VARCHAR(64) NOT NULL,
    status VARCHAR(24) NOT NULL,
    estimate JSONB NOT NULL,
    estimate_total_tokens INT NOT NULL,
    estimate_note TEXT NOT NULL,
    cost_basis VARCHAR(32) NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL,
    authorized_at TIMESTAMPTZ NULL,
    authorization_token_hash VARCHAR(64) NULL,
    idempotency_key VARCHAR(128) NULL,
    provider_call_count INT NOT NULL DEFAULT 0,
    error_code VARCHAR(64) NULL,
    error_message VARCHAR(500) NULL,
    result_summary JSONB NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    completed_at TIMESTAMPTZ NULL,
    CONSTRAINT curation_analysis_scope_check CHECK (
        (scope = 'personal' AND owner_user_id IS NOT NULL AND project_id IS NULL)
        OR (scope = 'project' AND project_id IS NOT NULL AND owner_user_id IS NULL)
    ),
    CONSTRAINT curation_analysis_status_check CHECK (status IN (
        'pending_authorization', 'running', 'completed', 'failed', 'timeout', 'rejected', 'expired'
    )),
    CONSTRAINT curation_analysis_asset_count_check CHECK (asset_count >= 1)
);
CREATE UNIQUE INDEX uq_curation_analysis_idem ON curation_analysis_request (created_by, idempotency_key)
    WHERE idempotency_key IS NOT NULL;
CREATE INDEX idx_curation_analysis_owner ON curation_analysis_request
    (created_by, scope, COALESCE(owner_user_id, 0), COALESCE(project_id, 0), created_at DESC);
-- 早于 expires_at 的待授权记录可被后台/读取惰性标记过期；此索引用于待授权清理与过期判定。
CREATE INDEX idx_curation_analysis_pending ON curation_analysis_request (expires_at)
    WHERE status = 'pending_authorization';

-- 待整理建议（规则候选 / 模型建议）与已自动应用规则关联的追溯记录。
CREATE TABLE curation_suggestion (
    id VARCHAR(36) PRIMARY KEY,
    asset_id VARCHAR(36) NOT NULL REFERENCES asset_item(id) ON DELETE CASCADE,
    scope VARCHAR(16) NOT NULL,
    owner_user_id BIGINT NULL,
    project_id BIGINT NULL,
    kind VARCHAR(16) NOT NULL,
    source VARCHAR(8) NOT NULL,
    status VARCHAR(16) NOT NULL,
    profile_id VARCHAR(36) NULL REFERENCES creative_profile(id) ON DELETE CASCADE,
    field_key VARCHAR(64) NULL,
    proposed_value JSONB NULL,
    confidence NUMERIC(5,4) NOT NULL DEFAULT 0,
    reason TEXT NOT NULL,
    evidence JSONB NOT NULL DEFAULT '{}'::jsonb,
    conflict BOOLEAN NOT NULL DEFAULT FALSE,
    analysis_request_id VARCHAR(36) NULL REFERENCES curation_analysis_request(id) ON DELETE SET NULL,
    dedupe_key VARCHAR(200) NOT NULL,
    resolved_profile_id VARCHAR(36) NULL REFERENCES creative_profile(id) ON DELETE SET NULL,
    resolved_field_key VARCHAR(64) NULL,
    resolved_value JSONB NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    decided_by BIGINT NULL,
    decided_at TIMESTAMPTZ NULL,
    CONSTRAINT curation_suggestion_scope_check CHECK (
        (scope = 'personal' AND owner_user_id IS NOT NULL AND project_id IS NULL)
        OR (scope = 'project' AND project_id IS NOT NULL AND owner_user_id IS NULL)
    ),
    CONSTRAINT curation_suggestion_kind_check CHECK (kind IN ('link', 'field')),
    CONSTRAINT curation_suggestion_source_check CHECK (source IN ('rule', 'model')),
    CONSTRAINT curation_suggestion_status_check CHECK (status IN (
        'pending', 'confirmed', 'corrected', 'skipped', 'dismissed', 'superseded'
    ))
);
-- 同一素材同一确定性建议键只有一行：规则重跑只刷新仍为 pending 的行，绝不复活已有人工决定的建议。
CREATE UNIQUE INDEX uq_curation_suggestion_asset_dedupe ON curation_suggestion (asset_id, dedupe_key);
CREATE INDEX idx_curation_suggestion_pending ON curation_suggestion
    (scope, COALESCE(owner_user_id, 0), COALESCE(project_id, 0), created_at DESC)
    WHERE status = 'pending';
CREATE INDEX idx_curation_suggestion_analysis ON curation_suggestion (analysis_request_id);
CREATE INDEX idx_curation_suggestion_asset ON curation_suggestion (asset_id);

-- 人工决定台账：手动关联/解除、确认/更正、跳过、放弃候选、手动改名等。自动整理重跑必须尊重此表。
CREATE TABLE curation_human_decision (
    id VARCHAR(36) PRIMARY KEY,
    asset_id VARCHAR(36) NOT NULL REFERENCES asset_item(id) ON DELETE CASCADE,
    scope VARCHAR(16) NOT NULL,
    owner_user_id BIGINT NULL,
    project_id BIGINT NULL,
    action VARCHAR(24) NOT NULL,
    profile_id VARCHAR(36) NULL,
    field_key VARCHAR(64) NULL,
    actor_user_id BIGINT NOT NULL,
    suggestion_id VARCHAR(36) NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT curation_decision_scope_check CHECK (
        (scope = 'personal' AND owner_user_id IS NOT NULL AND project_id IS NULL)
        OR (scope = 'project' AND project_id IS NOT NULL AND owner_user_id IS NULL)
    ),
    CONSTRAINT curation_decision_action_check CHECK (action IN (
        'linked', 'unlinked', 'link_confirmed', 'link_corrected', 'link_declined',
        'confirmed', 'corrected', 'field_confirmed', 'field_corrected', 'field_skipped',
        'skipped', 'dismissed', 'asset_skipped', 'manual_edit'
    ))
);
CREATE INDEX idx_curation_decision_asset ON curation_human_decision (asset_id, profile_id);
CREATE INDEX idx_curation_decision_space ON curation_human_decision
    (scope, COALESCE(owner_user_id, 0), COALESCE(project_id, 0));
