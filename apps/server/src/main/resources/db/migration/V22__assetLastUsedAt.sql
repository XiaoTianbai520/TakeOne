-- #24 最近使用：新增独立的使用时间列，仅由真实使用/访问事件刷新（打开预览、读取内容/文本、复制/复用、合成取用、助手读取）。
-- 改名/移动/标签/收藏等元数据编辑只更新 updated_at，不再影响“最近使用”排序。
-- 仅新增列，不改写 V1–V21 既有表结构；历史数据该列为空，排序回退到 updated_at。

ALTER TABLE asset_item ADD COLUMN last_used_at TIMESTAMPTZ NULL;
