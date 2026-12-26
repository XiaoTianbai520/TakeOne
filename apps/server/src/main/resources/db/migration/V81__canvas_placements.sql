-- 前置计划只保留业务标识。提交时重新授权并按有序来源创建独立副本。
CREATE TABLE canvas_placement (
    token uuid PRIMARY KEY,
    user_id bigint NOT NULL REFERENCES sys_user(id) ON DELETE CASCADE,
    project_id bigint NOT NULL REFERENCES workspace_project(id) ON DELETE CASCADE,
    operation_key varchar(128) NOT NULL,
    request_json text NOT NULL,
    target_id varchar(36),
    project_name text NOT NULL,
    audience text NOT NULL,
    expires_at timestamptz NOT NULL DEFAULT now() + interval '10 minutes',
    result_json text,
    UNIQUE (user_id, operation_key)
);
CREATE INDEX canvas_pending ON canvas_placement(expires_at) WHERE result_json IS NULL;

-- 副本身份为 (画布文件, 节点)。不可变的媒体只有文件内受权的业务路径，复制整份画布时独立持有。
CREATE TABLE canvas_media (
    file_id varchar(36) NOT NULL REFERENCES workspace_file(id) ON DELETE CASCADE,
    media_id varchar(36) NOT NULL,
    object_key text NOT NULL,
    mime_type varchar(128) NOT NULL,
    size_bytes bigint NOT NULL,
    sha256 varchar(64),
    undo_until timestamptz,
    PRIMARY KEY(file_id, media_id)
);
CREATE INDEX canvas_media_path ON canvas_media(media_id);
CREATE INDEX canvas_media_object ON canvas_media(object_key);
CREATE INDEX canvas_media_undo ON canvas_media(undo_until) WHERE undo_until IS NOT NULL;
ALTER VIEW live_asset_object RENAME TO library_asset_object;
CREATE VIEW live_asset_object AS
    SELECT object_key FROM library_asset_object
    UNION ALL SELECT object_key FROM canvas_media;

CREATE FUNCTION release_canvas_media() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    INSERT INTO asset_stale_object (object_key, asset_id, asset_version, role, reason)
    VALUES (OLD.object_key, OLD.media_id, 1, 'original', 'deleted')
    ON CONFLICT (object_key) DO NOTHING;
    RETURN NULL;
END;
$$;
CREATE TRIGGER release_canvas_media AFTER DELETE ON canvas_media
FOR EACH ROW EXECUTE FUNCTION release_canvas_media();

CREATE FUNCTION remove_canvas_media() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    DELETE FROM canvas_media WHERE file_id = OLD.id;
    RETURN NULL;
END;
$$;
CREATE TRIGGER remove_canvas_media AFTER UPDATE OF deleted_at, kind ON workspace_file
FOR EACH ROW WHEN (OLD.kind = 'canvas' AND (NEW.deleted_at IS NOT NULL OR NEW.kind <> 'canvas'))
EXECUTE FUNCTION remove_canvas_media();
