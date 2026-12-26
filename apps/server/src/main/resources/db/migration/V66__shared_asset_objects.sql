-- 一份不可变对象可以归属多条业务记录。键只用于内部定位，授权仍按 asset_item.id。
ALTER TABLE asset_item DROP CONSTRAINT asset_item_object_key_key;
CREATE INDEX idx_asset_original ON asset_item (object_key) WHERE status = 'ready' AND deleted_at IS NULL;
CREATE INDEX idx_asset_thumbnail ON asset_item (thumbnail_key) WHERE status = 'ready' AND deleted_at IS NULL;
CREATE INDEX idx_asset_preview ON asset_item (preview_key) WHERE status = 'ready' AND deleted_at IS NULL;

-- 逐对象清理和项目/账号前缀清理共用此判定。工作区 revision 使用独立的 projects/.../files 键。
CREATE VIEW live_asset_object AS
    SELECT object_key FROM asset_item WHERE status = 'ready' AND deleted_at IS NULL
    UNION ALL
    SELECT thumbnail_key FROM asset_item WHERE status = 'ready' AND deleted_at IS NULL AND thumbnail_key IS NOT NULL
    UNION ALL
    SELECT preview_key FROM asset_item WHERE status = 'ready' AND deleted_at IS NULL AND preview_key IS NOT NULL
    UNION ALL
    SELECT i.object_key FROM composition_input i JOIN composition_job j ON j.id = i.job_id
    WHERE j.status IN ('queued', 'running')
    UNION ALL
    SELECT s.object_key FROM asset_stale_object s
    JOIN composition_input i ON i.asset_id = s.asset_id AND i.asset_version = s.asset_version
    JOIN composition_job j ON j.id = i.job_id WHERE j.status IN ('queued', 'running');

-- 级联删除也可能释放其他项目或个人前缀中的最后一份引用。在同一事务内持久登记，
-- 由提交后的清理器检查所有引用。重复登记及清理失败都不会丢失待处理对象。
CREATE FUNCTION enqueue_released_asset_objects() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'UPDATE' AND NEW.deleted_at IS NULL AND NEW.status = 'ready'
        AND (NEW.object_key, NEW.thumbnail_key, NEW.preview_key)
            IS NOT DISTINCT FROM (OLD.object_key, OLD.thumbnail_key, OLD.preview_key) THEN
        RETURN NULL;
    END IF;
    INSERT INTO asset_stale_object (object_key, asset_id, asset_version, role, reason)
    SELECT k, OLD.id, OLD.version, kind,
           CASE WHEN TG_OP = 'DELETE' OR NEW.deleted_at IS NOT NULL THEN 'deleted' ELSE 'updated' END
    FROM (VALUES (OLD.object_key, 'original'), (OLD.thumbnail_key, 'thumbnail'), (OLD.preview_key, 'preview')) AS keys(k, kind)
    WHERE k IS NOT NULL
    ORDER BY k
    ON CONFLICT (object_key) DO NOTHING;
    RETURN NULL;
END;
$$;

CREATE TRIGGER release_asset_objects
AFTER DELETE OR UPDATE OF object_key, thumbnail_key, preview_key, deleted_at, status ON asset_item
FOR EACH ROW WHEN (OLD.status = 'ready' AND OLD.deleted_at IS NULL)
EXECUTE FUNCTION enqueue_released_asset_objects();
