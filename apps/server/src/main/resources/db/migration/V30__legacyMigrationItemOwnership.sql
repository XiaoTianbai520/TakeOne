-- Issue #50：迁移条目唯一键纳入归属维度（用户 / 项目）。
-- 旧唯一键 (job_id, item_kind, source_ref) 会让不同用户或不同项目拥有的同名旧路径
-- （例如 users/<id>/assets/assets/hero.png 与项目工作区 assets/hero.png）在同一次迁移任务中
-- 互相覆盖或误合并。改为按归属隔离，并保留 NULL 归属等价匹配，确保重试 upsert 幂等。

ALTER TABLE storage_migration_entry DROP CONSTRAINT storage_migration_entry_key;

ALTER TABLE storage_migration_entry
    ADD CONSTRAINT storage_migration_entry_owner_key
    UNIQUE NULLS NOT DISTINCT (job_id, item_kind, source_ref, owner_user_id, project_id);

CREATE INDEX storage_migration_entry_job_owner_idx
    ON storage_migration_entry (job_id, item_kind, owner_user_id, project_id);
