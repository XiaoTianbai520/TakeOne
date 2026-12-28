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

-- 在首次 PUT 前提交登记。项目删除也须保护正在写入的对象，作业行被清除后仍能补偿。
CREATE TABLE composition_output_attempt (
    job_id varchar(36) NOT NULL,
    asset_id varchar(36) NOT NULL,
    role varchar(16) NOT NULL CHECK (role IN ('original','thumbnail','preview')),
    object_key text NOT NULL UNIQUE,
    PRIMARY KEY (job_id, role)
);
ALTER VIEW live_asset_object RENAME TO before_composition_output_object;
CREATE VIEW live_asset_object AS
    SELECT object_key FROM before_composition_output_object
    UNION ALL
    SELECT object_key FROM composition_output_attempt;
