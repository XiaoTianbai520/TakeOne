-- 镜号仅由编排条件写授予。标记失效或节点移除即断开旧任务与新内容的关联。
CREATE TABLE canvas_shot_binding (
    file_id varchar(36) NOT NULL REFERENCES workspace_file(id) ON DELETE CASCADE,
    node_id text NOT NULL,
    shot_number text,
    marker_id varchar(36),
    PRIMARY KEY (file_id, node_id)
);
