-- 通用素材复制与更新须经过单独的目标范围确认。令牌按用户、来源版本、目标及成员范围绑定。
CREATE TABLE asset_share_plan (
    token uuid PRIMARY KEY,
    user_id bigint NOT NULL REFERENCES sys_user(id) ON DELETE CASCADE,
    source_id varchar(36) NOT NULL,
    source_version bigint NOT NULL,
    project_id bigint NOT NULL REFERENCES workspace_project(id) ON DELETE CASCADE,
    project_name text NOT NULL,
    audience text NOT NULL,
    target_id varchar(36),
    target_version bigint,
    expires_at timestamptz NOT NULL DEFAULT now() + interval '10 minutes'
);
CREATE INDEX asset_share_expiry ON asset_share_plan(expires_at);

ALTER TABLE canvas_media ADD COLUMN embedded_subject boolean NOT NULL DEFAULT false;

CREATE TABLE personal_subject (
    id uuid PRIMARY KEY,
    owner_user_id bigint NOT NULL REFERENCES sys_user(id) ON DELETE CASCADE,
    folder_id varchar(36) REFERENCES asset_folder(id) ON DELETE SET NULL,
    name varchar(20) NOT NULL CHECK (char_length(name) BETWEEN 1 AND 20),
    category text NOT NULL CHECK (category IN ('角色','场景','服装','道具','产品','风格','其他')),
    description varchar(1000) NOT NULL,
    version bigint NOT NULL DEFAULT 1,
    saved_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE(owner_user_id, name)
);
CREATE INDEX personal_subject_list ON personal_subject(owner_user_id, saved_at DESC, id DESC);

CREATE TABLE personal_subject_part (
    subject_id uuid NOT NULL REFERENCES personal_subject(id) ON DELETE CASCADE,
    ordinal smallint NOT NULL CHECK (ordinal BETWEEN 0 AND 4),
    kind text NOT NULL CHECK (kind IN ('image','video','audio')),
    object_key text NOT NULL,
    mime_type varchar(128) NOT NULL,
    size_bytes bigint NOT NULL,
    sha256 varchar(64),
    duration_ms bigint,
    PRIMARY KEY(subject_id, ordinal)
);
CREATE INDEX personal_subject_objects ON personal_subject_part(object_key);
ALTER VIEW live_asset_object RENAME TO before_subject_object;
CREATE VIEW live_asset_object AS
    SELECT object_key FROM before_subject_object
    UNION ALL SELECT object_key FROM personal_subject_part;

CREATE FUNCTION release_subject_part() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    INSERT INTO asset_stale_object (object_key, asset_id, asset_version, role, reason)
    VALUES (OLD.object_key, OLD.subject_id::text, 1, 'original', 'deleted')
    ON CONFLICT (object_key) DO NOTHING;
    RETURN NULL;
END;
$$;
CREATE TRIGGER release_subject_part AFTER DELETE ON personal_subject_part
FOR EACH ROW EXECUTE FUNCTION release_subject_part();
