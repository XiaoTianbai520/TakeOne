/** 素材库 REST 模型（与后端 com.toonflow.server.service.asset.AssetDtos 对齐）。 */

export type AssetScope = "personal" | "project";
export type AssetMediaType = "image" | "video" | "audio" | "text";
export type AssetLibraryView = "library" | "artifacts" | "favorites" | "recent";
export type AssetSort =
  /** #24 “最近使用”：last_used_at DESC NULLS LAST, updated_at DESC, id ASC。 */
  | "recent"
  | "updated_desc"
  | "updated_asc"
  | "created_desc"
  | "created_asc"
  | "name_asc"
  | "name_desc"
  | "size_desc"
  | "size_asc";

export interface AssetCapabilities {
  canEdit: boolean;
  canDelete: boolean;
  canCurate: boolean;
  canCopyToProject: boolean;
  /** 项目中的副本：当前用户可读原件且可写目标项目。 */
  canUpdateFromSource: boolean;
}

/** 上游工作流版本元数据（快照内仅保存标识与模型信息，不含他人私有内容）。 */
export interface WorkflowMeta {
  workflowId?: string;
  versionId?: string;
  versionNumber?: number;
  modelId?: string;
  providerId?: string;
  [key: string]: unknown;
}

export interface WorkflowNodeView {
  id: string;
  classType?: string;
  title?: string;
  inputs?: Record<string, unknown>;
}

export interface WorkflowLinkView {
  fromNode: string;
  fromOutput: number;
  toNode: string;
  toInput: string;
}

export interface WorkflowReference {
  kind: string;
  id?: string;
  workflowId?: string;
  path?: string;
  mediaKind?: string;
  mimeType?: string;
  status?: string;
  code?: string;
  versionNumber?: number;
  modelId?: string;
  [key: string]: unknown;
}

export interface WorkflowRedaction {
  path: string;
  reason: string;
}

/** `GET /assets/{id}` 的上游工作流检查结果（仅当 hasWorkflow=true 时有意义）。 */
export interface WorkflowInspection {
  status: string;
  code?: string;
  saveStatus?: string;
  canReuse: boolean;
  message?: string;
  workflow?: WorkflowMeta | null;
  definition?: Record<string, unknown>;
  nodes?: WorkflowNodeView[];
  links?: WorkflowLinkView[];
  params?: Record<string, unknown>;
  redactions?: WorkflowRedaction[];
  references?: WorkflowReference[];
  issues?: string[];
}

export interface WorkflowReuseResult {
  created: boolean;
  reused: boolean;
  sourceAssetId: string;
  workflow: WorkflowMeta | null;
}

export interface AssetView {
  id: string;
  scope: AssetScope | string;
  ownerUserId: number;
  projectId: number | null;
  origin: string;
  mediaType: AssetMediaType | string;
  name: string;
  mimeType: string;
  sizeBytes: number;
  width: number | null;
  height: number | null;
  durationMs: number | null;
  folderId: string | null;
  tags: string[];
  favorite: boolean;
  curated: boolean;
  version: number;
  createdAt: string;
  updatedAt: string;
  /** 最近一次真实使用（打开预览、读取内容/文本、复制/复用、合成取用、助手读取）的时间（ISO 8601）；从未使用为 null/缺省。 */
  lastUsedAt?: string | null;
  sha256: string | null;
  hasThumbnail: boolean;
  hasPreview: boolean;
  sourceAssetId: string | null;
  sourceVersion: number | null;
  sourceProjectId: number | null;
  /** 来源素材所在作用域（personal | project）；非副本为 null。 */
  sourceScope?: AssetScope | string | null;
  /** 共享者用户 id 与显示名（仅副本有值）。 */
  sharedByUserId?: number | null;
  sharedByName?: string | null;
  /** 共享时间（ISO 8601）。 */
  sharedAt?: string | null;
  status?: string;
  generationTaskId: string | null;
  generationMeta: unknown;
  hasWorkflow: boolean;
  /** 仅详情接口返回；未保存上游快照的素材为 null/缺省。 */
  workflow?: WorkflowInspection | null;
  contentPath: string;
  thumbnailPath: string | null;
  previewPath: string | null;
  capabilities: AssetCapabilities;
}

export interface AssetList {
  items: AssetView[];
  total: number;
  nextCursor: string | null;
  page: number | null;
  size: number;
}

/** 真实使用事件结果（POST /api/asset-library/assets/{id}/use）。 */
export interface AssetUseResult {
  id: string;
  lastUsedAt: string;
}

export interface CreateUploadRequest {
  scope: AssetScope;
  projectId?: number;
  folderId?: string;
  fileName: string;
  mimeType: string;
  sizeBytes: number;
  idempotencyKey?: string;
}

export interface UploadSessionView {
  uploadId: string;
  assetId: string;
  mode: "single" | "multipart" | string;
  method: string;
  uploadUrl: string | null;
  headers: Record<string, string>;
  partSize: number | null;
  partCount: number | null;
  expiresAt: string;
  sessionExpiresAt: string;
  status: string;
}

export interface PartUrlView {
  partNumber: number;
  url: string;
  expiresAt: string;
}

export interface IssuePartsResponse {
  parts: PartUrlView[];
}

export interface CompletePart {
  partNumber: number;
  etag: string;
}

export interface CompleteUploadRequest {
  parts?: CompletePart[];
}

export interface AbortResult {
  uploadId: string;
  status: string;
}

export interface UpdateAssetRequest {
  expectedVersion: number;
  name?: string;
  /** null / "root" / "" 表示移动到根目录。 */
  folderId?: string | null;
  tags?: string[];
  favorite?: boolean;
  curated?: boolean;
  preserveWorkflow?: boolean;
}

/** #57 节点保存生成产物：同空间原地精选，跨空间按授权复制；preserveWorkflow 仅显式 true 才保留上游快照。 */
export interface SaveGeneratedAssetRequest {
  scope: AssetScope;
  projectId?: number | null;
  name?: string;
  folderId?: string | null;
  preserveWorkflow?: boolean;
  expectedVersion?: number | null;
  idempotencyKey?: string | null;
}

export interface AssetQuery {
  scope: AssetScope;
  projectId?: number | null;
  /** "all" 或缺省=全部；"root"=根目录；其他为文件夹 UUID。 */
  folderId?: string | null;
  view?: AssetLibraryView;
  mediaTypes?: AssetMediaType[];
  tags?: string[];
  /** 创作资产档案分组过滤；仅返回该档案已关联的授权素材。 */
  profileId?: string;
  q?: string;
  sort?: AssetSort;
  cursor?: string | null;
  page?: number | null;
  size?: number;
}

// ------------------------------------------------------------------ 创作资产档案（#30）

export type CreativeFieldType = "text" | "textarea" | "number" | "select" | "multiSelect" | "date" | "boolean";

export interface CreativeFieldDefinition {
  key: string;
  label: string;
  type: CreativeFieldType;
  required: boolean;
  options: string[] | null;
}

export interface CreativeTypeCapabilities {
  canEdit: boolean;
  canDelete: boolean;
  canAssign: boolean;
}

export interface CreativeAssetTypeView {
  id: string;
  scope: AssetScope | string;
  ownerUserId: number | null;
  projectId: number | null;
  key: string;
  name: string;
  preset: boolean;
  fields: CreativeFieldDefinition[];
  version: number;
  createdAt: string;
  updatedAt: string;
  capabilities: CreativeTypeCapabilities;
}

export interface CreativeAssetTypeList {
  items: CreativeAssetTypeView[];
}

export interface CreativeProfileCapabilities {
  canEdit: boolean;
  canDelete: boolean;
  canAssign: boolean;
}

export type CreativeProfileValues = Record<string, unknown>;

export interface CreativeProfileView {
  id: string;
  typeId: string;
  typeKey: string;
  typeName: string;
  scope: AssetScope | string;
  ownerUserId: number | null;
  projectId: number | null;
  name: string;
  fields: CreativeFieldDefinition[];
  values: CreativeProfileValues;
  assetCount: number;
  version: number;
  createdAt: string;
  updatedAt: string;
  capabilities: CreativeProfileCapabilities;
}

export interface CreativeProfileList {
  items: CreativeProfileView[];
  total: number;
  linkedAssetCount: number;
}

export interface CreativeProfileRefList {
  items: CreativeProfileView[];
}

export interface CreativeTypePayload {
  scope: AssetScope;
  projectId?: number;
  name: string;
  fields: CreativeFieldDefinition[];
}

export interface CreativeProfilePayload {
  scope: AssetScope;
  projectId?: number;
  typeId: string;
  name: string;
  values: CreativeProfileValues;
}

export interface FolderView {
  id: string;
  scope: AssetScope | string;
  ownerUserId: number;
  projectId: number | null;
  parentId: string | null;
  name: string;
  assetCount: number;
  createdAt: string;
  updatedAt: string;
}

export interface FolderNode extends FolderView {
  children: FolderNode[];
}

export interface FolderList {
  items: FolderView[];
}

export interface FolderTree {
  items: FolderNode[];
}

export interface CreateFolderRequest {
  scope: AssetScope;
  projectId?: number;
  parentId?: string | null;
  name: string;
}

export interface UpdateFolderRequest {
  name?: string;
  parentId?: string | null;
}

export interface TagCount {
  name: string;
  count: number;
}

export interface TagList {
  items: TagCount[];
}

export interface AssetTextContent {
  assetId: string;
  name: string;
  mimeType: string;
  encoding: string;
  text: string;
  returnedBytes: number;
  totalBytes: number;
  truncated: boolean;
}

// ------------------------------------------------------------------ 批量管理（#24）

export type AssetBatchAction = "favorite" | "unfavorite" | "move" | "addTags" | "removeTags" | "delete";

/** #39 批量删除的逐项确认：令牌由对应素材的删除预检签发（一次性、短期、绑定用户/素材/版本）。 */
export interface BatchDeleteItem {
  id: string;
  expectedVersion: number;
  confirmationToken: string;
}

export interface BatchPayload {
  /** move：目标文件夹 UUID；"root" / 空串 / null 表示根目录。 */
  folderId?: string | null;
  /** addTags / removeTags：归一化后的非空标签数组。 */
  tags?: string[];
  /** delete：必须显式为 true。 */
  confirm?: boolean;
  /** delete：与 assetIds 一一对应的逐项确认令牌；缺任一项时服务端拒绝该项，不存在无令牌旁路。 */
  items?: BatchDeleteItem[];
}

export interface BatchAssetsRequest {
  action: AssetBatchAction;
  scope: AssetScope;
  projectId?: number;
  assetIds: string[];
  payload?: BatchPayload;
}

export interface BatchError {
  status: number;
  code: string;
  message: string;
}

export interface BatchItemResult {
  id: string;
  ok: boolean;
  error?: BatchError;
  asset?: AssetView | null;
}

export interface BatchResult {
  results: BatchItemResult[];
  total: number;
  succeeded: number;
  failed: number;
}

// ------------------------------------------------------------------ 复制与主动更新（#26）

/** 复制个人/项目素材到目标项目；idempotencyKey 标识同一次复制操作，重试须复用。 */
export interface CopyAssetRequest {
  targetProjectId: number;
  idempotencyKey?: string;
}

/** 用原件的新内容主动更新项目副本；expectedVersion 为副本乐观锁版本。 */
export interface UpdateFromSourceRequest {
  expectedVersion: number;
  sourceVersion?: number | null;
  idempotencyKey?: string;
}

/**
 * #54 公开原件内容更新：expectedVersion 为原件当前版本（版本 + 1 后保留原素材 ID）；
 * fileName/mimeType/sizeBytes 必须与原件的媒体类型、扩展名一致。
 */
export interface UpdateAssetContentRequest {
  expectedVersion: number;
  fileName: string;
  mimeType: string;
  sizeBytes: number;
  idempotencyKey?: string;
}

/** 可接收副本的候选项目（来自工作区项目列表，仅保留可写角色在 UI 层筛选）。 */
export interface CopyProjectOption {
  id: number;
  name: string;
  role: string;
}
