-- 已确定成功的存量作品保留原时间，不能从供应商请求补造原文。
ALTER TABLE asset_item ADD COLUMN generated_at timestamptz;

UPDATE asset_item a
SET generated_at = COALESCE(t.completed_at, a.created_at)
FROM media_generation_task t
WHERE a.generation_task_id = t.id AND a.project_id = t.project_id
  AND a.scope = 'project' AND a.origin = 'generated' AND a.generation_output_index IS NOT NULL
  AND a.media_type IN ('image', 'video', 'audio') AND t.status = 'completed' AND t.task_source <> 'dry_run';

CREATE INDEX asset_generation_history ON asset_item (project_id, generated_at DESC, id DESC)
WHERE generated_at IS NOT NULL AND deleted_at IS NULL;
