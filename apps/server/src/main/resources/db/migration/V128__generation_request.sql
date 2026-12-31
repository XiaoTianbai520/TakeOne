CREATE TABLE generation_request (
    owner_id bigint NOT NULL REFERENCES sys_user(id) ON DELETE CASCADE,
    request_key varchar(128) NOT NULL,
    project_id bigint NOT NULL REFERENCES workspace_project(id) ON DELETE CASCADE,
    file_id varchar(36) NOT NULL REFERENCES workspace_file(id) ON DELETE CASCADE,
    node_id text NOT NULL,
    media_type text NOT NULL CHECK (media_type IN ('image','video','audio')),
    batch_id uuid,
    discarded boolean NOT NULL DEFAULT false,
    marker_id varchar(36) NOT NULL,
    attempt integer NOT NULL DEFAULT 1 CHECK (attempt > 0),
    initial_digest char(64),
    input_digest char(64),
    settings_digest char(64),
    state text NOT NULL DEFAULT 'submitting' CHECK (state IN ('submitting','checking','retryable','accepted','invalidated','expired')),
    protected_until timestamptz NOT NULL DEFAULT clock_timestamp() + interval '60 seconds',
    expires_at timestamptz NOT NULL DEFAULT clock_timestamp() + interval '24 hours',
    inspect_at timestamptz NOT NULL DEFAULT clock_timestamp() + interval '60 seconds',
    task_id varchar(64) UNIQUE,
    PRIMARY KEY (owner_id,request_key),
    CHECK ((state='accepted') = (task_id IS NOT NULL)),
    CHECK (state='accepted' OR (initial_digest IS NOT NULL AND input_digest IS NOT NULL AND settings_digest IS NOT NULL))
);
CREATE INDEX generation_request_due ON generation_request(inspect_at)
    WHERE state IN ('submitting','checking','retryable');
CREATE INDEX generation_request_target ON generation_request(file_id,node_id);
CREATE INDEX generation_request_batch ON generation_request(batch_id) WHERE batch_id IS NOT NULL;
