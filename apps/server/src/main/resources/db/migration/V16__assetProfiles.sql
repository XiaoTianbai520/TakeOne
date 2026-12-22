-- #30 创作资产档案：系统预设 + 作用域自定义类型/字段、档案值、与素材的多对多关联。
-- 只新增表与种子数据，不改写 V1–V15 已发布的表结构。

CREATE TABLE creative_asset_type (
    id VARCHAR(36) PRIMARY KEY,
    scope VARCHAR(16) NOT NULL,
    owner_user_id BIGINT NULL REFERENCES sys_user(id) ON DELETE CASCADE,
    project_id BIGINT NULL REFERENCES workspace_project(id) ON DELETE CASCADE,
    type_key VARCHAR(64) NOT NULL,
    name VARCHAR(60) NOT NULL,
    preset BOOLEAN NOT NULL DEFAULT FALSE,
    fields JSONB NOT NULL DEFAULT '[]'::jsonb,
    version BIGINT NOT NULL DEFAULT 1,
    created_by BIGINT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT creative_asset_type_scope_check CHECK (
        (scope = 'system' AND owner_user_id IS NULL AND project_id IS NULL AND preset = TRUE)
        OR (scope = 'personal' AND owner_user_id IS NOT NULL AND project_id IS NULL AND preset = FALSE)
        OR (scope = 'project' AND project_id IS NOT NULL AND owner_user_id IS NULL AND preset = FALSE)
    ),
    CONSTRAINT creative_asset_type_name_check CHECK (char_length(btrim(name)) BETWEEN 1 AND 60),
    CONSTRAINT creative_asset_type_fields_check CHECK (jsonb_typeof(fields) = 'array'),
    CONSTRAINT creative_asset_type_version_check CHECK (version >= 1)
);

CREATE UNIQUE INDEX uq_creative_asset_type_name ON creative_asset_type (
    scope, COALESCE(owner_user_id, 0), COALESCE(project_id, 0), lower(name)
);
CREATE UNIQUE INDEX uq_creative_asset_type_key ON creative_asset_type (
    scope, COALESCE(owner_user_id, 0), COALESCE(project_id, 0), type_key
);
CREATE INDEX idx_creative_asset_type_owner ON creative_asset_type (owner_user_id) WHERE scope = 'personal';
CREATE INDEX idx_creative_asset_type_project ON creative_asset_type (project_id) WHERE scope = 'project';

INSERT INTO creative_asset_type (id, scope, type_key, name, preset, fields, created_by) VALUES
('preset-role', 'system', 'role', '角色', TRUE, '[
  {"key":"appearance","label":"外观","type":"text","required":false,"options":[]},
  {"key":"personality","label":"性格","type":"textarea","required":false,"options":[]},
  {"key":"background","label":"背景","type":"textarea","required":false,"options":[]}
]'::jsonb, 0),
('preset-scene', 'system', 'scene', '场景', TRUE, '[
  {"key":"location","label":"地点","type":"text","required":false,"options":[]},
  {"key":"atmosphere","label":"氛围","type":"textarea","required":false,"options":[]},
  {"key":"timeOfDay","label":"时段","type":"text","required":false,"options":[]}
]'::jsonb, 0),
('preset-prop', 'system', 'prop', '道具', TRUE, '[
  {"key":"material","label":"材质","type":"text","required":false,"options":[]},
  {"key":"function","label":"用途","type":"textarea","required":false,"options":[]}
]'::jsonb, 0),
('preset-style', 'system', 'style', '风格', TRUE, '[
  {"key":"description","label":"风格描述","type":"textarea","required":false,"options":[]},
  {"key":"colorPalette","label":"色彩倾向","type":"text","required":false,"options":[]},
  {"key":"lighting","label":"光影特征","type":"text","required":false,"options":[]}
]'::jsonb, 0);

CREATE TABLE creative_profile (
    id VARCHAR(36) PRIMARY KEY,
    type_id VARCHAR(36) NOT NULL REFERENCES creative_asset_type(id) ON DELETE RESTRICT,
    scope VARCHAR(16) NOT NULL,
    owner_user_id BIGINT NULL REFERENCES sys_user(id) ON DELETE CASCADE,
    project_id BIGINT NULL REFERENCES workspace_project(id) ON DELETE CASCADE,
    name VARCHAR(160) NOT NULL,
    values JSONB NOT NULL DEFAULT '{}'::jsonb,
    version BIGINT NOT NULL DEFAULT 1,
    created_by BIGINT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT creative_profile_scope_check CHECK (
        (scope = 'personal' AND owner_user_id IS NOT NULL AND project_id IS NULL)
        OR (scope = 'project' AND project_id IS NOT NULL AND owner_user_id IS NULL)
    ),
    CONSTRAINT creative_profile_name_check CHECK (char_length(btrim(name)) BETWEEN 1 AND 160),
    CONSTRAINT creative_profile_values_check CHECK (jsonb_typeof(values) = 'object'),
    CONSTRAINT creative_profile_version_check CHECK (version >= 1)
);

CREATE UNIQUE INDEX uq_creative_profile_name ON creative_profile (
    scope, COALESCE(owner_user_id, 0), COALESCE(project_id, 0), lower(name)
);
CREATE INDEX idx_creative_profile_type ON creative_profile (type_id);
CREATE INDEX idx_creative_profile_owner ON creative_profile (owner_user_id) WHERE scope = 'personal';
CREATE INDEX idx_creative_profile_project ON creative_profile (project_id) WHERE scope = 'project';

CREATE TABLE creative_profile_asset (
    profile_id VARCHAR(36) NOT NULL REFERENCES creative_profile(id) ON DELETE CASCADE,
    asset_id VARCHAR(36) NOT NULL REFERENCES asset_item(id) ON DELETE CASCADE,
    created_by BIGINT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (profile_id, asset_id)
);

CREATE INDEX idx_creative_profile_asset_asset ON creative_profile_asset (asset_id);
