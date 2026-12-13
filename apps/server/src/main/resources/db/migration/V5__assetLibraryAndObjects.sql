-- TakeOne 资产库重构核心数据表（Spec v1.0 §2）
-- 包含：storage_object、workspace_canvas、workspace_document、asset_folder、
-- asset_item、asset_tag（含 5 条短剧预设标签）、asset_item_tag、asset_canvas_ref。

CREATE TABLE storage_object (
    id VARCHAR(36) PRIMARY KEY,
    content_sha256 VARCHAR(64) NOT NULL UNIQUE,
    storage_key VARCHAR(128) NOT NULL UNIQUE,
    mime_type VARCHAR(128) NOT NULL,
    extension VARCHAR(16) NOT NULL,
    byte_size BIGINT NOT NULL CHECK (byte_size >= 0),
    width INTEGER,
    height INTEGER,
    duration_ms BIGINT,
    thumbnail_key VARCHAR(128),
    ref_count INTEGER NOT NULL DEFAULT 0 CHECK (ref_count >= 0),
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE TABLE workspace_canvas (
    id VARCHAR(36) PRIMARY KEY,
    project_id BIGINT NOT NULL REFERENCES workspace_project(id) ON DELETE CASCADE,
    name VARCHAR(120) NOT NULL,
    content JSONB NOT NULL DEFAULT '{}'::jsonb,
    revision VARCHAR(64) NOT NULL,
    sort_order INTEGER NOT NULL DEFAULT 0,
    created_by BIGINT REFERENCES sys_user(id) ON DELETE SET NULL,
    updated_by BIGINT REFERENCES sys_user(id) ON DELETE SET NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT workspace_canvas_project_name_key UNIQUE (project_id, name)
);

CREATE INDEX workspace_canvas_project_updated_idx
    ON workspace_canvas (project_id, updated_at DESC);

CREATE TABLE workspace_document (
    id VARCHAR(36) PRIMARY KEY,
    project_id BIGINT NOT NULL REFERENCES workspace_project(id) ON DELETE CASCADE,
    title VARCHAR(160) NOT NULL,
    doc_type VARCHAR(16) NOT NULL DEFAULT 'markdown' CHECK (doc_type IN ('markdown', 'text')),
    content TEXT NOT NULL DEFAULT '',
    revision VARCHAR(64) NOT NULL,
    created_by BIGINT REFERENCES sys_user(id) ON DELETE SET NULL,
    updated_by BIGINT REFERENCES sys_user(id) ON DELETE SET NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT workspace_document_project_title_key UNIQUE (project_id, title)
);

CREATE INDEX workspace_document_project_updated_idx
    ON workspace_document (project_id, updated_at DESC);

CREATE TABLE asset_folder (
    id VARCHAR(36) PRIMARY KEY,
    scope VARCHAR(16) NOT NULL CHECK (scope IN ('project', 'personal')),
    project_id BIGINT REFERENCES workspace_project(id) ON DELETE CASCADE,
    owner_user_id BIGINT REFERENCES sys_user(id) ON DELETE CASCADE,
    parent_id VARCHAR(36) REFERENCES asset_folder(id) ON DELETE CASCADE,
    name VARCHAR(80) NOT NULL,
    depth INTEGER NOT NULL CHECK (depth BETWEEN 1 AND 5),
    created_by BIGINT REFERENCES sys_user(id) ON DELETE SET NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT asset_folder_scope_owner_check CHECK (
        (scope = 'project' AND project_id IS NOT NULL AND owner_user_id IS NULL)
        OR (scope = 'personal' AND owner_user_id IS NOT NULL AND project_id IS NULL)
    )
);

-- 同一作用域、同一 parent_id 下目录名唯一（区分根目录 parent_id IS NULL 与子目录）
CREATE UNIQUE INDEX asset_folder_project_root_name_key
    ON asset_folder (project_id, name)
    WHERE scope = 'project' AND parent_id IS NULL;

CREATE UNIQUE INDEX asset_folder_project_child_name_key
    ON asset_folder (project_id, parent_id, name)
    WHERE scope = 'project' AND parent_id IS NOT NULL;

CREATE UNIQUE INDEX asset_folder_personal_root_name_key
    ON asset_folder (owner_user_id, name)
    WHERE scope = 'personal' AND parent_id IS NULL;

CREATE UNIQUE INDEX asset_folder_personal_child_name_key
    ON asset_folder (owner_user_id, parent_id, name)
    WHERE scope = 'personal' AND parent_id IS NOT NULL;

CREATE INDEX asset_folder_project_idx
    ON asset_folder (project_id)
    WHERE scope = 'project';

CREATE INDEX asset_folder_personal_idx
    ON asset_folder (owner_user_id)
    WHERE scope = 'personal';

CREATE TABLE asset_item (
    id VARCHAR(36) PRIMARY KEY,
    scope VARCHAR(16) NOT NULL CHECK (scope IN ('project', 'personal')),
    project_id BIGINT REFERENCES workspace_project(id) ON DELETE CASCADE,
    owner_user_id BIGINT REFERENCES sys_user(id) ON DELETE CASCADE,
    folder_id VARCHAR(36) REFERENCES asset_folder(id) ON DELETE SET NULL,
    object_id VARCHAR(36) NOT NULL REFERENCES storage_object(id),
    media_type VARCHAR(16) NOT NULL CHECK (media_type IN ('image', 'video', 'audio')),
    name VARCHAR(160) NOT NULL,
    source_type VARCHAR(24) NOT NULL DEFAULT 'upload' CHECK (
        source_type IN ('upload', 'ai_generated', 'video_frame', 'ffmpeg_export', 'copied', 'migrated')
    ),
    generation_meta JSONB NOT NULL DEFAULT '{}'::jsonb,
    source_canvas_id VARCHAR(36),
    source_node_id VARCHAR(128),
    created_by BIGINT REFERENCES sys_user(id) ON DELETE SET NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    deleted_at TIMESTAMPTZ,
    deleted_by BIGINT REFERENCES sys_user(id) ON DELETE SET NULL,
    original_folder_id VARCHAR(36),
    CONSTRAINT asset_item_scope_owner_check CHECK (
        (scope = 'project' AND project_id IS NOT NULL AND owner_user_id IS NULL)
        OR (scope = 'personal' AND owner_user_id IS NOT NULL AND project_id IS NULL)
    )
);

CREATE INDEX asset_item_project_query_idx
    ON asset_item (project_id, deleted_at, media_type, created_at DESC)
    WHERE scope = 'project';

CREATE INDEX asset_item_personal_query_idx
    ON asset_item (owner_user_id, deleted_at, media_type, created_at DESC)
    WHERE scope = 'personal';

CREATE INDEX asset_item_folder_active_idx
    ON asset_item (folder_id)
    WHERE deleted_at IS NULL;

CREATE INDEX asset_item_deleted_at_idx
    ON asset_item (deleted_at)
    WHERE deleted_at IS NOT NULL;

CREATE TABLE asset_tag (
    id VARCHAR(36) PRIMARY KEY,
    scope VARCHAR(16) NOT NULL CHECK (scope IN ('preset', 'project', 'personal')),
    project_id BIGINT REFERENCES workspace_project(id) ON DELETE CASCADE,
    owner_user_id BIGINT REFERENCES sys_user(id) ON DELETE CASCADE,
    name VARCHAR(40) NOT NULL,
    preset_key VARCHAR(32) UNIQUE,
    color VARCHAR(24),
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT asset_tag_scope_owner_check CHECK (
        (scope = 'preset' AND project_id IS NULL AND owner_user_id IS NULL AND preset_key IS NOT NULL)
        OR (scope = 'project' AND project_id IS NOT NULL AND owner_user_id IS NULL AND preset_key IS NULL)
        OR (scope = 'personal' AND owner_user_id IS NOT NULL AND project_id IS NULL AND preset_key IS NULL)
    )
);

CREATE UNIQUE INDEX asset_tag_project_name_key
    ON asset_tag (project_id, name)
    WHERE scope = 'project';

CREATE UNIQUE INDEX asset_tag_personal_name_key
    ON asset_tag (owner_user_id, name)
    WHERE scope = 'personal';

-- 预置 5 个短剧业务标签（固定 UUID，便于幂等引用与前端识别）
INSERT INTO asset_tag (id, scope, project_id, owner_user_id, name, preset_key, color, created_at)
VALUES
    ('00000000-0000-0000-0000-000000000001', 'preset', NULL, NULL, '角色', 'character', '#5B8FF9', NOW()),
    ('00000000-0000-0000-0000-000000000002', 'preset', NULL, NULL, '场景', 'scene', '#5AD8A6', NOW()),
    ('00000000-0000-0000-0000-000000000003', 'preset', NULL, NULL, '道具', 'prop', '#F6BD16', NOW()),
    ('00000000-0000-0000-0000-000000000004', 'preset', NULL, NULL, '分镜', 'storyboard', '#9270CA', NOW()),
    ('00000000-0000-0000-0000-000000000005', 'preset', NULL, NULL, '成片', 'final_cut', '#E8684A', NOW());

CREATE TABLE asset_item_tag (
    asset_id VARCHAR(36) NOT NULL REFERENCES asset_item(id) ON DELETE CASCADE,
    tag_id VARCHAR(36) NOT NULL REFERENCES asset_tag(id) ON DELETE CASCADE,
    PRIMARY KEY (asset_id, tag_id)
);

CREATE INDEX asset_item_tag_tag_id_idx ON asset_item_tag (tag_id);

CREATE TABLE asset_canvas_ref (
    project_id BIGINT NOT NULL REFERENCES workspace_project(id) ON DELETE CASCADE,
    canvas_id VARCHAR(36) NOT NULL REFERENCES workspace_canvas(id) ON DELETE CASCADE,
    node_id VARCHAR(128) NOT NULL,
    asset_id VARCHAR(36) NOT NULL REFERENCES asset_item(id) ON DELETE CASCADE,
    PRIMARY KEY (canvas_id, node_id, asset_id)
);

CREATE INDEX asset_canvas_ref_asset_idx ON asset_canvas_ref (asset_id);
CREATE INDEX asset_canvas_ref_project_asset_idx ON asset_canvas_ref (project_id, asset_id);
