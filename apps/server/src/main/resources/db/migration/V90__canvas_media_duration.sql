-- 时长随画布持有的不可变内容保存，原件删除不影响主体后续校验。
ALTER TABLE canvas_media ADD COLUMN duration_ms BIGINT;
