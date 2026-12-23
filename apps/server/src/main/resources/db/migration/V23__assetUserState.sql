-- #59: 收藏和最近使用属于创作者，不属于项目共享元数据。
CREATE TABLE asset_user_state (
    asset_id VARCHAR(36) NOT NULL REFERENCES asset_item(id) ON DELETE CASCADE,
    user_id BIGINT NOT NULL REFERENCES sys_user(id) ON DELETE CASCADE,
    favorite BOOLEAN NOT NULL DEFAULT FALSE,
    last_used_at TIMESTAMPTZ NULL,
    PRIMARY KEY (asset_id, user_id)
);

-- 个人素材仅所有者可访问，旧记录可以安全归属给所有者。
-- 项目旧记录无法确认行为人，保留原字段作为历史数据，但新查询不读取它们。
INSERT INTO asset_user_state (asset_id, user_id, favorite, last_used_at)
SELECT id, owner_user_id, favorite, last_used_at FROM asset_item
WHERE scope = 'personal' AND (favorite OR last_used_at IS NOT NULL);
