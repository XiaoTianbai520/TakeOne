-- #15 素材库基础：素材条目、文件夹、上传会话（契约 §3.1–§3.3）。
-- 逻辑对象键不含部署前缀（toonflow.storage.key-prefix），由存储实现统一拼接。
-- 字符集/长度/归属一致性全部由 CHECK 约束兜底；业务层同样校验。

CREATE TABLE asset_folder (
    id VARCHAR(36) PRIMARY KEY,
    scope VARCHAR(16) NOT NULL,
    owner_user_id BIGINT NULL REFERENCES sys_user(id) ON DELETE CASCADE,
    project_id BIGINT NULL REFERENCES workspace_project(id) ON DELETE CASCADE,
    parent_id VARCHAR(36) NULL REFERENCES asset_folder(id),
    name VARCHAR(255) NOT NULL,
    created_by BIGINT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT asset_folder_scope_check CHECK (
        (scope = 'personal' AND owner_user_id IS NOT NULL AND project_id IS NULL)
        OR (scope = 'project' AND project_id IS NOT NULL AND owner_user_id IS NULL)
    ),
    CONSTRAINT asset_folder_name_check CHECK (char_length(btrim(name)) BETWEEN 1 AND 255)
);

-- 同层级（同归属 + 同父 + 忽略大小写）文件夹名唯一；根目录用空串占位。
CREATE UNIQUE INDEX uq_asset_folder_sibling_name ON asset_folder (
    scope,
    COALESCE(owner_user_id, 0),
    COALESCE(project_id, 0),
    COALESCE(parent_id, ''),
    lower(name)
);
CREATE INDEX idx_asset_folder_owner ON asset_folder (owner_user_id) WHERE scope = 'personal';
CREATE INDEX idx_asset_folder_project ON asset_folder (project_id) WHERE scope = 'project';
CREATE INDEX idx_asset_folder_parent ON asset_folder (parent_id);

CREATE TABLE asset_item (
    id VARCHAR(36) PRIMARY KEY,
    scope VARCHAR(16) NOT NULL,
    owner_user_id BIGINT NULL REFERENCES sys_user(id) ON DELETE CASCADE,
    project_id BIGINT NULL REFERENCES workspace_project(id) ON DELETE CASCADE,
    origin VARCHAR(24) NOT NULL,
    media_type VARCHAR(16) NOT NULL,
    display_name VARCHAR(255) NOT NULL,
    mime_type VARCHAR(128) NOT NULL,
    size_bytes BIGINT NOT NULL,
    object_key TEXT NOT NULL UNIQUE,
    thumbnail_key TEXT NULL,
    preview_key TEXT NULL,
    sha256 CHAR(64) NULL,
    width INT NULL,
    height INT NULL,
    duration_ms BIGINT NULL,
    folder_id VARCHAR(36) NULL REFERENCES asset_folder(id) ON DELETE SET NULL,
    tags JSONB NOT NULL DEFAULT '[]'::jsonb,
    favorite BOOLEAN NOT NULL DEFAULT FALSE,
    curated BOOLEAN NOT NULL DEFAULT TRUE,
    status VARCHAR(16) NOT NULL DEFAULT 'uploading',
    version BIGINT NOT NULL DEFAULT 1,
    source_asset_id VARCHAR(36) NULL,
    source_version BIGINT NULL,
    source_project_id BIGINT NULL,
    generation_task_id VARCHAR(64) NULL,
    generation_metadata JSONB NULL,
    workflow_snapshot JSONB NULL,
    created_by BIGINT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    deleted_at TIMESTAMPTZ NULL,
    CONSTRAINT asset_item_scope_check CHECK (
        (scope = 'personal' AND owner_user_id IS NOT NULL AND project_id IS NULL)
        OR (scope = 'project' AND project_id IS NOT NULL AND owner_user_id IS NULL)
    ),
    CONSTRAINT asset_item_origin_check CHECK (origin IN ('upload', 'generated', 'composed', 'copied', 'imported')),
    CONSTRAINT asset_item_media_type_check CHECK (media_type IN ('image', 'video', 'audio', 'text')),
    CONSTRAINT asset_item_status_check CHECK (status IN ('uploading', 'ready', 'failed')),
    CONSTRAINT asset_item_size_check CHECK (size_bytes >= 0),
    CONSTRAINT asset_item_version_check CHECK (version >= 1),
    CONSTRAINT asset_item_tags_check CHECK (jsonb_typeof(tags) = 'array')
);

CREATE INDEX idx_asset_item_personal ON asset_item (scope, owner_user_id, status, deleted_at, updated_at DESC);
CREATE INDEX idx_asset_item_project ON asset_item (project_id, status, deleted_at, updated_at DESC);
CREATE INDEX idx_asset_item_folder ON asset_item (folder_id);
CREATE INDEX idx_asset_item_source_asset ON asset_item (source_asset_id);
CREATE INDEX idx_asset_item_generation_task ON asset_item (generation_task_id);
CREATE INDEX idx_asset_item_sha256 ON asset_item (sha256) WHERE sha256 IS NOT NULL;
CREATE INDEX idx_asset_item_tags ON asset_item USING GIN (tags);

CREATE TABLE asset_upload (
    id VARCHAR(36) PRIMARY KEY,
    asset_id VARCHAR(36) NOT NULL REFERENCES asset_item(id) ON DELETE CASCADE,
    object_key TEXT NOT NULL,
    staging_key TEXT NOT NULL,
    uploader_user_id BIGINT NOT NULL,
    expected_size BIGINT NOT NULL CHECK (expected_size >= 0),
    expected_mime VARCHAR(128) NOT NULL,
    declared_media_type VARCHAR(16) NOT NULL CHECK (declared_media_type IN ('image', 'video', 'audio', 'text')),
    multipart BOOLEAN NOT NULL DEFAULT FALSE,
    s3_upload_id TEXT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'pending' CHECK (status IN ('pending', 'completed', 'aborted', 'expired')),
    expires_at TIMESTAMPTZ NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    completed_at TIMESTAMPTZ NULL,
    idempotency_key VARCHAR(128) NULL,
    -- 实现扩展（契约 §3.3 之外新增，均可空/带默认值）：
    expected_version BIGINT NOT NULL DEFAULT 1,
    part_size BIGINT NULL,
    part_count INT NULL,
    staged_ready BOOLEAN NOT NULL DEFAULT FALSE,
    actual_size BIGINT NULL,
    actual_mime VARCHAR(128) NULL,
    actual_media_type VARCHAR(16) NULL,
    sha256 CHAR(64) NULL
);

CREATE UNIQUE INDEX uq_asset_upload_idempotency ON asset_upload (uploader_user_id, idempotency_key)
    WHERE idempotency_key IS NOT NULL;
CREATE INDEX idx_asset_upload_asset ON asset_upload (asset_id);
CREATE INDEX idx_asset_upload_uploader ON asset_upload (uploader_user_id, status);
