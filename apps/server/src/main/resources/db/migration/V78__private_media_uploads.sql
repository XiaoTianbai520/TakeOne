-- 已有项目素材保持其共享授权。只有从「我上传的」明确创建的来源记录受上传者限制。
ALTER TABLE asset_item
    ADD COLUMN private_upload boolean NOT NULL DEFAULT false,
    ADD COLUMN original_file_name text,
    ADD COLUMN sample_rate_hz integer,
    ADD CONSTRAINT asset_private_upload_check CHECK (
        NOT private_upload OR (scope = 'project' AND origin = 'upload' AND media_type <> 'text'
            AND original_file_name IS NOT NULL AND folder_id IS NULL)
    );

CREATE INDEX idx_completed_uploads_by_user ON asset_upload
    (uploader_user_id, completed_at DESC, asset_id DESC) WHERE status = 'completed';
