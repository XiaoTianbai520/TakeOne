-- 成片来源跟随画布副本持有，撤销、复制及历史移除后无需再访问原项目记录。
ALTER TABLE canvas_media ADD COLUMN composed boolean NOT NULL DEFAULT false;
ALTER TABLE canvas_media ADD CONSTRAINT canvas_composed_video CHECK (NOT composed OR mime_type LIKE 'video/%');
