-- Issue #7：ComfyUI 声明式工作流、不可变发布版本、创作者启用配置与任务版本固定字段。

CREATE TABLE comfyui_workflow (
    id VARCHAR(64) PRIMARY KEY,
    instance_id VARCHAR(64) NOT NULL REFERENCES comfyui_instance (id) ON DELETE CASCADE,
    scope VARCHAR(16) NOT NULL,
    owner_user_id BIGINT REFERENCES sys_user (id) ON DELETE CASCADE,
    model_id VARCHAR(128) NOT NULL,
    name VARCHAR(128) NOT NULL,
    media_type VARCHAR(16) NOT NULL,
    generation_mode VARCHAR(64) NOT NULL DEFAULT 'text2image',
    draft_definition JSONB NOT NULL DEFAULT '{}'::jsonb,
    published_version_id VARCHAR(64),
    published_version_number INTEGER NOT NULL DEFAULT 0,
    status VARCHAR(16) NOT NULL DEFAULT 'draft',
    last_validation JSONB,
    copied_from_workflow_id VARCHAR(64),
    revision VARCHAR(64) NOT NULL,
    created_by BIGINT REFERENCES sys_user (id) ON DELETE SET NULL,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT comfyui_workflow_scope_check CHECK (scope IN ('public', 'personal')),
    CONSTRAINT comfyui_workflow_owner_check CHECK (
        (scope = 'public' AND owner_user_id IS NULL)
        OR (scope = 'personal' AND owner_user_id IS NOT NULL)
    ),
    CONSTRAINT comfyui_workflow_media_type_check CHECK (media_type IN ('image', 'video', 'audio')),
    CONSTRAINT comfyui_workflow_status_check CHECK (status IN ('draft', 'published'))
);

CREATE INDEX comfyui_workflow_instance_idx
    ON comfyui_workflow (instance_id, scope, owner_user_id);

CREATE UNIQUE INDEX comfyui_workflow_public_model_key
    ON comfyui_workflow (instance_id, model_id)
    WHERE scope = 'public';

CREATE UNIQUE INDEX comfyui_workflow_personal_model_key
    ON comfyui_workflow (instance_id, owner_user_id, model_id)
    WHERE scope = 'personal';

CREATE TABLE comfyui_workflow_version (
    id VARCHAR(64) PRIMARY KEY,
    workflow_id VARCHAR(64) NOT NULL REFERENCES comfyui_workflow (id) ON DELETE CASCADE,
    version_number INTEGER NOT NULL,
    model_id VARCHAR(128) NOT NULL,
    media_type VARCHAR(16) NOT NULL,
    generation_mode VARCHAR(64) NOT NULL,
    definition_json JSONB NOT NULL,
    published_by BIGINT REFERENCES sys_user (id) ON DELETE SET NULL,
    created_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT comfyui_workflow_version_media_type_check CHECK (media_type IN ('image', 'video', 'audio')),
    CONSTRAINT comfyui_workflow_version_number_check CHECK (version_number >= 1)
);

CREATE UNIQUE INDEX comfyui_workflow_version_wf_ver_key
    ON comfyui_workflow_version (workflow_id, version_number);

CREATE TABLE comfyui_workflow_user_config (
    user_id BIGINT NOT NULL REFERENCES sys_user (id) ON DELETE CASCADE,
    workflow_id VARCHAR(64) NOT NULL REFERENCES comfyui_workflow (id) ON DELETE CASCADE,
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    updated_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (user_id, workflow_id)
);

CREATE INDEX comfyui_workflow_user_config_wf_idx
    ON comfyui_workflow_user_config (workflow_id);

ALTER TABLE media_generation_task
    ADD COLUMN comfyui_instance_id VARCHAR(64),
    ADD COLUMN service_key VARCHAR(256),
    ADD COLUMN workflow_id VARCHAR(64),
    ADD COLUMN workflow_version_id VARCHAR(64),
    ADD COLUMN workflow_version_number INTEGER,
    ADD COLUMN workflow_definition_snapshot JSONB;

CREATE INDEX media_task_service_key_status_idx
    ON media_generation_task (service_key, status, created_at);
