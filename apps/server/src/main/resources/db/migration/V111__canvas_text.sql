-- 私人对话原件没有项目文件或项目素材记录。项目 ID 只用于限定会话权限。
CREATE TABLE private_markdown (
    id uuid PRIMARY KEY,
    user_id bigint NOT NULL REFERENCES sys_user(id) ON DELETE CASCADE,
    project_id bigint NOT NULL REFERENCES workspace_project(id) ON DELETE CASCADE,
    file_name text NOT NULL,
    object_key text NOT NULL UNIQUE,
    sha256 varchar(64) NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX private_markdown_project ON private_markdown(project_id, user_id);

-- 原件独占不可变对象，分享只创建独立正文。删除账号、项目时使用已有的持久重试机制。
CREATE FUNCTION release_private_markdown() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    INSERT INTO asset_stale_object(object_key, asset_id, asset_version, role, reason)
    VALUES (OLD.object_key, OLD.id::text, 1, 'original', 'deleted')
    ON CONFLICT (object_key) DO NOTHING;
    RETURN NULL;
END;
$$;
CREATE TRIGGER release_private_markdown AFTER DELETE ON private_markdown
FOR EACH ROW EXECUTE FUNCTION release_private_markdown();

-- 预检仅记录引用、范围和可见成员，不缓存正文或原件地址。
CREATE TABLE text_share_plan (
    token uuid PRIMARY KEY,
    user_id bigint NOT NULL REFERENCES sys_user(id) ON DELETE CASCADE,
    project_id bigint NOT NULL REFERENCES workspace_project(id) ON DELETE CASCADE,
    request_json text NOT NULL,
    audience_json text NOT NULL,
    expires_at timestamptz NOT NULL DEFAULT clock_timestamp() + interval '5 minutes'
);
CREATE INDEX text_share_expiry ON text_share_plan(expires_at);

-- 单删附件消息不改变其回复和追问的授权边界。
ALTER TABLE agent_message ADD COLUMN private_text boolean NOT NULL DEFAULT false;
