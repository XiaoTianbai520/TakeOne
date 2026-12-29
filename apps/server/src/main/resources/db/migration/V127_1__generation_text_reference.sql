-- 原文留在工作区不可变版本与对象存储中。生成任务仅持有已展开的项目正文版本，
-- 成功后交给对应作品。延迟检查允许删除项目时任务、作品和正文版本一起级联移除。
CREATE TABLE generation_text_reference (
    task_id varchar(64) REFERENCES media_generation_task(id) ON DELETE CASCADE,
    asset_id varchar(36) REFERENCES asset_item(id) ON DELETE CASCADE,
    source_id text NOT NULL,
    file_id varchar(36) NOT NULL,
    revision bigint NOT NULL,
    CHECK (num_nonnulls(task_id, asset_id) = 1),
    FOREIGN KEY (file_id, revision) REFERENCES workspace_file_revision(file_id, revision)
        DEFERRABLE INITIALLY DEFERRED,
    UNIQUE (task_id, source_id),
    UNIQUE (asset_id, source_id)
);
CREATE INDEX generation_text_version ON generation_text_reference(file_id, revision);

CREATE FUNCTION discard_generation_text() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_TABLE_NAME = 'media_generation_task' THEN
        DELETE FROM generation_text_reference WHERE task_id=OLD.id;
    ELSE
        DELETE FROM generation_text_reference WHERE asset_id=OLD.id;
    END IF;
    RETURN NULL;
END;
$$;
CREATE TRIGGER discard_task_text AFTER UPDATE OF status ON media_generation_task
FOR EACH ROW WHEN (NEW.status IN ('failed','cancelled')) EXECUTE FUNCTION discard_generation_text();
CREATE TRIGGER discard_asset_text AFTER UPDATE OF deleted_at,status,object_key ON asset_item
FOR EACH ROW WHEN (NEW.deleted_at IS NOT NULL OR NEW.status <> 'ready' OR NEW.object_key IS DISTINCT FROM OLD.object_key)
EXECUTE FUNCTION discard_generation_text();
