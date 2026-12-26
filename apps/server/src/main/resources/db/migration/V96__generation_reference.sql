-- 一行即一份不可变媒体的独立持有。只有执行期需要来源路径，作品不保存可回到来源的 URL。
CREATE TABLE generation_reference (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    task_id varchar(64) REFERENCES media_generation_task(id) ON DELETE CASCADE,
    asset_id varchar(36) REFERENCES asset_item(id) ON DELETE CASCADE,
    CHECK (num_nonnulls(task_id,asset_id)=1),
    source_path text,
    CHECK ((task_id IS NULL) = (source_path IS NULL)),
    canvas_file_id varchar(36),
    source_id text NOT NULL,
    ordinal int NOT NULL CHECK (ordinal >= 0),
    name text NOT NULL,
    category text,
    description text,
    part_index int NOT NULL CHECK (part_index BETWEEN 0 AND 4),
    kind text NOT NULL CHECK (kind IN ('image','video','audio')),
    role text NOT NULL,
    input_index int CHECK (input_index > 0),
    keyframe boolean NOT NULL,
    object_key text NOT NULL,
    mime_type varchar(128) NOT NULL,
    size_bytes bigint NOT NULL CHECK (size_bytes > 0),
    sha256 varchar(64),
    duration_ms bigint,
    UNIQUE (task_id,ordinal,part_index),
    UNIQUE (asset_id,ordinal,part_index)
);
CREATE INDEX generation_subject ON generation_reference(canvas_file_id,source_id,asset_id)
    WHERE category IS NOT NULL AND asset_id IS NOT NULL;
CREATE INDEX generation_object ON generation_reference(object_key);
ALTER VIEW live_asset_object RENAME TO before_generation_object;
CREATE VIEW live_asset_object AS
    SELECT object_key FROM before_generation_object
    UNION ALL SELECT object_key FROM generation_reference;

CREATE FUNCTION release_generation_reference() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    INSERT INTO asset_stale_object(object_key,asset_id,asset_version,role,reason)
    VALUES (OLD.object_key,OLD.id::text,1,'original','deleted') ON CONFLICT (object_key) DO NOTHING;
    RETURN NULL;
END;
$$;
CREATE TRIGGER release_generation_reference AFTER DELETE ON generation_reference
FOR EACH ROW EXECUTE FUNCTION release_generation_reference();

-- 失败、取消含 CAS 取消及恢复对账。成功时由发布事务负责向整批作品交接。
CREATE FUNCTION discard_task_references() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    DELETE FROM generation_reference WHERE task_id=OLD.id;
    RETURN NULL;
END;
$$;
CREATE TRIGGER discard_task_references AFTER UPDATE OF status ON media_generation_task
FOR EACH ROW WHEN (NEW.status IN ('failed','cancelled')) EXECUTE FUNCTION discard_task_references();

CREATE FUNCTION discard_asset_references() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    DELETE FROM generation_reference WHERE asset_id=OLD.id;
    RETURN NULL;
END;
$$;
CREATE TRIGGER discard_asset_references AFTER UPDATE OF deleted_at,status,object_key ON asset_item
FOR EACH ROW WHEN (NEW.deleted_at IS NOT NULL OR NEW.status <> 'ready' OR NEW.object_key IS DISTINCT FROM OLD.object_key)
EXECUTE FUNCTION discard_asset_references();
