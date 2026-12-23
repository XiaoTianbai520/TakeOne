-- #59: 收藏和最近使用属于创作者（按 asset_id + user_id 隔离），不属于项目共享元数据。
CREATE TABLE asset_user_state (
    asset_id VARCHAR(36) NOT NULL REFERENCES asset_item(id) ON DELETE CASCADE,
    user_id BIGINT NOT NULL REFERENCES sys_user(id) ON DELETE CASCADE,
    favorite BOOLEAN NOT NULL DEFAULT FALSE,
    last_used_at TIMESTAMPTZ NULL,
    PRIMARY KEY (asset_id, user_id)
);
CREATE INDEX idx_asset_user_state_user ON asset_user_state (user_id);

-- 兼容策略（既有数据）：
-- 1) 个人空间素材仅所有者可访问，历史收藏/最近使用时间可归因于 owner_user_id，迁移到所有者名下；
--    既未收藏也从未使用的个人素材无需写入空状态行。
-- 2) 项目空间旧记录是项目共享元数据，无法确认具体行为人，不得把共享状态伪造成任何成员的个人行为；
--    收藏与使用状态统一落库 asset_user_state，业务查询不再读取 asset_item.favorite / last_used_at。
--    旧列原值保留作为历史审计与回滚参考，不归属任何用户。
INSERT INTO asset_user_state (asset_id, user_id, favorite, last_used_at)
SELECT id, owner_user_id, favorite, last_used_at FROM asset_item
WHERE scope = 'personal' AND owner_user_id IS NOT NULL AND (favorite OR last_used_at IS NOT NULL);

COMMENT ON TABLE asset_user_state IS '#59 创作者个人素材收藏与最近使用状态；项目空间历史共享值保留在 asset_item 旧列，不伪造归属';
