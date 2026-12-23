-- 工单 #20：自定义技能持久化（个人 / 项目）。
-- 技能内容与资源文件全部存放于对象存储，对象键按「作用域 + skill_id + 不可变版本号」生成；
-- 本表仅保存技能元数据、当前版本号与资源清单。每次写入发布新的不可变版本并原子切换当前版本，
-- 失败时旧版本记录与对象保持不变。文件树 / 文档逻辑文件表由 V10（#19）负责，此处不重复创建。

CREATE TABLE IF NOT EXISTS skill_item (
    id VARCHAR(36) PRIMARY KEY,
    scope VARCHAR(16) NOT NULL,
    owner_user_id BIGINT,
    project_id BIGINT REFERENCES workspace_project (id) ON DELETE CASCADE,
    skill_name VARCHAR(512) NOT NULL,
    description TEXT NOT NULL DEFAULT '',
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    revision BIGINT NOT NULL DEFAULT 1,
    file_order JSONB NOT NULL DEFAULT '[]'::jsonb,
    created_by BIGINT NOT NULL,
    updated_by BIGINT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    deleted_at TIMESTAMPTZ,
    CONSTRAINT ck_skill_item_scope CHECK (
        (scope = 'personal' AND owner_user_id IS NOT NULL AND project_id IS NULL)
        OR (scope = 'project' AND project_id IS NOT NULL AND owner_user_id IS NULL)
    ),
    CONSTRAINT ck_skill_item_revision CHECK (revision >= 1)
);

CREATE UNIQUE INDEX IF NOT EXISTS uq_skill_item_personal
    ON skill_item (owner_user_id, skill_name)
    WHERE scope = 'personal' AND deleted_at IS NULL;

CREATE UNIQUE INDEX IF NOT EXISTS uq_skill_item_project
    ON skill_item (project_id, skill_name)
    WHERE scope = 'project' AND deleted_at IS NULL;

CREATE INDEX IF NOT EXISTS idx_skill_item_project
    ON skill_item (project_id)
    WHERE deleted_at IS NULL;

-- 当前版本的文件清单：每行指向一个不可变对象键。
CREATE TABLE IF NOT EXISTS skill_file (
    skill_id VARCHAR(36) NOT NULL REFERENCES skill_item (id) ON DELETE CASCADE,
    path TEXT NOT NULL,
    ordinal INT NOT NULL,
    size_bytes BIGINT NOT NULL,
    sha256 VARCHAR(64) NOT NULL,
    object_key TEXT NOT NULL,
    PRIMARY KEY (skill_id, path),
    CONSTRAINT ck_skill_file_size CHECK (size_bytes >= 0)
);

CREATE INDEX IF NOT EXISTS idx_skill_file_skill ON skill_file (skill_id);
