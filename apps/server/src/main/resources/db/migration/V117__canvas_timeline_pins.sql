-- 预览保留生成时的逻辑路径。资产版本来自取用时的授权记录，不能用候选序号代替。
ALTER TABLE canvas_media ADD COLUMN timeline_output_url text;
ALTER TABLE canvas_media ADD COLUMN timeline_asset_version bigint;
CREATE INDEX canvas_timeline_output ON canvas_media(timeline_output_url) WHERE timeline_output_url IS NOT NULL;

-- 同一媒体可以在多个剪辑器中采用，撤销资格只属于原画布、剪辑器、来源节点和连线。
CREATE TABLE canvas_timeline_pin (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    file_id varchar(36) NOT NULL,
    media_id varchar(36) NOT NULL,
    editor_id text NOT NULL,
    source_id text NOT NULL,
    edge_id text NOT NULL,
    adopted_version bigint NOT NULL CHECK (adopted_version > 0),
    undo_until timestamptz,
    FOREIGN KEY (file_id, media_id) REFERENCES canvas_media(file_id, media_id) ON DELETE CASCADE
);
CREATE INDEX canvas_timeline_pin_file ON canvas_timeline_pin(file_id, media_id);
CREATE INDEX canvas_timeline_pin_undo ON canvas_timeline_pin(undo_until) WHERE undo_until IS NOT NULL;
