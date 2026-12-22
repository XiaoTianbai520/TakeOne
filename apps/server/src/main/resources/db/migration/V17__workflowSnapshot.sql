-- #35 可选保存上游工作流。
-- 说明：asset_item.workflow_snapshot JSONB NULL 列已由 V9__assetLibrary.sql 预置；
-- 本迁移仅新增复用链路的幂等记录表与索引。

-- 复用幂等记录：同一用户、同一 Idempotency-Key 只创建一个个人草稿并重放同一结果。
CREATE TABLE IF NOT EXISTS asset_workflow_reuse (
    user_id BIGINT NOT NULL,
    idempotency_key VARCHAR(200) NOT NULL,
    asset_id UUID NOT NULL,
    workflow_id VARCHAR(64) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (user_id, idempotency_key)
);

CREATE INDEX IF NOT EXISTS idx_asset_workflow_reuse_asset ON asset_workflow_reuse (asset_id);
