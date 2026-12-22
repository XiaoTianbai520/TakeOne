-- #26 项目副本与主动更新：来源追溯（共享范围、操作者/时间）与复制/更新幂等操作记录。
-- 只在 asset_item 上追加可空列，旧数据与既有接口保持兼容；逻辑对象键仍由服务端生成并按作用域/素材/修订隔离。

ALTER TABLE asset_item ADD COLUMN source_scope VARCHAR(16) NULL;
ALTER TABLE asset_item ADD COLUMN shared_by_user_id BIGINT NULL REFERENCES sys_user(id) ON DELETE SET NULL;
ALTER TABLE asset_item ADD COLUMN shared_at TIMESTAMPTZ NULL;

ALTER TABLE asset_item ADD CONSTRAINT asset_item_source_scope_check
    CHECK (source_scope IS NULL OR source_scope IN ('personal', 'project'));

CREATE INDEX idx_asset_item_shared_by ON asset_item (shared_by_user_id) WHERE shared_by_user_id IS NOT NULL;

-- 复制/主动更新的幂等操作记录：同一用户 + 幂等键全局唯一，重复提交返回同一结果而不生成新副本/新版本。
-- target_asset_id 不设外键：副本被软删除后仍需能识别“操作已成功但目标已不存在”，由业务层返回明确错误。
CREATE TABLE asset_copy_operation (
    id BIGSERIAL PRIMARY KEY,
    user_id BIGINT NOT NULL REFERENCES sys_user(id) ON DELETE CASCADE,
    idempotency_key VARCHAR(128) NOT NULL,
    operation VARCHAR(16) NOT NULL,
    source_asset_id VARCHAR(36) NOT NULL,
    target_project_id BIGINT NOT NULL REFERENCES workspace_project(id) ON DELETE CASCADE,
    target_asset_id VARCHAR(36) NOT NULL,
    target_version BIGINT NOT NULL,
    expected_version BIGINT NOT NULL,
    source_version BIGINT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT asset_copy_operation_operation_check CHECK (operation IN ('copy', 'update')),
    CONSTRAINT asset_copy_operation_target_version_check CHECK (target_version >= 1),
    CONSTRAINT asset_copy_operation_expected_version_check CHECK (expected_version >= 1)
);

CREATE UNIQUE INDEX uq_asset_copy_operation_user_key ON asset_copy_operation (user_id, idempotency_key);
CREATE INDEX idx_asset_copy_operation_target ON asset_copy_operation (target_asset_id);
