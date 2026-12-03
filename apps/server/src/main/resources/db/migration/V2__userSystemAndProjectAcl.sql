-- v1.1 多用户账号体系与项目三级 RBAC（PRD 7.4 / DEC-11）。
-- 既有配置表以 user_id = 0 作为 v1.0 存量占位，待首个管理员注册时一次性认领。
-- ACT: 占位表不加外键，避免 user_id = 0 违反 sys_user 引用；认领事务负责将其改写为真实用户。

CREATE TABLE sys_user (
    id BIGSERIAL PRIMARY KEY,
    username VARCHAR(32) NOT NULL,
    nickname VARCHAR(32) NOT NULL,
    password_hash VARCHAR(255) NOT NULL,
    role VARCHAR(16) NOT NULL,
    status VARCHAR(16) NOT NULL,
    last_login_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT sys_user_role_check CHECK (role IN ('admin', 'user')),
    CONSTRAINT sys_user_status_check CHECK (status IN ('active', 'disabled')),
    CONSTRAINT sys_user_username_length_check CHECK (char_length(username) BETWEEN 3 AND 32)
);

-- 大小写不敏感唯一：防止 “Alice” 与 “alice” 仿冒同一账号。
CREATE UNIQUE INDEX sys_user_username_lower_key ON sys_user (LOWER(username));

CREATE TABLE sys_user_session (
    id BIGSERIAL PRIMARY KEY,
    user_id BIGINT NOT NULL REFERENCES sys_user (id) ON DELETE CASCADE,
    token_hash VARCHAR(64) NOT NULL,
    remember_me BOOLEAN NOT NULL,
    user_agent TEXT,
    ip_address VARCHAR(64),
    expires_at TIMESTAMPTZ NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT sys_user_session_token_hash_key UNIQUE (token_hash)
);

CREATE INDEX sys_user_session_user_id_idx ON sys_user_session (user_id);

CREATE TABLE sys_system_config (
    config_key VARCHAR(64) PRIMARY KEY,
    config_value JSONB NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL
);

-- 初始只允许公开注册，待管理员修改。
INSERT INTO sys_system_config (config_key, config_value, updated_at)
VALUES ('allowRegistration', 'true'::jsonb, now());

ALTER TABLE sys_setting DROP CONSTRAINT sys_setting_pkey;
ALTER TABLE sys_setting ADD COLUMN user_id BIGINT NOT NULL DEFAULT 0;
ALTER TABLE sys_setting ADD CONSTRAINT sys_setting_pkey PRIMARY KEY (user_id, setting_key);

ALTER TABLE sys_personalization DROP CONSTRAINT sys_personalization_pkey;
ALTER TABLE sys_personalization ADD COLUMN user_id BIGINT NOT NULL DEFAULT 0;
ALTER TABLE sys_personalization ADD CONSTRAINT sys_personalization_pkey PRIMARY KEY (user_id, doc_type);

ALTER TABLE ai_language_provider DROP CONSTRAINT ai_language_provider_pkey;
ALTER TABLE ai_language_provider ADD COLUMN user_id BIGINT NOT NULL DEFAULT 0;
ALTER TABLE ai_language_provider ADD CONSTRAINT ai_language_provider_pkey PRIMARY KEY (user_id, provider_id);

ALTER TABLE ai_media_provider DROP CONSTRAINT ai_media_provider_pkey;
ALTER TABLE ai_media_provider ADD COLUMN user_id BIGINT NOT NULL DEFAULT 0;
ALTER TABLE ai_media_provider ADD CONSTRAINT ai_media_provider_pkey PRIMARY KEY (user_id, provider_id);
CREATE UNIQUE INDEX ai_media_provider_user_file_name_key ON ai_media_provider (user_id, file_name);

ALTER TABLE skill_meta DROP CONSTRAINT skill_meta_pkey;
ALTER TABLE skill_meta ADD COLUMN user_id BIGINT NOT NULL DEFAULT 0;
ALTER TABLE skill_meta ADD CONSTRAINT skill_meta_pkey PRIMARY KEY (user_id, skill_name);

-- 存量项目 owner_user_id 为空，由首个管理员注册时的认领事务绑定。
ALTER TABLE workspace_project ADD COLUMN owner_user_id BIGINT;
ALTER TABLE workspace_project ADD CONSTRAINT workspace_project_owner_user_id_fkey
    FOREIGN KEY (owner_user_id) REFERENCES sys_user (id);

CREATE TABLE workspace_project_member (
    project_id BIGINT NOT NULL REFERENCES workspace_project (id) ON DELETE CASCADE,
    user_id BIGINT NOT NULL REFERENCES sys_user (id) ON DELETE CASCADE,
    role VARCHAR(16) NOT NULL,
    last_opened_at TIMESTAMPTZ,
    joined_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (project_id, user_id),
    CONSTRAINT workspace_project_member_role_check CHECK (role IN ('owner', 'manager', 'editor'))
);

CREATE INDEX workspace_project_member_user_id_idx ON workspace_project_member (user_id);