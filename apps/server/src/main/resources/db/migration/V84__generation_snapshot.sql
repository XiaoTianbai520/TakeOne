-- 仅新提交有原文依据。与供应商输入分开，试运行及既有任务保持空值。
ALTER TABLE media_generation_task ADD COLUMN generation_snapshot jsonb;
