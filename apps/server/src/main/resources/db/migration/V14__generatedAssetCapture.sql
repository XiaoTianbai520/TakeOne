-- #33 生成产物自动收录与精选。
-- 同一生成任务、同一输出序号只允许收录一条产物：重复通知/重试幂等复用同一 asset_item.id。
ALTER TABLE asset_item ADD COLUMN IF NOT EXISTS generation_output_index INT NULL;

CREATE UNIQUE INDEX IF NOT EXISTS uq_asset_item_generation_output
    ON asset_item (generation_task_id, generation_output_index)
    WHERE generation_task_id IS NOT NULL AND generation_output_index IS NOT NULL;
