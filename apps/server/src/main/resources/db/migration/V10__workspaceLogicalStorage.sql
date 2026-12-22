-- #19 逻辑工作区文件存储：元数据在 PostgreSQL，内容全部在 RustFS（对象键不含部署前缀，由存储实现统一拼接）。
-- 逻辑路径以 `/` 分隔且不含首尾斜杠；目录由 logical_path 层级派生，workspace_directory 记录显式创建的空目录，
-- 以保留 mkdir / 目录重命名 / 目录复制 / 空目录列举的既有语义。
-- 每次写入都分配全新且不可变的对象键并单调递增 revision；旧 revision 行保留用于历史与恢复。
-- 完整路径规则由业务层 WorkspacePaths 校验，下列 CHECK 仅作数据库兜底。

CREATE TABLE workspace_file (
    id VARCHAR(36) PRIMARY KEY,
    project_id BIGINT NOT NULL REFERENCES workspace_project(id) ON DELETE CASCADE,
    logical_path TEXT NOT NULL,
    kind VARCHAR(24) NOT NULL,
    name VARCHAR(255) NOT NULL,
    mime_type VARCHAR(128) NOT NULL,
    object_key TEXT NOT NULL,
    size_bytes BIGINT NOT NULL DEFAULT 0,
    revision BIGINT NOT NULL DEFAULT 1,
    sha256 VARCHAR(64) NOT NULL,
    encoding VARCHAR(16) NULL,
    created_by BIGINT NOT NULL,
    updated_by BIGINT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    deleted_at TIMESTAMPTZ NULL,
    CONSTRAINT workspace_file_path_check CHECK (
        char_length(logical_path) BETWEEN 1 AND 4096
        AND left(logical_path, 1) <> '/'
        AND right(logical_path, 1) <> '/'
        AND strpos(logical_path, chr(92)) = 0
        AND logical_path !~ '(^|/)\.\.?(/|$)'
        AND logical_path !~ '[[:cntrl:]]'
    ),
    CONSTRAINT workspace_file_kind_check CHECK (kind IN ('canvas', 'document', 'image', 'video', 'audio', 'text', 'binary')),
    CONSTRAINT workspace_file_revision_check CHECK (revision >= 1),
    CONSTRAINT workspace_file_size_check CHECK (size_bytes >= 0),
    CONSTRAINT workspace_file_sha256_check CHECK (sha256 ~ '^[a-f0-9]{64}$'),
    CONSTRAINT workspace_file_encoding_check CHECK (
        encoding IS NULL OR encoding IN ('utf-8', 'utf-8-bom', 'utf-16le', 'utf-16be')
    ),
    CONSTRAINT workspace_file_name_check CHECK (char_length(btrim(name)) BETWEEN 1 AND 255),
    CONSTRAINT workspace_file_mime_check CHECK (char_length(btrim(mime_type)) BETWEEN 1 AND 128)
);

-- 未删除的 (project_id, logical_path) 唯一；软删除后可用同路径重新创建（新 id、新 revision 从 1 开始）。
CREATE UNIQUE INDEX uq_workspace_file_active_path ON workspace_file (project_id, logical_path)
    WHERE deleted_at IS NULL;
CREATE INDEX idx_workspace_file_project ON workspace_file (project_id) WHERE deleted_at IS NULL;
CREATE INDEX idx_workspace_file_path_pattern ON workspace_file (project_id, logical_path text_pattern_ops)
    WHERE deleted_at IS NULL;

CREATE TABLE workspace_file_revision (
    id BIGSERIAL PRIMARY KEY,
    file_id VARCHAR(36) NOT NULL REFERENCES workspace_file(id) ON DELETE CASCADE,
    project_id BIGINT NOT NULL REFERENCES workspace_project(id) ON DELETE CASCADE,
    revision BIGINT NOT NULL,
    object_key TEXT NOT NULL,
    size_bytes BIGINT NOT NULL,
    sha256 VARCHAR(64) NOT NULL,
    mime_type VARCHAR(128) NOT NULL,
    encoding VARCHAR(16) NULL,
    created_by BIGINT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT workspace_file_revision_uk UNIQUE (file_id, revision),
    CONSTRAINT workspace_file_revision_check CHECK (revision >= 1),
    CONSTRAINT workspace_file_revision_size_check CHECK (size_bytes >= 0)
);
CREATE INDEX idx_workspace_file_revision_object ON workspace_file_revision (object_key);

CREATE TABLE workspace_directory (
    id VARCHAR(36) PRIMARY KEY,
    project_id BIGINT NOT NULL REFERENCES workspace_project(id) ON DELETE CASCADE,
    logical_path TEXT NOT NULL,
    name VARCHAR(255) NOT NULL,
    created_by BIGINT NOT NULL,
    updated_by BIGINT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    deleted_at TIMESTAMPTZ NULL,
    CONSTRAINT workspace_directory_path_check CHECK (
        char_length(logical_path) BETWEEN 1 AND 4096
        AND left(logical_path, 1) <> '/'
        AND right(logical_path, 1) <> '/'
        AND strpos(logical_path, chr(92)) = 0
        AND logical_path !~ '(^|/)\.\.?(/|$)'
        AND logical_path !~ '[[:cntrl:]]'
    ),
    CONSTRAINT workspace_directory_name_check CHECK (char_length(btrim(name)) BETWEEN 1 AND 255)
);
CREATE UNIQUE INDEX uq_workspace_directory_active_path ON workspace_directory (project_id, logical_path)
    WHERE deleted_at IS NULL;
CREATE INDEX idx_workspace_directory_path_pattern ON workspace_directory (project_id, logical_path text_pattern_ops)
    WHERE deleted_at IS NULL;
