-- TakeOne 当前基线。表与序列使用 Flyway 指定的 Schema。

CREATE TABLE agent_memory (
    id bigint NOT NULL,
    user_id bigint NOT NULL,
    project_id bigint,
    memory_key character varying(128) NOT NULL,
    category character varying(32) DEFAULT 'general'::character varying NOT NULL,
    content text DEFAULT ''::text NOT NULL,
    revision character varying(64) NOT NULL,
    metadata jsonb DEFAULT '{}'::jsonb NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL
);

CREATE SEQUENCE agent_memory_id_seq
    START WITH 1
    INCREMENT BY 1
    NO MINVALUE
    NO MAXVALUE
    CACHE 1;

ALTER SEQUENCE agent_memory_id_seq OWNED BY agent_memory.id;

CREATE TABLE agent_message (
    id character varying(64) NOT NULL,
    session_id character varying(64) NOT NULL,
    user_id bigint NOT NULL,
    project_id bigint NOT NULL,
    seq bigint NOT NULL,
    role character varying(16) NOT NULL,
    reply_to character varying(64),
    content text DEFAULT ''::text NOT NULL,
    parts jsonb DEFAULT '[]'::jsonb NOT NULL,
    attachments jsonb,
    mentions jsonb,
    report jsonb,
    usage jsonb,
    error_message text,
    deleted boolean DEFAULT false NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT agent_message_role_check CHECK (((role)::text = ANY ((ARRAY['user'::character varying, 'assistant'::character varying, 'tool'::character varying, 'system'::character varying])::text[])))
);

CREATE TABLE agent_session (
    id character varying(64) NOT NULL,
    user_id bigint NOT NULL,
    project_id bigint NOT NULL,
    workspace_dir text NOT NULL,
    parent_session_id character varying(64),
    name character varying(128) DEFAULT '新对话'::character varying NOT NULL,
    provider_id character varying(64),
    model_id character varying(128),
    thinking_level character varying(16),
    status character varying(16) DEFAULT 'idle'::character varying NOT NULL,
    stats jsonb DEFAULT '{}'::jsonb NOT NULL,
    metadata jsonb DEFAULT '{}'::jsonb NOT NULL,
    message_count integer DEFAULT 0 NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT agent_session_status_check CHECK (((status)::text = ANY ((ARRAY['idle'::character varying, 'running'::character varying, 'completed'::character varying, 'error'::character varying, 'cancelled'::character varying])::text[]))),
    CONSTRAINT agent_session_thinking_level_check CHECK (((thinking_level IS NULL) OR ((thinking_level)::text = ANY ((ARRAY['off'::character varying, 'low'::character varying, 'medium'::character varying, 'high'::character varying])::text[]))))
);

CREATE TABLE ai_language_provider (
    provider_id character varying(64) NOT NULL,
    label character varying(128),
    api_url text,
    protocol character varying(32),
    api_key text,
    models jsonb,
    enabled boolean,
    updated_at timestamp with time zone,
    user_id bigint NOT NULL
);

CREATE TABLE ai_media_provider (
    provider_id character varying(64) NOT NULL,
    file_name character varying(128),
    label character varying(128),
    source_code text,
    revision character varying(64),
    config jsonb,
    models jsonb,
    enabled boolean,
    updated_at timestamp with time zone,
    user_id bigint NOT NULL
);

CREATE TABLE asset_content_update (
    id character varying(36) NOT NULL,
    asset_id character varying(36) NOT NULL,
    uploader_user_id bigint NOT NULL,
    expected_version bigint NOT NULL,
    expected_size bigint NOT NULL,
    expected_mime character varying(128) NOT NULL,
    declared_media_type character varying(16) NOT NULL,
    declared_file_name character varying(255) NOT NULL,
    staging_key text NOT NULL,
    status character varying(16) DEFAULT 'pending'::character varying NOT NULL,
    expires_at timestamp with time zone NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    completed_at timestamp with time zone,
    idempotency_key character varying(128),
    actual_size bigint,
    actual_mime character varying(128),
    actual_media_type character varying(16),
    sha256 character(64),
    CONSTRAINT asset_content_update_declared_media_type_check CHECK (((declared_media_type)::text = ANY ((ARRAY['image'::character varying, 'video'::character varying, 'audio'::character varying, 'text'::character varying])::text[]))),
    CONSTRAINT asset_content_update_expected_size_check CHECK ((expected_size >= 0)),
    CONSTRAINT asset_content_update_expected_version_check CHECK ((expected_version >= 1)),
    CONSTRAINT asset_content_update_status_check CHECK (((status)::text = ANY ((ARRAY['pending'::character varying, 'completed'::character varying, 'aborted'::character varying, 'expired'::character varying])::text[])))
);

CREATE TABLE asset_copy_operation (
    id bigint NOT NULL,
    user_id bigint NOT NULL,
    idempotency_key character varying(128) NOT NULL,
    operation character varying(16) NOT NULL,
    source_asset_id character varying(36) NOT NULL,
    target_project_id bigint NOT NULL,
    target_asset_id character varying(36) NOT NULL,
    target_version bigint NOT NULL,
    expected_version bigint NOT NULL,
    source_version bigint,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT asset_copy_operation_expected_version_check CHECK ((expected_version >= 1)),
    CONSTRAINT asset_copy_operation_operation_check CHECK (((operation)::text = ANY ((ARRAY['copy'::character varying, 'update'::character varying])::text[]))),
    CONSTRAINT asset_copy_operation_target_version_check CHECK ((target_version >= 1))
);

CREATE SEQUENCE asset_copy_operation_id_seq
    START WITH 1
    INCREMENT BY 1
    NO MINVALUE
    NO MAXVALUE
    CACHE 1;

ALTER SEQUENCE asset_copy_operation_id_seq OWNED BY asset_copy_operation.id;

CREATE TABLE asset_delete_confirmation (
    token character varying(64) NOT NULL,
    asset_id character varying(36) NOT NULL,
    user_id bigint NOT NULL,
    expected_version bigint NOT NULL,
    status character varying(16) DEFAULT 'pending'::character varying NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    expires_at timestamp with time zone NOT NULL,
    cancelled_at timestamp with time zone,
    consumed_at timestamp with time zone,
    CONSTRAINT asset_delete_confirmation_status_check CHECK (((status)::text = ANY ((ARRAY['pending'::character varying, 'cancelled'::character varying, 'consumed'::character varying, 'expired'::character varying])::text[]))),
    CONSTRAINT asset_delete_confirmation_version_check CHECK ((expected_version >= 1))
);

CREATE TABLE asset_folder (
    id character varying(36) NOT NULL,
    scope character varying(16) NOT NULL,
    owner_user_id bigint,
    project_id bigint,
    parent_id character varying(36),
    name character varying(255) NOT NULL,
    created_by bigint NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT asset_folder_name_check CHECK (((char_length(btrim((name)::text)) >= 1) AND (char_length(btrim((name)::text)) <= 255))),
    CONSTRAINT asset_folder_scope_check CHECK (((((scope)::text = 'personal'::text) AND (owner_user_id IS NOT NULL) AND (project_id IS NULL)) OR (((scope)::text = 'project'::text) AND (project_id IS NOT NULL) AND (owner_user_id IS NULL))))
);

CREATE TABLE asset_item (
    id character varying(36) NOT NULL,
    scope character varying(16) NOT NULL,
    owner_user_id bigint,
    project_id bigint,
    origin character varying(24) NOT NULL,
    media_type character varying(16) NOT NULL,
    display_name character varying(255) NOT NULL,
    mime_type character varying(128) NOT NULL,
    size_bytes bigint NOT NULL,
    object_key text NOT NULL,
    thumbnail_key text,
    preview_key text,
    sha256 character(64),
    width integer,
    height integer,
    duration_ms bigint,
    folder_id character varying(36),
    tags jsonb DEFAULT '[]'::jsonb NOT NULL,
    favorite boolean DEFAULT false NOT NULL,
    curated boolean DEFAULT true NOT NULL,
    status character varying(16) DEFAULT 'uploading'::character varying NOT NULL,
    version bigint DEFAULT 1 NOT NULL,
    source_asset_id character varying(36),
    source_version bigint,
    source_project_id bigint,
    generation_task_id character varying(64),
    generation_metadata jsonb,
    workflow_snapshot jsonb,
    created_by bigint NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    deleted_at timestamp with time zone,
    source_scope character varying(16),
    shared_by_user_id bigint,
    shared_at timestamp with time zone,
    generation_output_index integer,
    last_used_at timestamp with time zone,
    CONSTRAINT asset_item_media_type_check CHECK (((media_type)::text = ANY ((ARRAY['image'::character varying, 'video'::character varying, 'audio'::character varying, 'text'::character varying])::text[]))),
    CONSTRAINT asset_item_origin_check CHECK (((origin)::text = ANY ((ARRAY['upload'::character varying, 'generated'::character varying, 'composed'::character varying, 'copied'::character varying, 'imported'::character varying])::text[]))),
    CONSTRAINT asset_item_scope_check CHECK (((((scope)::text = 'personal'::text) AND (owner_user_id IS NOT NULL) AND (project_id IS NULL)) OR (((scope)::text = 'project'::text) AND (project_id IS NOT NULL) AND (owner_user_id IS NULL)))),
    CONSTRAINT asset_item_size_check CHECK ((size_bytes >= 0)),
    CONSTRAINT asset_item_source_scope_check CHECK (((source_scope IS NULL) OR ((source_scope)::text = ANY ((ARRAY['personal'::character varying, 'project'::character varying])::text[])))),
    CONSTRAINT asset_item_status_check CHECK (((status)::text = ANY ((ARRAY['uploading'::character varying, 'ready'::character varying, 'failed'::character varying])::text[]))),
    CONSTRAINT asset_item_tags_check CHECK ((jsonb_typeof(tags) = 'array'::text)),
    CONSTRAINT asset_item_version_check CHECK ((version >= 1))
);

CREATE TABLE asset_stale_object (
    object_key text NOT NULL,
    asset_id character varying(36) NOT NULL,
    asset_version bigint NOT NULL,
    role character varying(16) NOT NULL,
    reason character varying(16) NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT asset_stale_object_reason_check CHECK (((reason)::text = ANY ((ARRAY['updated'::character varying, 'deleted'::character varying])::text[]))),
    CONSTRAINT asset_stale_object_role_check CHECK (((role)::text = ANY ((ARRAY['original'::character varying, 'thumbnail'::character varying, 'preview'::character varying])::text[]))),
    CONSTRAINT asset_stale_object_version_check CHECK ((asset_version >= 1))
);

CREATE TABLE asset_upload (
    id character varying(36) NOT NULL,
    asset_id character varying(36) NOT NULL,
    object_key text NOT NULL,
    staging_key text NOT NULL,
    uploader_user_id bigint NOT NULL,
    expected_size bigint NOT NULL,
    expected_mime character varying(128) NOT NULL,
    declared_media_type character varying(16) NOT NULL,
    multipart boolean DEFAULT false NOT NULL,
    s3_upload_id text,
    status character varying(16) DEFAULT 'pending'::character varying NOT NULL,
    expires_at timestamp with time zone NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    completed_at timestamp with time zone,
    idempotency_key character varying(128),
    expected_version bigint DEFAULT 1 NOT NULL,
    part_size bigint,
    part_count integer,
    staged_ready boolean DEFAULT false NOT NULL,
    actual_size bigint,
    actual_mime character varying(128),
    actual_media_type character varying(16),
    sha256 character(64),
    CONSTRAINT asset_upload_declared_media_type_check CHECK (((declared_media_type)::text = ANY ((ARRAY['image'::character varying, 'video'::character varying, 'audio'::character varying, 'text'::character varying])::text[]))),
    CONSTRAINT asset_upload_expected_size_check CHECK ((expected_size >= 0)),
    CONSTRAINT asset_upload_status_check CHECK (((status)::text = ANY ((ARRAY['pending'::character varying, 'completed'::character varying, 'aborted'::character varying, 'expired'::character varying])::text[])))
);

CREATE TABLE asset_user_state (
    asset_id character varying(36) NOT NULL,
    user_id bigint NOT NULL,
    favorite boolean DEFAULT false NOT NULL,
    last_used_at timestamp with time zone
);

CREATE TABLE asset_workflow_reuse (
    user_id bigint NOT NULL,
    idempotency_key character varying(200) NOT NULL,
    asset_id uuid NOT NULL,
    workflow_id character varying(64) NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL
);

CREATE TABLE comfyui_authorized_endpoint (
    id character varying(64) NOT NULL,
    endpoint_origin character varying(256) NOT NULL,
    description character varying(256),
    created_by bigint,
    created_at timestamp with time zone NOT NULL
);

CREATE TABLE comfyui_instance (
    id character varying(64) NOT NULL,
    name character varying(128) NOT NULL,
    scope character varying(16) NOT NULL,
    owner_user_id bigint,
    endpoint_url text NOT NULL,
    endpoint_origin character varying(256) NOT NULL,
    service_key character varying(256) NOT NULL,
    auth_type character varying(16) DEFAULT 'none'::character varying NOT NULL,
    auth_config jsonb DEFAULT '{}'::jsonb NOT NULL,
    access_policy character varying(32) DEFAULT 'owner_only'::character varying NOT NULL,
    enabled boolean DEFAULT true NOT NULL,
    last_check_status character varying(32),
    last_check_message text,
    last_checked_at timestamp with time zone,
    revision character varying(64) NOT NULL,
    created_by bigint,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    CONSTRAINT comfyui_instance_access_policy_check CHECK (((((scope)::text = 'personal'::text) AND ((access_policy)::text = 'owner_only'::text)) OR (((scope)::text = 'public'::text) AND ((access_policy)::text = ANY ((ARRAY['all_creators'::character varying, 'selected_creators'::character varying])::text[]))))),
    CONSTRAINT comfyui_instance_auth_type_check CHECK (((auth_type)::text = ANY ((ARRAY['none'::character varying, 'bearer'::character varying, 'basic'::character varying, 'header'::character varying])::text[]))),
    CONSTRAINT comfyui_instance_owner_check CHECK (((((scope)::text = 'public'::text) AND (owner_user_id IS NULL)) OR (((scope)::text = 'personal'::text) AND (owner_user_id IS NOT NULL)))),
    CONSTRAINT comfyui_instance_scope_check CHECK (((scope)::text = ANY ((ARRAY['public'::character varying, 'personal'::character varying])::text[])))
);

CREATE TABLE comfyui_instance_access (
    instance_id character varying(64) NOT NULL,
    user_id bigint NOT NULL,
    granted_by bigint,
    created_at timestamp with time zone NOT NULL
);

CREATE TABLE comfyui_workflow (
    id character varying(64) NOT NULL,
    instance_id character varying(64) NOT NULL,
    scope character varying(16) NOT NULL,
    owner_user_id bigint,
    model_id character varying(128) NOT NULL,
    name character varying(128) NOT NULL,
    media_type character varying(16) NOT NULL,
    generation_mode character varying(64) DEFAULT 'text2image'::character varying NOT NULL,
    draft_definition jsonb DEFAULT '{}'::jsonb NOT NULL,
    published_version_id character varying(64),
    published_version_number integer DEFAULT 0 NOT NULL,
    status character varying(16) DEFAULT 'draft'::character varying NOT NULL,
    last_validation jsonb,
    copied_from_workflow_id character varying(64),
    revision character varying(64) NOT NULL,
    created_by bigint,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    CONSTRAINT comfyui_workflow_media_type_check CHECK (((media_type)::text = ANY ((ARRAY['image'::character varying, 'video'::character varying, 'audio'::character varying])::text[]))),
    CONSTRAINT comfyui_workflow_owner_check CHECK (((((scope)::text = 'public'::text) AND (owner_user_id IS NULL)) OR (((scope)::text = 'personal'::text) AND (owner_user_id IS NOT NULL)))),
    CONSTRAINT comfyui_workflow_scope_check CHECK (((scope)::text = ANY ((ARRAY['public'::character varying, 'personal'::character varying])::text[]))),
    CONSTRAINT comfyui_workflow_status_check CHECK (((status)::text = ANY ((ARRAY['draft'::character varying, 'published'::character varying])::text[])))
);

CREATE TABLE comfyui_workflow_user_config (
    user_id bigint NOT NULL,
    workflow_id character varying(64) NOT NULL,
    enabled boolean DEFAULT true NOT NULL,
    updated_at timestamp with time zone NOT NULL
);

CREATE TABLE comfyui_workflow_version (
    id character varying(64) NOT NULL,
    workflow_id character varying(64) NOT NULL,
    version_number integer NOT NULL,
    model_id character varying(128) NOT NULL,
    media_type character varying(16) NOT NULL,
    generation_mode character varying(64) NOT NULL,
    definition_json jsonb NOT NULL,
    published_by bigint,
    created_at timestamp with time zone NOT NULL,
    CONSTRAINT comfyui_workflow_version_media_type_check CHECK (((media_type)::text = ANY ((ARRAY['image'::character varying, 'video'::character varying, 'audio'::character varying])::text[]))),
    CONSTRAINT comfyui_workflow_version_number_check CHECK ((version_number >= 1))
);

CREATE TABLE composition_input (
    id bigint NOT NULL,
    job_id character varying(36) NOT NULL,
    role character varying(16) NOT NULL,
    "position" integer NOT NULL,
    asset_id character varying(36) NOT NULL,
    scope character varying(16) NOT NULL,
    owner_user_id bigint,
    project_id bigint,
    origin character varying(24) NOT NULL,
    asset_version bigint NOT NULL,
    object_key text NOT NULL,
    start_ms bigint DEFAULT 0 NOT NULL,
    duration_ms bigint,
    volume double precision,
    source_node_id character varying(128),
    source_canvas_id character varying(128),
    created_at timestamp with time zone NOT NULL,
    released_at timestamp with time zone,
    CONSTRAINT ck_composition_input_role CHECK (((role)::text = ANY ((ARRAY['video'::character varying, 'audio'::character varying])::text[])))
);

CREATE SEQUENCE composition_input_id_seq
    START WITH 1
    INCREMENT BY 1
    NO MINVALUE
    NO MAXVALUE
    CACHE 1;

ALTER SEQUENCE composition_input_id_seq OWNED BY composition_input.id;

CREATE TABLE composition_job (
    id character varying(36) NOT NULL,
    project_id bigint NOT NULL,
    created_by bigint NOT NULL,
    idempotency_key character varying(128) NOT NULL,
    request_hash character(64) NOT NULL,
    status character varying(16) NOT NULL,
    output_asset_id character varying(36),
    error_code character varying(64),
    error_message character varying(1000),
    request_json jsonb NOT NULL,
    result_json jsonb,
    created_at timestamp with time zone NOT NULL,
    started_at timestamp with time zone,
    finished_at timestamp with time zone,
    updated_at timestamp with time zone NOT NULL,
    CONSTRAINT ck_composition_job_status CHECK (((status)::text = ANY ((ARRAY['queued'::character varying, 'running'::character varying, 'succeeded'::character varying, 'failed'::character varying, 'cancelled'::character varying])::text[])))
);

CREATE TABLE creative_asset_type (
    id character varying(36) NOT NULL,
    scope character varying(16) NOT NULL,
    owner_user_id bigint,
    project_id bigint,
    type_key character varying(64) NOT NULL,
    name character varying(60) NOT NULL,
    preset boolean DEFAULT false NOT NULL,
    fields jsonb DEFAULT '[]'::jsonb NOT NULL,
    version bigint DEFAULT 1 NOT NULL,
    created_by bigint NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT creative_asset_type_fields_check CHECK ((jsonb_typeof(fields) = 'array'::text)),
    CONSTRAINT creative_asset_type_name_check CHECK (((char_length(btrim((name)::text)) >= 1) AND (char_length(btrim((name)::text)) <= 60))),
    CONSTRAINT creative_asset_type_scope_check CHECK (((((scope)::text = 'system'::text) AND (owner_user_id IS NULL) AND (project_id IS NULL) AND (preset = true)) OR (((scope)::text = 'personal'::text) AND (owner_user_id IS NOT NULL) AND (project_id IS NULL) AND (preset = false)) OR (((scope)::text = 'project'::text) AND (project_id IS NOT NULL) AND (owner_user_id IS NULL) AND (preset = false)))),
    CONSTRAINT creative_asset_type_version_check CHECK ((version >= 1))
);

CREATE TABLE creative_profile (
    id character varying(36) NOT NULL,
    type_id character varying(36) NOT NULL,
    scope character varying(16) NOT NULL,
    owner_user_id bigint,
    project_id bigint,
    name character varying(160) NOT NULL,
    "values" jsonb DEFAULT '{}'::jsonb NOT NULL,
    version bigint DEFAULT 1 NOT NULL,
    created_by bigint NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT creative_profile_name_check CHECK (((char_length(btrim((name)::text)) >= 1) AND (char_length(btrim((name)::text)) <= 160))),
    CONSTRAINT creative_profile_scope_check CHECK (((((scope)::text = 'personal'::text) AND (owner_user_id IS NOT NULL) AND (project_id IS NULL)) OR (((scope)::text = 'project'::text) AND (project_id IS NOT NULL) AND (owner_user_id IS NULL)))),
    CONSTRAINT creative_profile_values_check CHECK ((jsonb_typeof("values") = 'object'::text)),
    CONSTRAINT creative_profile_version_check CHECK ((version >= 1))
);

CREATE TABLE creative_profile_asset (
    profile_id character varying(36) NOT NULL,
    asset_id character varying(36) NOT NULL,
    created_by bigint NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL
);

CREATE TABLE curation_analysis_request (
    id character varying(36) NOT NULL,
    scope character varying(16) NOT NULL,
    owner_user_id bigint,
    project_id bigint,
    created_by bigint NOT NULL,
    provider_id character varying(128) NOT NULL,
    model_id character varying(160) NOT NULL,
    protocol character varying(48) NOT NULL,
    model_label character varying(200) NOT NULL,
    asset_ids jsonb NOT NULL,
    items jsonb NOT NULL,
    asset_count integer NOT NULL,
    scope_hash character varying(64) NOT NULL,
    status character varying(24) NOT NULL,
    estimate jsonb NOT NULL,
    estimate_total_tokens integer NOT NULL,
    estimate_note text NOT NULL,
    cost_basis character varying(32) NOT NULL,
    expires_at timestamp with time zone NOT NULL,
    authorized_at timestamp with time zone,
    authorization_token_hash character varying(64),
    idempotency_key character varying(128),
    provider_call_count integer DEFAULT 0 NOT NULL,
    error_code character varying(64),
    error_message character varying(500),
    result_summary jsonb,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    completed_at timestamp with time zone,
    request_hash character varying(64),
    CONSTRAINT curation_analysis_asset_count_check CHECK ((asset_count >= 1)),
    CONSTRAINT curation_analysis_scope_check CHECK (((((scope)::text = 'personal'::text) AND (owner_user_id IS NOT NULL) AND (project_id IS NULL)) OR (((scope)::text = 'project'::text) AND (project_id IS NOT NULL) AND (owner_user_id IS NULL)))),
    CONSTRAINT curation_analysis_status_check CHECK (((status)::text = ANY ((ARRAY['pending_authorization'::character varying, 'running'::character varying, 'completed'::character varying, 'failed'::character varying, 'timeout'::character varying, 'rejected'::character varying, 'expired'::character varying])::text[])))
);

CREATE TABLE curation_human_decision (
    id character varying(36) NOT NULL,
    asset_id character varying(36) NOT NULL,
    scope character varying(16) NOT NULL,
    owner_user_id bigint,
    project_id bigint,
    action character varying(24) NOT NULL,
    profile_id character varying(36),
    field_key character varying(64),
    actor_user_id bigint NOT NULL,
    suggestion_id character varying(36),
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT curation_decision_action_check CHECK (((action)::text = ANY ((ARRAY['linked'::character varying, 'unlinked'::character varying, 'link_confirmed'::character varying, 'link_corrected'::character varying, 'link_declined'::character varying, 'confirmed'::character varying, 'corrected'::character varying, 'field_confirmed'::character varying, 'field_corrected'::character varying, 'field_skipped'::character varying, 'skipped'::character varying, 'dismissed'::character varying, 'asset_skipped'::character varying, 'manual_edit'::character varying])::text[]))),
    CONSTRAINT curation_decision_scope_check CHECK (((((scope)::text = 'personal'::text) AND (owner_user_id IS NOT NULL) AND (project_id IS NULL)) OR (((scope)::text = 'project'::text) AND (project_id IS NOT NULL) AND (owner_user_id IS NULL))))
);

CREATE TABLE curation_suggestion (
    id character varying(36) NOT NULL,
    asset_id character varying(36) NOT NULL,
    scope character varying(16) NOT NULL,
    owner_user_id bigint,
    project_id bigint,
    kind character varying(16) NOT NULL,
    source character varying(8) NOT NULL,
    status character varying(16) NOT NULL,
    profile_id character varying(36),
    field_key character varying(64),
    proposed_value jsonb,
    confidence numeric(5,4) DEFAULT 0 NOT NULL,
    reason text NOT NULL,
    evidence jsonb DEFAULT '{}'::jsonb NOT NULL,
    conflict boolean DEFAULT false NOT NULL,
    analysis_request_id character varying(36),
    dedupe_key character varying(200) NOT NULL,
    resolved_profile_id character varying(36),
    resolved_field_key character varying(64),
    resolved_value jsonb,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    decided_by bigint,
    decided_at timestamp with time zone,
    CONSTRAINT curation_suggestion_kind_check CHECK (((kind)::text = ANY ((ARRAY['link'::character varying, 'field'::character varying])::text[]))),
    CONSTRAINT curation_suggestion_scope_check CHECK (((((scope)::text = 'personal'::text) AND (owner_user_id IS NOT NULL) AND (project_id IS NULL)) OR (((scope)::text = 'project'::text) AND (project_id IS NOT NULL) AND (owner_user_id IS NULL)))),
    CONSTRAINT curation_suggestion_source_check CHECK (((source)::text = ANY ((ARRAY['rule'::character varying, 'model'::character varying])::text[]))),
    CONSTRAINT curation_suggestion_status_check CHECK (((status)::text = ANY ((ARRAY['pending'::character varying, 'confirmed'::character varying, 'corrected'::character varying, 'skipped'::character varying, 'dismissed'::character varying, 'superseded'::character varying])::text[])))
);

CREATE TABLE media_generation_task (
    id character varying(64) NOT NULL,
    user_id bigint NOT NULL,
    project_id bigint,
    workspace_dir text,
    media_type character varying(16) NOT NULL,
    provider_id character varying(64) NOT NULL,
    model_id character varying(200) NOT NULL,
    idempotency_key character varying(128),
    status character varying(16) DEFAULT 'pending'::character varying NOT NULL,
    progress integer DEFAULT 0 NOT NULL,
    request_payload jsonb DEFAULT '{}'::jsonb NOT NULL,
    result_files jsonb DEFAULT '[]'::jsonb NOT NULL,
    external_task_id character varying(256),
    error_message text,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    completed_at timestamp with time zone,
    comfyui_instance_id character varying(64),
    service_key character varying(256),
    workflow_id character varying(64),
    workflow_version_id character varying(64),
    workflow_version_number integer,
    workflow_definition_snapshot jsonb,
    task_source character varying(32) DEFAULT 'canvas'::character varying NOT NULL,
    cancel_state character varying(32),
    cancel_message text,
    preview_result jsonb,
    CONSTRAINT media_task_cancel_state_check CHECK (((cancel_state IS NULL) OR ((cancel_state)::text = ANY ((ARRAY['requested'::character varying, 'confirmed'::character varying, 'uncertain'::character varying])::text[])))),
    CONSTRAINT media_task_progress_check CHECK (((progress >= 0) AND (progress <= 100))),
    CONSTRAINT media_task_source_check CHECK (((task_source)::text = ANY ((ARRAY['canvas'::character varying, 'agent'::character varying, 'dry_run'::character varying])::text[]))),
    CONSTRAINT media_task_status_check CHECK (((status)::text = ANY ((ARRAY['pending'::character varying, 'submitting'::character varying, 'running'::character varying, 'completed'::character varying, 'failed'::character varying, 'cancelled'::character varying])::text[]))),
    CONSTRAINT media_task_type_check CHECK (((media_type)::text = ANY ((ARRAY['image'::character varying, 'video'::character varying, 'audio'::character varying])::text[])))
);

CREATE TABLE skill_file (
    skill_id character varying(36) NOT NULL,
    path text NOT NULL,
    ordinal integer NOT NULL,
    size_bytes bigint NOT NULL,
    sha256 character varying(64) NOT NULL,
    object_key text NOT NULL,
    CONSTRAINT ck_skill_file_size CHECK ((size_bytes >= 0))
);

CREATE TABLE skill_item (
    id character varying(36) NOT NULL,
    scope character varying(16) NOT NULL,
    owner_user_id bigint,
    project_id bigint,
    skill_name character varying(512) NOT NULL,
    description text DEFAULT ''::text NOT NULL,
    enabled boolean DEFAULT true NOT NULL,
    revision bigint DEFAULT 1 NOT NULL,
    file_order jsonb DEFAULT '[]'::jsonb NOT NULL,
    created_by bigint NOT NULL,
    updated_by bigint NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    deleted_at timestamp with time zone,
    CONSTRAINT ck_skill_item_revision CHECK ((revision >= 1)),
    CONSTRAINT ck_skill_item_scope CHECK (((((scope)::text = 'personal'::text) AND (owner_user_id IS NOT NULL) AND (project_id IS NULL)) OR (((scope)::text = 'project'::text) AND (project_id IS NOT NULL) AND (owner_user_id IS NULL))))
);

CREATE TABLE skill_meta (
    skill_name character varying(128) NOT NULL,
    description text,
    enabled boolean,
    file_order jsonb,
    updated_at timestamp with time zone,
    user_id bigint NOT NULL
);

CREATE TABLE storage_cleanup_action (
    id bigint NOT NULL,
    scope character varying(16) NOT NULL,
    scope_id bigint NOT NULL,
    prefix text NOT NULL,
    multipart_key text,
    multipart_id text,
    repeat_until timestamp with time zone,
    retry_at timestamp with time zone DEFAULT now() NOT NULL,
    attempts integer DEFAULT 0 NOT NULL,
    last_error character varying(64)
);

CREATE SEQUENCE storage_cleanup_action_id_seq
    START WITH 1
    INCREMENT BY 1
    NO MINVALUE
    NO MAXVALUE
    CACHE 1;

ALTER SEQUENCE storage_cleanup_action_id_seq OWNED BY storage_cleanup_action.id;

CREATE TABLE storage_cleanup_job (
    scope character varying(16) NOT NULL,
    scope_id bigint NOT NULL,
    owner_user_id bigint NOT NULL,
    confirmation_name text,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT storage_cleanup_job_scope_check CHECK (((scope)::text = ANY ((ARRAY['project'::character varying, 'personal'::character varying])::text[])))
);

CREATE TABLE sys_personalization (
    doc_type character varying(32) NOT NULL,
    content text NOT NULL,
    revision character varying(64) NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    user_id bigint NOT NULL
);

CREATE TABLE sys_setting (
    setting_key character varying(64) NOT NULL,
    setting_value jsonb NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    user_id bigint NOT NULL
);

CREATE TABLE sys_system_config (
    config_key character varying(64) NOT NULL,
    config_value jsonb NOT NULL,
    updated_at timestamp with time zone NOT NULL
);

CREATE TABLE sys_user (
    id bigint NOT NULL,
    username character varying(32) NOT NULL,
    nickname character varying(32) NOT NULL,
    password_hash character varying(255) NOT NULL,
    role character varying(16) NOT NULL,
    status character varying(16) NOT NULL,
    last_login_at timestamp with time zone,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    CONSTRAINT sys_user_role_check CHECK (((role)::text = ANY ((ARRAY['admin'::character varying, 'user'::character varying])::text[]))),
    CONSTRAINT sys_user_status_check CHECK (((status)::text = ANY ((ARRAY['active'::character varying, 'disabled'::character varying])::text[]))),
    CONSTRAINT sys_user_username_length_check CHECK (((char_length((username)::text) >= 3) AND (char_length((username)::text) <= 32)))
);

CREATE SEQUENCE sys_user_id_seq
    START WITH 1
    INCREMENT BY 1
    NO MINVALUE
    NO MAXVALUE
    CACHE 1;

ALTER SEQUENCE sys_user_id_seq OWNED BY sys_user.id;

CREATE TABLE sys_user_session (
    id bigint NOT NULL,
    user_id bigint NOT NULL,
    token_hash character varying(64) NOT NULL,
    remember_me boolean NOT NULL,
    user_agent text,
    ip_address character varying(64),
    expires_at timestamp with time zone NOT NULL,
    created_at timestamp with time zone NOT NULL
);

CREATE SEQUENCE sys_user_session_id_seq
    START WITH 1
    INCREMENT BY 1
    NO MINVALUE
    NO MAXVALUE
    CACHE 1;

ALTER SEQUENCE sys_user_session_id_seq OWNED BY sys_user_session.id;

CREATE TABLE workspace_directory (
    id character varying(36) NOT NULL,
    project_id bigint NOT NULL,
    logical_path text NOT NULL,
    name character varying(255) NOT NULL,
    created_by bigint NOT NULL,
    updated_by bigint NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    deleted_at timestamp with time zone,
    CONSTRAINT workspace_directory_name_check CHECK (((char_length(btrim((name)::text)) >= 1) AND (char_length(btrim((name)::text)) <= 255))),
    CONSTRAINT workspace_directory_path_check CHECK ((((char_length(logical_path) >= 1) AND (char_length(logical_path) <= 4096)) AND ("left"(logical_path, 1) <> '/'::text) AND ("right"(logical_path, 1) <> '/'::text) AND (strpos(logical_path, chr(92)) = 0) AND (logical_path !~ '(^|/)\.\.?(/|$)'::text) AND (logical_path !~ '[[:cntrl:]]'::text)))
);

CREATE TABLE workspace_file (
    id character varying(36) NOT NULL,
    project_id bigint NOT NULL,
    logical_path text NOT NULL,
    kind character varying(24) NOT NULL,
    name character varying(255) NOT NULL,
    mime_type character varying(128) NOT NULL,
    object_key text NOT NULL,
    size_bytes bigint DEFAULT 0 NOT NULL,
    revision bigint DEFAULT 1 NOT NULL,
    sha256 character varying(64) NOT NULL,
    encoding character varying(16),
    created_by bigint NOT NULL,
    updated_by bigint NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    deleted_at timestamp with time zone,
    CONSTRAINT workspace_file_encoding_check CHECK (((encoding IS NULL) OR ((encoding)::text = ANY ((ARRAY['utf-8'::character varying, 'utf-8-bom'::character varying, 'utf-16le'::character varying, 'utf-16be'::character varying])::text[])))),
    CONSTRAINT workspace_file_kind_check CHECK (((kind)::text = ANY ((ARRAY['canvas'::character varying, 'document'::character varying, 'image'::character varying, 'video'::character varying, 'audio'::character varying, 'text'::character varying, 'binary'::character varying])::text[]))),
    CONSTRAINT workspace_file_mime_check CHECK (((char_length(btrim((mime_type)::text)) >= 1) AND (char_length(btrim((mime_type)::text)) <= 128))),
    CONSTRAINT workspace_file_name_check CHECK (((char_length(btrim((name)::text)) >= 1) AND (char_length(btrim((name)::text)) <= 255))),
    CONSTRAINT workspace_file_path_check CHECK ((((char_length(logical_path) >= 1) AND (char_length(logical_path) <= 4096)) AND ("left"(logical_path, 1) <> '/'::text) AND ("right"(logical_path, 1) <> '/'::text) AND (strpos(logical_path, chr(92)) = 0) AND (logical_path !~ '(^|/)\.\.?(/|$)'::text) AND (logical_path !~ '[[:cntrl:]]'::text))),
    CONSTRAINT workspace_file_revision_check CHECK ((revision >= 1)),
    CONSTRAINT workspace_file_sha256_check CHECK (((sha256)::text ~ '^[a-f0-9]{64}$'::text)),
    CONSTRAINT workspace_file_size_check CHECK ((size_bytes >= 0))
);

CREATE TABLE workspace_file_revision (
    id bigint NOT NULL,
    file_id character varying(36) NOT NULL,
    project_id bigint NOT NULL,
    revision bigint NOT NULL,
    object_key text NOT NULL,
    size_bytes bigint NOT NULL,
    sha256 character varying(64) NOT NULL,
    mime_type character varying(128) NOT NULL,
    encoding character varying(16),
    created_by bigint NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT workspace_file_revision_check CHECK ((revision >= 1)),
    CONSTRAINT workspace_file_revision_size_check CHECK ((size_bytes >= 0))
);

CREATE SEQUENCE workspace_file_revision_id_seq
    START WITH 1
    INCREMENT BY 1
    NO MINVALUE
    NO MAXVALUE
    CACHE 1;

ALTER SEQUENCE workspace_file_revision_id_seq OWNED BY workspace_file_revision.id;

CREATE TABLE workspace_project (
    id bigint NOT NULL,
    name character varying(64),
    last_opened_at timestamp with time zone,
    created_at timestamp with time zone,
    owner_user_id bigint
);

CREATE SEQUENCE workspace_project_id_seq
    START WITH 1
    INCREMENT BY 1
    NO MINVALUE
    NO MAXVALUE
    CACHE 1;

ALTER SEQUENCE workspace_project_id_seq OWNED BY workspace_project.id;

CREATE TABLE workspace_project_member (
    project_id bigint NOT NULL,
    user_id bigint NOT NULL,
    role character varying(16) NOT NULL,
    last_opened_at timestamp with time zone,
    joined_at timestamp with time zone NOT NULL,
    CONSTRAINT workspace_project_member_role_check CHECK (((role)::text = ANY ((ARRAY['owner'::character varying, 'manager'::character varying, 'editor'::character varying])::text[])))
);

ALTER TABLE ONLY agent_memory ALTER COLUMN id SET DEFAULT nextval('agent_memory_id_seq'::regclass);

ALTER TABLE ONLY asset_copy_operation ALTER COLUMN id SET DEFAULT nextval('asset_copy_operation_id_seq'::regclass);

ALTER TABLE ONLY composition_input ALTER COLUMN id SET DEFAULT nextval('composition_input_id_seq'::regclass);

ALTER TABLE ONLY storage_cleanup_action ALTER COLUMN id SET DEFAULT nextval('storage_cleanup_action_id_seq'::regclass);

ALTER TABLE ONLY sys_user ALTER COLUMN id SET DEFAULT nextval('sys_user_id_seq'::regclass);

ALTER TABLE ONLY sys_user_session ALTER COLUMN id SET DEFAULT nextval('sys_user_session_id_seq'::regclass);

ALTER TABLE ONLY workspace_file_revision ALTER COLUMN id SET DEFAULT nextval('workspace_file_revision_id_seq'::regclass);

ALTER TABLE ONLY workspace_project ALTER COLUMN id SET DEFAULT nextval('workspace_project_id_seq'::regclass);

ALTER TABLE ONLY agent_memory
    ADD CONSTRAINT agent_memory_pkey PRIMARY KEY (id);

ALTER TABLE ONLY agent_memory
    ADD CONSTRAINT agent_memory_user_project_key_uniq UNIQUE NULLS NOT DISTINCT (user_id, project_id, memory_key);

ALTER TABLE ONLY agent_message
    ADD CONSTRAINT agent_message_pkey PRIMARY KEY (id);

ALTER TABLE ONLY agent_message
    ADD CONSTRAINT agent_message_session_seq_key UNIQUE (session_id, seq);

ALTER TABLE ONLY agent_session
    ADD CONSTRAINT agent_session_pkey PRIMARY KEY (id);

ALTER TABLE ONLY ai_language_provider
    ADD CONSTRAINT ai_language_provider_pkey PRIMARY KEY (user_id, provider_id);

ALTER TABLE ONLY ai_media_provider
    ADD CONSTRAINT ai_media_provider_pkey PRIMARY KEY (user_id, provider_id);

ALTER TABLE ONLY asset_content_update
    ADD CONSTRAINT asset_content_update_pkey PRIMARY KEY (id);

ALTER TABLE ONLY asset_copy_operation
    ADD CONSTRAINT asset_copy_operation_pkey PRIMARY KEY (id);

ALTER TABLE ONLY asset_delete_confirmation
    ADD CONSTRAINT asset_delete_confirmation_pkey PRIMARY KEY (token);

ALTER TABLE ONLY asset_folder
    ADD CONSTRAINT asset_folder_pkey PRIMARY KEY (id);

ALTER TABLE ONLY asset_item
    ADD CONSTRAINT asset_item_object_key_key UNIQUE (object_key);

ALTER TABLE ONLY asset_item
    ADD CONSTRAINT asset_item_pkey PRIMARY KEY (id);

ALTER TABLE ONLY asset_stale_object
    ADD CONSTRAINT asset_stale_object_pkey PRIMARY KEY (object_key);

ALTER TABLE ONLY asset_upload
    ADD CONSTRAINT asset_upload_pkey PRIMARY KEY (id);

ALTER TABLE ONLY asset_user_state
    ADD CONSTRAINT asset_user_state_pkey PRIMARY KEY (asset_id, user_id);

ALTER TABLE ONLY asset_workflow_reuse
    ADD CONSTRAINT asset_workflow_reuse_pkey PRIMARY KEY (user_id, idempotency_key);

ALTER TABLE ONLY comfyui_authorized_endpoint
    ADD CONSTRAINT comfyui_authorized_endpoint_endpoint_origin_key UNIQUE (endpoint_origin);

ALTER TABLE ONLY comfyui_authorized_endpoint
    ADD CONSTRAINT comfyui_authorized_endpoint_pkey PRIMARY KEY (id);

ALTER TABLE ONLY comfyui_instance_access
    ADD CONSTRAINT comfyui_instance_access_pkey PRIMARY KEY (instance_id, user_id);

ALTER TABLE ONLY comfyui_instance
    ADD CONSTRAINT comfyui_instance_pkey PRIMARY KEY (id);

ALTER TABLE ONLY comfyui_workflow
    ADD CONSTRAINT comfyui_workflow_pkey PRIMARY KEY (id);

ALTER TABLE ONLY comfyui_workflow_user_config
    ADD CONSTRAINT comfyui_workflow_user_config_pkey PRIMARY KEY (user_id, workflow_id);

ALTER TABLE ONLY comfyui_workflow_version
    ADD CONSTRAINT comfyui_workflow_version_pkey PRIMARY KEY (id);

ALTER TABLE ONLY composition_input
    ADD CONSTRAINT composition_input_pkey PRIMARY KEY (id);

ALTER TABLE ONLY composition_job
    ADD CONSTRAINT composition_job_pkey PRIMARY KEY (id);

ALTER TABLE ONLY creative_asset_type
    ADD CONSTRAINT creative_asset_type_pkey PRIMARY KEY (id);

ALTER TABLE ONLY creative_profile_asset
    ADD CONSTRAINT creative_profile_asset_pkey PRIMARY KEY (profile_id, asset_id);

ALTER TABLE ONLY creative_profile
    ADD CONSTRAINT creative_profile_pkey PRIMARY KEY (id);

ALTER TABLE ONLY curation_analysis_request
    ADD CONSTRAINT curation_analysis_request_pkey PRIMARY KEY (id);

ALTER TABLE ONLY curation_human_decision
    ADD CONSTRAINT curation_human_decision_pkey PRIMARY KEY (id);

ALTER TABLE ONLY curation_suggestion
    ADD CONSTRAINT curation_suggestion_pkey PRIMARY KEY (id);

ALTER TABLE ONLY media_generation_task
    ADD CONSTRAINT media_generation_task_pkey PRIMARY KEY (id);

ALTER TABLE ONLY skill_file
    ADD CONSTRAINT skill_file_pkey PRIMARY KEY (skill_id, path);

ALTER TABLE ONLY skill_item
    ADD CONSTRAINT skill_item_pkey PRIMARY KEY (id);

ALTER TABLE ONLY skill_meta
    ADD CONSTRAINT skill_meta_pkey PRIMARY KEY (user_id, skill_name);

ALTER TABLE ONLY storage_cleanup_action
    ADD CONSTRAINT storage_cleanup_action_pkey PRIMARY KEY (id);

ALTER TABLE ONLY storage_cleanup_job
    ADD CONSTRAINT storage_cleanup_job_pkey PRIMARY KEY (scope, scope_id);

ALTER TABLE ONLY sys_personalization
    ADD CONSTRAINT sys_personalization_pkey PRIMARY KEY (user_id, doc_type);

ALTER TABLE ONLY sys_setting
    ADD CONSTRAINT sys_setting_pkey PRIMARY KEY (user_id, setting_key);

ALTER TABLE ONLY sys_system_config
    ADD CONSTRAINT sys_system_config_pkey PRIMARY KEY (config_key);

ALTER TABLE ONLY sys_user
    ADD CONSTRAINT sys_user_pkey PRIMARY KEY (id);

ALTER TABLE ONLY sys_user_session
    ADD CONSTRAINT sys_user_session_pkey PRIMARY KEY (id);

ALTER TABLE ONLY sys_user_session
    ADD CONSTRAINT sys_user_session_token_hash_key UNIQUE (token_hash);

ALTER TABLE ONLY composition_input
    ADD CONSTRAINT uq_composition_input_position UNIQUE (job_id, role, "position");

ALTER TABLE ONLY composition_job
    ADD CONSTRAINT uq_composition_job_user_key UNIQUE (created_by, idempotency_key);

ALTER TABLE ONLY workspace_directory
    ADD CONSTRAINT workspace_directory_pkey PRIMARY KEY (id);

ALTER TABLE ONLY workspace_file
    ADD CONSTRAINT workspace_file_pkey PRIMARY KEY (id);

ALTER TABLE ONLY workspace_file_revision
    ADD CONSTRAINT workspace_file_revision_pkey PRIMARY KEY (id);

ALTER TABLE ONLY workspace_file_revision
    ADD CONSTRAINT workspace_file_revision_uk UNIQUE (file_id, revision);

ALTER TABLE ONLY workspace_project_member
    ADD CONSTRAINT workspace_project_member_pkey PRIMARY KEY (project_id, user_id);

ALTER TABLE ONLY workspace_project
    ADD CONSTRAINT workspace_project_pkey PRIMARY KEY (id);

CREATE INDEX agent_memory_user_project_idx ON agent_memory USING btree (user_id, project_id);

CREATE INDEX agent_message_reply_to_idx ON agent_message USING btree (session_id, reply_to) WHERE (reply_to IS NOT NULL);

CREATE INDEX agent_message_session_seq_idx ON agent_message USING btree (session_id, seq);

CREATE INDEX agent_message_user_project_idx ON agent_message USING btree (user_id, project_id);

CREATE INDEX agent_session_parent_idx ON agent_session USING btree (parent_session_id) WHERE (parent_session_id IS NOT NULL);

CREATE INDEX agent_session_user_project_updated_idx ON agent_session USING btree (user_id, project_id, updated_at DESC);

CREATE UNIQUE INDEX ai_media_provider_user_file_name_key ON ai_media_provider USING btree (user_id, file_name);

CREATE INDEX comfyui_instance_access_user_idx ON comfyui_instance_access USING btree (user_id);

CREATE INDEX comfyui_instance_scope_owner_idx ON comfyui_instance USING btree (scope, owner_user_id);

CREATE INDEX comfyui_instance_service_key_idx ON comfyui_instance USING btree (service_key);

CREATE INDEX comfyui_workflow_instance_idx ON comfyui_workflow USING btree (instance_id, scope, owner_user_id);

CREATE UNIQUE INDEX comfyui_workflow_personal_model_key ON comfyui_workflow USING btree (instance_id, owner_user_id, model_id) WHERE ((scope)::text = 'personal'::text);

CREATE UNIQUE INDEX comfyui_workflow_public_model_key ON comfyui_workflow USING btree (instance_id, model_id) WHERE ((scope)::text = 'public'::text);

CREATE INDEX comfyui_workflow_user_config_wf_idx ON comfyui_workflow_user_config USING btree (workflow_id);

CREATE UNIQUE INDEX comfyui_workflow_version_wf_ver_key ON comfyui_workflow_version USING btree (workflow_id, version_number);

CREATE INDEX idx_asset_content_update_asset ON asset_content_update USING btree (asset_id, status);

CREATE INDEX idx_asset_copy_operation_target ON asset_copy_operation USING btree (target_asset_id);

CREATE INDEX idx_asset_delete_confirmation_asset_user ON asset_delete_confirmation USING btree (asset_id, user_id, status);

CREATE INDEX idx_asset_delete_confirmation_expiry ON asset_delete_confirmation USING btree (expires_at) WHERE ((status)::text = 'pending'::text);

CREATE INDEX idx_asset_folder_owner ON asset_folder USING btree (owner_user_id) WHERE ((scope)::text = 'personal'::text);

CREATE INDEX idx_asset_folder_parent ON asset_folder USING btree (parent_id);

CREATE INDEX idx_asset_folder_project ON asset_folder USING btree (project_id) WHERE ((scope)::text = 'project'::text);

CREATE INDEX idx_asset_item_folder ON asset_item USING btree (folder_id);

CREATE INDEX idx_asset_item_generation_task ON asset_item USING btree (generation_task_id);

CREATE INDEX idx_asset_item_personal ON asset_item USING btree (scope, owner_user_id, status, deleted_at, updated_at DESC);

CREATE INDEX idx_asset_item_project ON asset_item USING btree (project_id, status, deleted_at, updated_at DESC);

CREATE INDEX idx_asset_item_sha256 ON asset_item USING btree (sha256) WHERE (sha256 IS NOT NULL);

CREATE INDEX idx_asset_item_shared_by ON asset_item USING btree (shared_by_user_id) WHERE (shared_by_user_id IS NOT NULL);

CREATE INDEX idx_asset_item_source_asset ON asset_item USING btree (source_asset_id);

CREATE INDEX idx_asset_item_tags ON asset_item USING gin (tags);

CREATE INDEX idx_asset_stale_object_asset ON asset_stale_object USING btree (asset_id, asset_version);

CREATE INDEX idx_asset_upload_asset ON asset_upload USING btree (asset_id);

CREATE INDEX idx_asset_upload_uploader ON asset_upload USING btree (uploader_user_id, status);

CREATE INDEX idx_asset_user_state_user ON asset_user_state USING btree (user_id);

CREATE INDEX idx_asset_workflow_reuse_asset ON asset_workflow_reuse USING btree (asset_id);

CREATE INDEX idx_composition_input_asset ON composition_input USING btree (asset_id);

CREATE INDEX idx_composition_input_asset_version ON composition_input USING btree (asset_id, asset_version);

CREATE INDEX idx_composition_input_job ON composition_input USING btree (job_id);

CREATE INDEX idx_composition_input_object_key ON composition_input USING btree (object_key);

CREATE INDEX idx_composition_job_project ON composition_job USING btree (project_id, created_at DESC);

CREATE INDEX idx_composition_job_status ON composition_job USING btree (status);

CREATE INDEX idx_creative_asset_type_owner ON creative_asset_type USING btree (owner_user_id) WHERE ((scope)::text = 'personal'::text);

CREATE INDEX idx_creative_asset_type_project ON creative_asset_type USING btree (project_id) WHERE ((scope)::text = 'project'::text);

CREATE INDEX idx_creative_profile_asset_asset ON creative_profile_asset USING btree (asset_id);

CREATE INDEX idx_creative_profile_owner ON creative_profile USING btree (owner_user_id) WHERE ((scope)::text = 'personal'::text);

CREATE INDEX idx_creative_profile_project ON creative_profile USING btree (project_id) WHERE ((scope)::text = 'project'::text);

CREATE INDEX idx_creative_profile_type ON creative_profile USING btree (type_id);

CREATE INDEX idx_curation_analysis_owner ON curation_analysis_request USING btree (created_by, scope, COALESCE(owner_user_id, (0)::bigint), COALESCE(project_id, (0)::bigint), created_at DESC);

CREATE INDEX idx_curation_analysis_pending ON curation_analysis_request USING btree (expires_at) WHERE ((status)::text = 'pending_authorization'::text);

CREATE INDEX idx_curation_decision_asset ON curation_human_decision USING btree (asset_id, profile_id);

CREATE INDEX idx_curation_decision_space ON curation_human_decision USING btree (scope, COALESCE(owner_user_id, (0)::bigint), COALESCE(project_id, (0)::bigint));

CREATE INDEX idx_curation_suggestion_analysis ON curation_suggestion USING btree (analysis_request_id);

CREATE INDEX idx_curation_suggestion_asset ON curation_suggestion USING btree (asset_id);

CREATE INDEX idx_curation_suggestion_pending ON curation_suggestion USING btree (scope, COALESCE(owner_user_id, (0)::bigint), COALESCE(project_id, (0)::bigint), created_at DESC) WHERE ((status)::text = 'pending'::text);

CREATE INDEX idx_skill_file_skill ON skill_file USING btree (skill_id);

CREATE INDEX idx_skill_item_project ON skill_item USING btree (project_id) WHERE (deleted_at IS NULL);

CREATE INDEX idx_storage_cleanup_action_retry ON storage_cleanup_action USING btree (retry_at);

CREATE INDEX idx_storage_cleanup_action_scope ON storage_cleanup_action USING btree (scope, scope_id, id);

CREATE INDEX idx_workspace_directory_path_pattern ON workspace_directory USING btree (project_id, logical_path text_pattern_ops) WHERE (deleted_at IS NULL);

CREATE INDEX idx_workspace_file_path_pattern ON workspace_file USING btree (project_id, logical_path text_pattern_ops) WHERE (deleted_at IS NULL);

CREATE INDEX idx_workspace_file_project ON workspace_file USING btree (project_id) WHERE (deleted_at IS NULL);

CREATE INDEX idx_workspace_file_revision_object ON workspace_file_revision USING btree (object_key);

CREATE INDEX media_task_recovery_idx ON media_generation_task USING btree (status, created_at) WHERE ((status)::text = ANY ((ARRAY['pending'::character varying, 'submitting'::character varying, 'running'::character varying])::text[]));

CREATE INDEX media_task_service_key_status_idx ON media_generation_task USING btree (service_key, status, created_at);

CREATE UNIQUE INDEX media_task_user_idempotency_key ON media_generation_task USING btree (user_id, idempotency_key) WHERE (idempotency_key IS NOT NULL);

CREATE INDEX media_task_user_instance_idx ON media_generation_task USING btree (user_id, comfyui_instance_id, created_at DESC);

CREATE INDEX media_task_user_project_idx ON media_generation_task USING btree (user_id, project_id, created_at DESC);

CREATE INDEX media_task_user_service_key_idx ON media_generation_task USING btree (user_id, service_key, created_at DESC);

CREATE INDEX sys_user_session_user_id_idx ON sys_user_session USING btree (user_id);

CREATE UNIQUE INDEX sys_user_username_lower_key ON sys_user USING btree (lower((username)::text));

CREATE UNIQUE INDEX uq_asset_content_update_idempotency ON asset_content_update USING btree (uploader_user_id, idempotency_key) WHERE (idempotency_key IS NOT NULL);

CREATE UNIQUE INDEX uq_asset_copy_operation_user_key ON asset_copy_operation USING btree (user_id, idempotency_key);

CREATE UNIQUE INDEX uq_asset_folder_sibling_name ON asset_folder USING btree (scope, COALESCE(owner_user_id, (0)::bigint), COALESCE(project_id, (0)::bigint), COALESCE(parent_id, ''::character varying), lower((name)::text));

CREATE UNIQUE INDEX uq_asset_item_generation_output ON asset_item USING btree (generation_task_id, generation_output_index) WHERE ((generation_task_id IS NOT NULL) AND (generation_output_index IS NOT NULL));

CREATE UNIQUE INDEX uq_asset_upload_idempotency ON asset_upload USING btree (uploader_user_id, idempotency_key) WHERE (idempotency_key IS NOT NULL);

CREATE UNIQUE INDEX uq_creative_asset_type_key ON creative_asset_type USING btree (scope, COALESCE(owner_user_id, (0)::bigint), COALESCE(project_id, (0)::bigint), type_key);

CREATE UNIQUE INDEX uq_creative_asset_type_name ON creative_asset_type USING btree (scope, COALESCE(owner_user_id, (0)::bigint), COALESCE(project_id, (0)::bigint), lower((name)::text));

CREATE UNIQUE INDEX uq_creative_profile_name ON creative_profile USING btree (scope, COALESCE(owner_user_id, (0)::bigint), COALESCE(project_id, (0)::bigint), lower((name)::text));

CREATE UNIQUE INDEX uq_curation_analysis_idem ON curation_analysis_request USING btree (created_by, idempotency_key) WHERE (idempotency_key IS NOT NULL);

CREATE UNIQUE INDEX uq_curation_suggestion_asset_dedupe ON curation_suggestion USING btree (asset_id, dedupe_key);

CREATE UNIQUE INDEX uq_skill_item_personal ON skill_item USING btree (owner_user_id, skill_name) WHERE (((scope)::text = 'personal'::text) AND (deleted_at IS NULL));

CREATE UNIQUE INDEX uq_skill_item_project ON skill_item USING btree (project_id, skill_name) WHERE (((scope)::text = 'project'::text) AND (deleted_at IS NULL));

CREATE UNIQUE INDEX uq_workspace_directory_active_path ON workspace_directory USING btree (project_id, logical_path) WHERE (deleted_at IS NULL);

CREATE UNIQUE INDEX uq_workspace_file_active_path ON workspace_file USING btree (project_id, logical_path) WHERE (deleted_at IS NULL);

CREATE INDEX workspace_project_member_user_id_idx ON workspace_project_member USING btree (user_id);

ALTER TABLE ONLY agent_memory
    ADD CONSTRAINT agent_memory_project_id_fkey FOREIGN KEY (project_id) REFERENCES workspace_project(id) ON DELETE CASCADE;

ALTER TABLE ONLY agent_memory
    ADD CONSTRAINT agent_memory_user_id_fkey FOREIGN KEY (user_id) REFERENCES sys_user(id) ON DELETE CASCADE;

ALTER TABLE ONLY agent_message
    ADD CONSTRAINT agent_message_project_id_fkey FOREIGN KEY (project_id) REFERENCES workspace_project(id) ON DELETE CASCADE;

ALTER TABLE ONLY agent_message
    ADD CONSTRAINT agent_message_session_id_fkey FOREIGN KEY (session_id) REFERENCES agent_session(id) ON DELETE CASCADE;

ALTER TABLE ONLY agent_message
    ADD CONSTRAINT agent_message_user_id_fkey FOREIGN KEY (user_id) REFERENCES sys_user(id) ON DELETE CASCADE;

ALTER TABLE ONLY agent_session
    ADD CONSTRAINT agent_session_parent_session_id_fkey FOREIGN KEY (parent_session_id) REFERENCES agent_session(id) ON DELETE SET NULL;

ALTER TABLE ONLY agent_session
    ADD CONSTRAINT agent_session_project_id_fkey FOREIGN KEY (project_id) REFERENCES workspace_project(id) ON DELETE CASCADE;

ALTER TABLE ONLY agent_session
    ADD CONSTRAINT agent_session_user_id_fkey FOREIGN KEY (user_id) REFERENCES sys_user(id) ON DELETE CASCADE;

ALTER TABLE ONLY asset_content_update
    ADD CONSTRAINT asset_content_update_asset_id_fkey FOREIGN KEY (asset_id) REFERENCES asset_item(id) ON DELETE CASCADE;

ALTER TABLE ONLY asset_content_update
    ADD CONSTRAINT asset_content_update_uploader_user_id_fkey FOREIGN KEY (uploader_user_id) REFERENCES sys_user(id) ON DELETE CASCADE;

ALTER TABLE ONLY asset_copy_operation
    ADD CONSTRAINT asset_copy_operation_target_project_id_fkey FOREIGN KEY (target_project_id) REFERENCES workspace_project(id) ON DELETE CASCADE;

ALTER TABLE ONLY asset_copy_operation
    ADD CONSTRAINT asset_copy_operation_user_id_fkey FOREIGN KEY (user_id) REFERENCES sys_user(id) ON DELETE CASCADE;

ALTER TABLE ONLY asset_delete_confirmation
    ADD CONSTRAINT asset_delete_confirmation_asset_id_fkey FOREIGN KEY (asset_id) REFERENCES asset_item(id) ON DELETE CASCADE;

ALTER TABLE ONLY asset_folder
    ADD CONSTRAINT asset_folder_owner_user_id_fkey FOREIGN KEY (owner_user_id) REFERENCES sys_user(id) ON DELETE CASCADE;

ALTER TABLE ONLY asset_folder
    ADD CONSTRAINT asset_folder_parent_id_fkey FOREIGN KEY (parent_id) REFERENCES asset_folder(id);

ALTER TABLE ONLY asset_folder
    ADD CONSTRAINT asset_folder_project_id_fkey FOREIGN KEY (project_id) REFERENCES workspace_project(id) ON DELETE CASCADE;

ALTER TABLE ONLY asset_item
    ADD CONSTRAINT asset_item_folder_id_fkey FOREIGN KEY (folder_id) REFERENCES asset_folder(id) ON DELETE SET NULL;

ALTER TABLE ONLY asset_item
    ADD CONSTRAINT asset_item_owner_user_id_fkey FOREIGN KEY (owner_user_id) REFERENCES sys_user(id) ON DELETE CASCADE;

ALTER TABLE ONLY asset_item
    ADD CONSTRAINT asset_item_project_id_fkey FOREIGN KEY (project_id) REFERENCES workspace_project(id) ON DELETE CASCADE;

ALTER TABLE ONLY asset_item
    ADD CONSTRAINT asset_item_shared_by_user_id_fkey FOREIGN KEY (shared_by_user_id) REFERENCES sys_user(id) ON DELETE SET NULL;

ALTER TABLE ONLY asset_upload
    ADD CONSTRAINT asset_upload_asset_id_fkey FOREIGN KEY (asset_id) REFERENCES asset_item(id) ON DELETE CASCADE;

ALTER TABLE ONLY asset_user_state
    ADD CONSTRAINT asset_user_state_asset_id_fkey FOREIGN KEY (asset_id) REFERENCES asset_item(id) ON DELETE CASCADE;

ALTER TABLE ONLY asset_user_state
    ADD CONSTRAINT asset_user_state_user_id_fkey FOREIGN KEY (user_id) REFERENCES sys_user(id) ON DELETE CASCADE;

ALTER TABLE ONLY comfyui_authorized_endpoint
    ADD CONSTRAINT comfyui_authorized_endpoint_created_by_fkey FOREIGN KEY (created_by) REFERENCES sys_user(id) ON DELETE SET NULL;

ALTER TABLE ONLY comfyui_instance_access
    ADD CONSTRAINT comfyui_instance_access_granted_by_fkey FOREIGN KEY (granted_by) REFERENCES sys_user(id) ON DELETE SET NULL;

ALTER TABLE ONLY comfyui_instance_access
    ADD CONSTRAINT comfyui_instance_access_instance_id_fkey FOREIGN KEY (instance_id) REFERENCES comfyui_instance(id) ON DELETE CASCADE;

ALTER TABLE ONLY comfyui_instance_access
    ADD CONSTRAINT comfyui_instance_access_user_id_fkey FOREIGN KEY (user_id) REFERENCES sys_user(id) ON DELETE CASCADE;

ALTER TABLE ONLY comfyui_instance
    ADD CONSTRAINT comfyui_instance_created_by_fkey FOREIGN KEY (created_by) REFERENCES sys_user(id) ON DELETE SET NULL;

ALTER TABLE ONLY comfyui_instance
    ADD CONSTRAINT comfyui_instance_owner_user_id_fkey FOREIGN KEY (owner_user_id) REFERENCES sys_user(id) ON DELETE CASCADE;

ALTER TABLE ONLY comfyui_workflow
    ADD CONSTRAINT comfyui_workflow_created_by_fkey FOREIGN KEY (created_by) REFERENCES sys_user(id) ON DELETE SET NULL;

ALTER TABLE ONLY comfyui_workflow
    ADD CONSTRAINT comfyui_workflow_instance_id_fkey FOREIGN KEY (instance_id) REFERENCES comfyui_instance(id) ON DELETE CASCADE;

ALTER TABLE ONLY comfyui_workflow
    ADD CONSTRAINT comfyui_workflow_owner_user_id_fkey FOREIGN KEY (owner_user_id) REFERENCES sys_user(id) ON DELETE CASCADE;

ALTER TABLE ONLY comfyui_workflow_user_config
    ADD CONSTRAINT comfyui_workflow_user_config_user_id_fkey FOREIGN KEY (user_id) REFERENCES sys_user(id) ON DELETE CASCADE;

ALTER TABLE ONLY comfyui_workflow_user_config
    ADD CONSTRAINT comfyui_workflow_user_config_workflow_id_fkey FOREIGN KEY (workflow_id) REFERENCES comfyui_workflow(id) ON DELETE CASCADE;

ALTER TABLE ONLY comfyui_workflow_version
    ADD CONSTRAINT comfyui_workflow_version_published_by_fkey FOREIGN KEY (published_by) REFERENCES sys_user(id) ON DELETE SET NULL;

ALTER TABLE ONLY comfyui_workflow_version
    ADD CONSTRAINT comfyui_workflow_version_workflow_id_fkey FOREIGN KEY (workflow_id) REFERENCES comfyui_workflow(id) ON DELETE CASCADE;

ALTER TABLE ONLY composition_input
    ADD CONSTRAINT composition_input_job_id_fkey FOREIGN KEY (job_id) REFERENCES composition_job(id) ON DELETE CASCADE;

ALTER TABLE ONLY creative_asset_type
    ADD CONSTRAINT creative_asset_type_owner_user_id_fkey FOREIGN KEY (owner_user_id) REFERENCES sys_user(id) ON DELETE CASCADE;

ALTER TABLE ONLY creative_asset_type
    ADD CONSTRAINT creative_asset_type_project_id_fkey FOREIGN KEY (project_id) REFERENCES workspace_project(id) ON DELETE CASCADE;

ALTER TABLE ONLY creative_profile_asset
    ADD CONSTRAINT creative_profile_asset_asset_id_fkey FOREIGN KEY (asset_id) REFERENCES asset_item(id) ON DELETE CASCADE;

ALTER TABLE ONLY creative_profile_asset
    ADD CONSTRAINT creative_profile_asset_profile_id_fkey FOREIGN KEY (profile_id) REFERENCES creative_profile(id) ON DELETE CASCADE;

ALTER TABLE ONLY creative_profile
    ADD CONSTRAINT creative_profile_owner_user_id_fkey FOREIGN KEY (owner_user_id) REFERENCES sys_user(id) ON DELETE CASCADE;

ALTER TABLE ONLY creative_profile
    ADD CONSTRAINT creative_profile_project_id_fkey FOREIGN KEY (project_id) REFERENCES workspace_project(id) ON DELETE CASCADE;

ALTER TABLE ONLY creative_profile
    ADD CONSTRAINT creative_profile_type_id_fkey FOREIGN KEY (type_id) REFERENCES creative_asset_type(id) ON DELETE RESTRICT;

ALTER TABLE ONLY curation_human_decision
    ADD CONSTRAINT curation_human_decision_asset_id_fkey FOREIGN KEY (asset_id) REFERENCES asset_item(id) ON DELETE CASCADE;

ALTER TABLE ONLY curation_suggestion
    ADD CONSTRAINT curation_suggestion_analysis_request_id_fkey FOREIGN KEY (analysis_request_id) REFERENCES curation_analysis_request(id) ON DELETE SET NULL;

ALTER TABLE ONLY curation_suggestion
    ADD CONSTRAINT curation_suggestion_asset_id_fkey FOREIGN KEY (asset_id) REFERENCES asset_item(id) ON DELETE CASCADE;

ALTER TABLE ONLY curation_suggestion
    ADD CONSTRAINT curation_suggestion_profile_id_fkey FOREIGN KEY (profile_id) REFERENCES creative_profile(id) ON DELETE CASCADE;

ALTER TABLE ONLY curation_suggestion
    ADD CONSTRAINT curation_suggestion_resolved_profile_id_fkey FOREIGN KEY (resolved_profile_id) REFERENCES creative_profile(id) ON DELETE SET NULL;

ALTER TABLE ONLY media_generation_task
    ADD CONSTRAINT media_generation_task_project_id_fkey FOREIGN KEY (project_id) REFERENCES workspace_project(id) ON DELETE CASCADE;

ALTER TABLE ONLY media_generation_task
    ADD CONSTRAINT media_generation_task_user_id_fkey FOREIGN KEY (user_id) REFERENCES sys_user(id) ON DELETE CASCADE;

ALTER TABLE ONLY skill_file
    ADD CONSTRAINT skill_file_skill_id_fkey FOREIGN KEY (skill_id) REFERENCES skill_item(id) ON DELETE CASCADE;

ALTER TABLE ONLY skill_item
    ADD CONSTRAINT skill_item_project_id_fkey FOREIGN KEY (project_id) REFERENCES workspace_project(id) ON DELETE CASCADE;

ALTER TABLE ONLY storage_cleanup_action
    ADD CONSTRAINT storage_cleanup_action_scope_scope_id_fkey FOREIGN KEY (scope, scope_id) REFERENCES storage_cleanup_job(scope, scope_id) ON DELETE CASCADE;

ALTER TABLE ONLY sys_user_session
    ADD CONSTRAINT sys_user_session_user_id_fkey FOREIGN KEY (user_id) REFERENCES sys_user(id) ON DELETE CASCADE;

ALTER TABLE ONLY workspace_directory
    ADD CONSTRAINT workspace_directory_project_id_fkey FOREIGN KEY (project_id) REFERENCES workspace_project(id) ON DELETE CASCADE;

ALTER TABLE ONLY workspace_file
    ADD CONSTRAINT workspace_file_project_id_fkey FOREIGN KEY (project_id) REFERENCES workspace_project(id) ON DELETE CASCADE;

ALTER TABLE ONLY workspace_file_revision
    ADD CONSTRAINT workspace_file_revision_file_id_fkey FOREIGN KEY (file_id) REFERENCES workspace_file(id) ON DELETE CASCADE;

ALTER TABLE ONLY workspace_file_revision
    ADD CONSTRAINT workspace_file_revision_project_id_fkey FOREIGN KEY (project_id) REFERENCES workspace_project(id) ON DELETE CASCADE;

ALTER TABLE ONLY workspace_project_member
    ADD CONSTRAINT workspace_project_member_project_id_fkey FOREIGN KEY (project_id) REFERENCES workspace_project(id) ON DELETE CASCADE;

ALTER TABLE ONLY workspace_project_member
    ADD CONSTRAINT workspace_project_member_user_id_fkey FOREIGN KEY (user_id) REFERENCES sys_user(id) ON DELETE CASCADE;

ALTER TABLE ONLY workspace_project
    ADD CONSTRAINT workspace_project_owner_user_id_fkey FOREIGN KEY (owner_user_id) REFERENCES sys_user(id);

ALTER TABLE sys_setting ADD CONSTRAINT sys_setting_user_fk FOREIGN KEY (user_id) REFERENCES sys_user(id) ON DELETE CASCADE;

ALTER TABLE sys_personalization ADD CONSTRAINT sys_personalization_user_fk FOREIGN KEY (user_id) REFERENCES sys_user(id) ON DELETE CASCADE;

ALTER TABLE ai_language_provider ADD CONSTRAINT ai_language_provider_user_fk FOREIGN KEY (user_id) REFERENCES sys_user(id) ON DELETE CASCADE;

ALTER TABLE ai_media_provider ADD CONSTRAINT ai_media_provider_user_fk FOREIGN KEY (user_id) REFERENCES sys_user(id) ON DELETE CASCADE;

ALTER TABLE skill_meta ADD CONSTRAINT skill_meta_user_fk FOREIGN KEY (user_id) REFERENCES sys_user(id) ON DELETE CASCADE;

INSERT INTO sys_system_config (config_key, config_value, updated_at)
VALUES ('allowRegistration', 'true'::jsonb, now());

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
