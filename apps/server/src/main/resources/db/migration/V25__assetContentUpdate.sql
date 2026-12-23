-- #54 稳定素材原件身份的内容更新：独立更新会话表。
-- 与首次上传会话隔离（幂等键空间独立），完成后在同一事务内切换 asset_item 当前对象指针并递增 version；
-- 既有项目副本仍持有各自独立对象，不自动同步。

CREATE TABLE asset_content_update (
    id VARCHAR(36) PRIMARY KEY,
    asset_id VARCHAR(36) NOT NULL REFERENCES asset_item(id) ON DELETE CASCADE,
    uploader_user_id BIGINT NOT NULL REFERENCES sys_user(id) ON DELETE CASCADE,
    expected_version BIGINT NOT NULL CHECK (expected_version >= 1),
    expected_size BIGINT NOT NULL CHECK (expected_size >= 0),
    expected_mime VARCHAR(128) NOT NULL,
    declared_media_type VARCHAR(16) NOT NULL
        CHECK (declared_media_type IN ('image', 'video', 'audio', 'text')),
    declared_file_name VARCHAR(255) NOT NULL,
    staging_key TEXT NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'pending'
        CHECK (status IN ('pending', 'completed', 'aborted', 'expired')),
    expires_at TIMESTAMPTZ NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    completed_at TIMESTAMPTZ NULL,
    idempotency_key VARCHAR(128) NULL,
    actual_size BIGINT NULL,
    actual_mime VARCHAR(128) NULL,
    actual_media_type VARCHAR(16) NULL,
    sha256 CHAR(64) NULL
);

CREATE UNIQUE INDEX uq_asset_content_update_idempotency
    ON asset_content_update (uploader_user_id, idempotency_key)
    WHERE idempotency_key IS NOT NULL;
CREATE INDEX idx_asset_content_update_asset ON asset_content_update (asset_id, status);
