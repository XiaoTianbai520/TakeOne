-- 只登记新签发的结果，不从旧 URL、主体或候选猜测归属。老记录待盘点。
ALTER TABLE canvas_media ADD COLUMN result_version bigint CHECK (result_version > 0);
ALTER TABLE canvas_media ADD COLUMN source_asset_id varchar(36);
CREATE INDEX canvas_owned_result_source ON canvas_media(source_asset_id) WHERE source_asset_id IS NOT NULL;
ALTER TABLE canvas_media ADD COLUMN original_file_name text;
ALTER TABLE canvas_media ADD COLUMN width integer;
ALTER TABLE canvas_media ADD COLUMN height integer;
ALTER TABLE canvas_media ADD COLUMN sample_rate_hz integer;
CREATE TABLE canvas_result_binding (
    file_id varchar(36) NOT NULL,
    media_id varchar(36) NOT NULL,
    node_id text NOT NULL,
    export_job_id varchar(36),
    undo_until timestamptz,
    PRIMARY KEY (file_id, node_id, media_id),
    FOREIGN KEY (file_id, media_id) REFERENCES canvas_media(file_id, media_id) ON DELETE CASCADE
);
CREATE INDEX canvas_binding_undo ON canvas_result_binding(undo_until) WHERE undo_until IS NOT NULL;

ALTER TABLE generation_reference ADD COLUMN result_id varchar(64);
ALTER TABLE generation_reference ADD COLUMN result_version bigint CHECK (result_version > 0);
