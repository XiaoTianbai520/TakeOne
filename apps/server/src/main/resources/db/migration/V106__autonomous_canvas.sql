-- 画布操作不预留生成次数，与仅用于供应商请求的步骤分开。
ALTER TABLE autonomous_task ADD COLUMN actions jsonb NOT NULL DEFAULT '[]';
-- 失败临时节点的内容证明与同一任务内的重试依据。生成的素材或引用不随草稿清理。
ALTER TABLE autonomous_step ADD COLUMN draft_hash bytea, ADD COLUMN retry_of text;
