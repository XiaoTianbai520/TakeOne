-- 只记断开前已无片段的就绪输入。撤销资格不持有、也不授权访问任何媒体。
CREATE TABLE canvas_timeline_empty_undo (
    file_id varchar(36) NOT NULL REFERENCES workspace_file(id) ON DELETE CASCADE,
    editor_id text NOT NULL,
    edge_id text NOT NULL,
    source_id text NOT NULL,
    undo_until timestamptz NOT NULL
);
CREATE INDEX canvas_timeline_empty_file ON canvas_timeline_empty_undo(file_id);
CREATE INDEX canvas_timeline_empty_expiry ON canvas_timeline_empty_undo(undo_until);

-- 与画布采用记录的 source_id 一致，合法节点标识不在导出时截断。
ALTER TABLE composition_input ALTER COLUMN source_node_id TYPE text;
