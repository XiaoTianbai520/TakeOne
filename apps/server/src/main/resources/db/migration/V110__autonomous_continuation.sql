-- 额度恢复的步骤可能先于原规划或并行分支结束，父任务锁下认领一次后续规划。
ALTER TABLE autonomous_task ADD COLUMN continuation_pending boolean NOT NULL DEFAULT false;
