-- #39 删除确认与引用保护：删除前的影响确认令牌（一次性、短 TTL、绑定用户/素材/版本）。
-- 仅新增表，不改写 V1–V19 既有表结构；既有删除接口语义保持不变（带 confirmationToken 时走新确认流程）。

CREATE TABLE asset_delete_confirmation (
    token VARCHAR(64) PRIMARY KEY,
    asset_id VARCHAR(36) NOT NULL REFERENCES asset_item (id) ON DELETE CASCADE,
    user_id BIGINT NOT NULL,
    expected_version BIGINT NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'pending',
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    expires_at TIMESTAMPTZ NOT NULL,
    cancelled_at TIMESTAMPTZ NULL,
    consumed_at TIMESTAMPTZ NULL,
    CONSTRAINT asset_delete_confirmation_status_check CHECK (status IN ('pending', 'cancelled', 'consumed', 'expired')),
    CONSTRAINT asset_delete_confirmation_version_check CHECK (expected_version >= 1)
);

CREATE INDEX idx_asset_delete_confirmation_asset_user
    ON asset_delete_confirmation (asset_id, user_id, status);

CREATE INDEX idx_asset_delete_confirmation_expiry
    ON asset_delete_confirmation (expires_at)
    WHERE status = 'pending';
