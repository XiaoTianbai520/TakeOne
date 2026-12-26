-- 截帧原件及其所有历史版本仍归工作区持有。查找逐键清理候选时保护原件，
-- 项目删除后仍由其它画布、个人主体或任务独立持有的引用也必须保留。
ALTER VIEW live_asset_object RENAME TO asset_and_canvas_object;
CREATE VIEW live_asset_object AS
    SELECT object_key FROM asset_and_canvas_object
    UNION ALL SELECT object_key FROM workspace_file_revision;
