-- 只有上游已换下的旧产物才需要额外证明。与媒体共享撤销窗口，媒体释放时一起清除。
CREATE TABLE canvas_subject_pin (
    file_id varchar(36) NOT NULL,
    media_id varchar(36) NOT NULL,
    source_id text NOT NULL,
    undo_until timestamptz,
    FOREIGN KEY (file_id, media_id) REFERENCES canvas_media(file_id, media_id) ON DELETE CASCADE
);
CREATE INDEX canvas_subject_pin_media ON canvas_subject_pin(file_id, media_id);
CREATE INDEX canvas_subject_pin_undo ON canvas_subject_pin(undo_until) WHERE undo_until IS NOT NULL;
