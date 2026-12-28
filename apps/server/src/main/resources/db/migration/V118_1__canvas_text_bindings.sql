-- 删除节点后仍要支持撤销。保留最初正文身份，不能在同路径重建后改指新文件。
CREATE TABLE canvas_text_binding (
    file_id varchar(36) NOT NULL REFERENCES workspace_file(id) ON DELETE CASCADE,
    node_id text NOT NULL,
    role text NOT NULL CHECK (role IN ('textPath', 'originalPath')),
    document_id varchar(36) UNIQUE NOT NULL,
    PRIMARY KEY (file_id, node_id, role)
);

ALTER VIEW live_asset_object RENAME TO before_private_markdown_object;
CREATE VIEW live_asset_object AS
    SELECT object_key FROM before_private_markdown_object
    UNION ALL SELECT object_key FROM private_markdown;
