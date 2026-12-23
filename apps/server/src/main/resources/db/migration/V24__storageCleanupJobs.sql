-- Durable tombstones outlive the deleted owner/project and retain cleanup targets.
CREATE TABLE storage_cleanup_job (
    scope VARCHAR(16) NOT NULL CHECK (scope IN ('project', 'personal')),
    scope_id BIGINT NOT NULL,
    owner_user_id BIGINT NOT NULL,
    confirmation_name TEXT,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (scope, scope_id)
);

CREATE TABLE storage_cleanup_action (
    id BIGSERIAL PRIMARY KEY,
    scope VARCHAR(16) NOT NULL,
    scope_id BIGINT NOT NULL,
    prefix TEXT NOT NULL,
    multipart_key TEXT,
    multipart_id TEXT,
    repeat_until TIMESTAMPTZ,
    retry_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    attempts INT NOT NULL DEFAULT 0,
    last_error VARCHAR(64),
    FOREIGN KEY (scope, scope_id) REFERENCES storage_cleanup_job(scope, scope_id) ON DELETE CASCADE
);

CREATE INDEX idx_storage_cleanup_action_retry ON storage_cleanup_action(retry_at);
CREATE INDEX idx_storage_cleanup_action_scope ON storage_cleanup_action(scope, scope_id, id);
