-- #53 合成输入版本与引用保护：
-- 1) composition_input 记录释放时间，作业终态时在同一事务内标记快照释放；
-- 2) 合成活跃期间被替换、暂不能清理的旧版本对象进入持久化延迟清理队列，
--    仅在无 queued/running 合成引用且不再是活动资产当前对象时安全删除。
-- 版本号独占 V26，不占用其它工单预留的 V23/V24/V25/V27+。

ALTER TABLE composition_input ADD COLUMN released_at TIMESTAMPTZ NULL;

CREATE INDEX idx_composition_input_object_key ON composition_input (object_key);
CREATE INDEX idx_composition_input_asset_version ON composition_input (asset_id, asset_version);

CREATE TABLE asset_stale_object (
    object_key TEXT PRIMARY KEY,
    asset_id VARCHAR(36) NOT NULL,
    asset_version BIGINT NOT NULL,
    role VARCHAR(16) NOT NULL,
    reason VARCHAR(16) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT asset_stale_object_role_check CHECK (role IN ('original', 'thumbnail', 'preview')),
    CONSTRAINT asset_stale_object_reason_check CHECK (reason IN ('updated', 'deleted')),
    CONSTRAINT asset_stale_object_version_check CHECK (asset_version >= 1)
);

CREATE INDEX idx_asset_stale_object_asset ON asset_stale_object (asset_id, asset_version);
