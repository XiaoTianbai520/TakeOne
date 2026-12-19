-- Issue #6：ComfyUI 服务实例、公共实例访问授权与管理员授权内网地址表。

CREATE TABLE comfyui_instance (
    id VARCHAR(64) PRIMARY KEY,
    name VARCHAR(128) NOT NULL,
    scope VARCHAR(16) NOT NULL,
    owner_user_id BIGINT REFERENCES sys_user (id) ON DELETE CASCADE,
    endpoint_url TEXT NOT NULL,
    endpoint_origin VARCHAR(256) NOT NULL,
    service_key VARCHAR(256) NOT NULL,
    auth_type VARCHAR(16) NOT NULL DEFAULT 'none',
    auth_config JSONB NOT NULL DEFAULT '{}'::jsonb,
    access_policy VARCHAR(32) NOT NULL DEFAULT 'owner_only',
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    last_check_status VARCHAR(32),
    last_check_message TEXT,
    last_checked_at TIMESTAMPTZ,
    revision VARCHAR(64) NOT NULL,
    created_by BIGINT REFERENCES sys_user (id) ON DELETE SET NULL,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT comfyui_instance_scope_check CHECK (scope IN ('public', 'personal')),
    CONSTRAINT comfyui_instance_owner_check CHECK (
        (scope = 'public' AND owner_user_id IS NULL)
        OR (scope = 'personal' AND owner_user_id IS NOT NULL)
    ),
    CONSTRAINT comfyui_instance_auth_type_check CHECK (auth_type IN ('none', 'bearer', 'basic', 'header')),
    CONSTRAINT comfyui_instance_access_policy_check CHECK (
        (scope = 'personal' AND access_policy = 'owner_only')
        OR (scope = 'public' AND access_policy IN ('all_creators', 'selected_creators'))
    )
);

CREATE INDEX comfyui_instance_scope_owner_idx
    ON comfyui_instance (scope, owner_user_id);

CREATE INDEX comfyui_instance_service_key_idx
    ON comfyui_instance (service_key);

CREATE TABLE comfyui_instance_access (
    instance_id VARCHAR(64) NOT NULL REFERENCES comfyui_instance (id) ON DELETE CASCADE,
    user_id BIGINT NOT NULL REFERENCES sys_user (id) ON DELETE CASCADE,
    granted_by BIGINT REFERENCES sys_user (id) ON DELETE SET NULL,
    created_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (instance_id, user_id)
);

CREATE INDEX comfyui_instance_access_user_idx
    ON comfyui_instance_access (user_id);

CREATE TABLE comfyui_authorized_endpoint (
    id VARCHAR(64) PRIMARY KEY,
    endpoint_origin VARCHAR(256) NOT NULL UNIQUE,
    description VARCHAR(256),
    created_by BIGINT REFERENCES sys_user (id) ON DELETE SET NULL,
    created_at TIMESTAMPTZ NOT NULL
);
