-- 生成历史可以独立移除。只有已经核实的原画布节点可以继续使用这组候选。
CREATE TABLE canvas_candidate_pin (
    file_id varchar(36) NOT NULL,
    node_id text NOT NULL,
    media_id varchar(36) NOT NULL,
    task_id text,
    output_index integer NOT NULL,
    undo_until timestamptz,
    PRIMARY KEY (file_id, node_id, media_id),
    FOREIGN KEY (file_id, media_id) REFERENCES canvas_media(file_id, media_id) ON DELETE CASCADE
);
CREATE INDEX canvas_candidate_expiry ON canvas_candidate_pin(undo_until) WHERE undo_until IS NOT NULL;
