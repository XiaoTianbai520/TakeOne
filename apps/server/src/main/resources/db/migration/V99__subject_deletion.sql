-- 两类令牌不可互换。主体物理删除后保留令牌的目标 ID，以便相同请求安全重放。
ALTER TABLE asset_delete_confirmation
    ALTER COLUMN asset_id DROP NOT NULL,
    ADD COLUMN subject_id uuid,
    ADD CONSTRAINT confirmation_single_target CHECK (num_nonnulls(asset_id, subject_id) = 1);
