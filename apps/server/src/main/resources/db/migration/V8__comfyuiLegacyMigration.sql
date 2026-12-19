-- Issue #10：旧版媒体供应商迁移状态记录与旧画布模型引用别名映射表。

CREATE TABLE comfyui_legacy_provider_migration (
    user_id BIGINT NOT NULL REFERENCES sys_user (id) ON DELETE CASCADE,
    legacy_provider_id VARCHAR(64) NOT NULL,
    legacy_file_name VARCHAR(128),
    legacy_label VARCHAR(128),
    provider_kind VARCHAR(32) NOT NULL,
    status VARCHAR(32) NOT NULL,
    target_instance_id VARCHAR(64) REFERENCES comfyui_instance (id) ON DELETE SET NULL,
    target_service_key VARCHAR(256),
    target_mode VARCHAR(32),
    error_message TEXT,
    details JSONB NOT NULL DEFAULT '{}'::jsonb,
    original_config_snapshot JSONB NOT NULL DEFAULT '{}'::jsonb,
    migrated_at TIMESTAMPTZ,
    updated_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (user_id, legacy_provider_id),
    CONSTRAINT comfyui_legacy_migration_kind_check
        CHECK (provider_kind IN ('known_comfyui', 'custom_script', 'cloud', 'http_declarative')),
    CONSTRAINT comfyui_legacy_migration_status_check
        CHECK (status IN ('migrated', 'failed', 'manual_required', 'unadapted', 'preserved'))
);

CREATE INDEX comfyui_legacy_migration_user_status_idx
    ON comfyui_legacy_provider_migration (user_id, status);

CREATE TABLE comfyui_legacy_model_alias (
    user_id BIGINT NOT NULL REFERENCES sys_user (id) ON DELETE CASCADE,
    legacy_provider_id VARCHAR(64) NOT NULL,
    legacy_model_id VARCHAR(200) NOT NULL,
    target_instance_id VARCHAR(64) NOT NULL REFERENCES comfyui_instance (id) ON DELETE CASCADE,
    target_workflow_id VARCHAR(64) NOT NULL REFERENCES comfyui_workflow (id) ON DELETE CASCADE,
    target_model_id VARCHAR(128) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (user_id, legacy_provider_id, legacy_model_id)
);

CREATE INDEX comfyui_legacy_alias_workflow_idx
    ON comfyui_legacy_model_alias (user_id, target_workflow_id);
