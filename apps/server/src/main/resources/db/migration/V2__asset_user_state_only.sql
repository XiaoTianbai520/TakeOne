-- 收藏和最近使用时间只属于用户，素材原件不保存共享状态。
ALTER TABLE asset_item
    DROP COLUMN favorite,
    DROP COLUMN last_used_at;
