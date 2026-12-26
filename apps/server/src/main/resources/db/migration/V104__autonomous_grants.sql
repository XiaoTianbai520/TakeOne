-- 编排结束时可能仍在等待追加，或已有独立恢复的步骤正在执行。
ALTER TABLE autonomous_task ADD COLUMN planner_result text CHECK (planner_result IN ('completed','failed'));
ALTER TABLE autonomous_step ADD COLUMN awaiting_quota boolean NOT NULL DEFAULT false;

CREATE TABLE autonomous_grant (
    task_id uuid NOT NULL REFERENCES autonomous_task(id) ON DELETE CASCADE,
    request_key uuid NOT NULL,
    media_type text NOT NULL CHECK (media_type IN ('image','video','audio')),
    amount integer NOT NULL CHECK (amount > 0),
    created_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (task_id, request_key)
);
