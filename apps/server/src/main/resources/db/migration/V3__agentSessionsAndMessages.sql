-- AgentScope Java Phase 1：多用户隔离的 Agent 会话、消息与长期记忆表（PostgreSQL 16）。

CREATE TABLE agent_session (
    id VARCHAR(64) PRIMARY KEY,
    user_id BIGINT NOT NULL REFERENCES sys_user (id) ON DELETE CASCADE,
    project_id BIGINT NOT NULL REFERENCES workspace_project (id) ON DELETE CASCADE,
    workspace_dir TEXT NOT NULL,
    parent_session_id VARCHAR(64) REFERENCES agent_session (id) ON DELETE SET NULL,
    name VARCHAR(128) NOT NULL DEFAULT '新对话',
    provider_id VARCHAR(64),
    model_id VARCHAR(128),
    thinking_level VARCHAR(16),
    status VARCHAR(16) NOT NULL DEFAULT 'idle',
    stats JSONB NOT NULL DEFAULT '{}'::jsonb,
    metadata JSONB NOT NULL DEFAULT '{}'::jsonb,
    message_count INTEGER NOT NULL DEFAULT 0,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT agent_session_status_check CHECK (status IN ('idle', 'running', 'completed', 'error', 'cancelled')),
    CONSTRAINT agent_session_thinking_level_check CHECK (
        thinking_level IS NULL OR thinking_level IN ('off', 'low', 'medium', 'high')
    )
);

CREATE INDEX agent_session_user_project_updated_idx
    ON agent_session (user_id, project_id, updated_at DESC);

CREATE INDEX agent_session_parent_idx
    ON agent_session (parent_session_id)
    WHERE parent_session_id IS NOT NULL;

CREATE TABLE agent_message (
    id VARCHAR(64) PRIMARY KEY,
    session_id VARCHAR(64) NOT NULL REFERENCES agent_session (id) ON DELETE CASCADE,
    user_id BIGINT NOT NULL REFERENCES sys_user (id) ON DELETE CASCADE,
    project_id BIGINT NOT NULL REFERENCES workspace_project (id) ON DELETE CASCADE,
    seq BIGINT NOT NULL,
    role VARCHAR(16) NOT NULL,
    reply_to VARCHAR(64),
    content TEXT NOT NULL DEFAULT '',
    parts JSONB NOT NULL DEFAULT '[]'::jsonb,
    attachments JSONB,
    mentions JSONB,
    report JSONB,
    usage JSONB,
    error_message TEXT,
    deleted BOOLEAN NOT NULL DEFAULT FALSE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT agent_message_role_check CHECK (role IN ('user', 'assistant', 'tool', 'system')),
    CONSTRAINT agent_message_session_seq_key UNIQUE (session_id, seq)
);

CREATE INDEX agent_message_session_seq_idx
    ON agent_message (session_id, seq);

CREATE INDEX agent_message_user_project_idx
    ON agent_message (user_id, project_id);

CREATE INDEX agent_message_reply_to_idx
    ON agent_message (session_id, reply_to)
    WHERE reply_to IS NOT NULL;

CREATE TABLE agent_memory (
    id BIGSERIAL PRIMARY KEY,
    user_id BIGINT NOT NULL REFERENCES sys_user (id) ON DELETE CASCADE,
    project_id BIGINT REFERENCES workspace_project (id) ON DELETE CASCADE,
    memory_key VARCHAR(128) NOT NULL,
    category VARCHAR(32) NOT NULL DEFAULT 'general',
    content TEXT NOT NULL DEFAULT '',
    revision VARCHAR(64) NOT NULL,
    metadata JSONB NOT NULL DEFAULT '{}'::jsonb,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT agent_memory_user_project_key_uniq UNIQUE NULLS NOT DISTINCT (user_id, project_id, memory_key)
);

CREATE INDEX agent_memory_user_project_idx
    ON agent_memory (user_id, project_id);
