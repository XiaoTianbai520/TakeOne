-- 授权只绑定一次任务。步骤在生成任务入队前保留稳定键，提交供应商前才计次。
CREATE TABLE autonomous_task (
    id uuid PRIMARY KEY,
    user_id bigint NOT NULL REFERENCES sys_user(id) ON DELETE CASCADE,
    project_id bigint NOT NULL REFERENCES workspace_project(id) ON DELETE CASCADE,
    request_key uuid NOT NULL,
    canvas_file_id text NOT NULL,
    request jsonb NOT NULL,
    limits jsonb NOT NULL,
    status text NOT NULL DEFAULT 'running',
    summary text NOT NULL DEFAULT '',
    created_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE (user_id, project_id, request_key)
);
CREATE INDEX autonomous_task_history ON autonomous_task(user_id, project_id, created_at DESC);

CREATE TABLE autonomous_step (
    sequence bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    task_id uuid NOT NULL REFERENCES autonomous_task(id) ON DELETE CASCADE,
    request_key text UNIQUE NOT NULL,
    node_id text NOT NULL,
    media_type text NOT NULL CHECK (media_type IN ('image','video','audio')),
    quantity integer NOT NULL CHECK (quantity BETWEEN 1 AND 100),
    model_label text NOT NULL,
    payload jsonb NOT NULL,
    status text NOT NULL DEFAULT 'planned',
    media_task_id text,
    dispatched_at timestamptz,
    reason text NOT NULL DEFAULT '',
    files jsonb NOT NULL DEFAULT '[]'
);
CREATE INDEX autonomous_step_plan ON autonomous_step(task_id, sequence);
