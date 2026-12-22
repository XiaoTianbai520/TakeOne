/** 素材库 REST 模型（与后端 com.toonflow.server.service.asset.AssetDtos 对齐）。 */

export type AssetScope = "personal" | "project";
export type AssetMediaType = "image" | "video" | "audio" | "text";
export type AssetLibraryView = "library" | "artifacts" | "favorites" | "recent";
export type AssetSort =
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
}

export interface AssetQuery {
  scope: AssetScope;
  projectId?: number | null;
  /** "all" 或缺省=全部；"root"=根目录；其他为文件夹 UUID。 */
  folderId?: string | null;
  view?: AssetLibraryView;
  mediaTypes?: AssetMediaType[];
  tags?: string[];
  q?: string;
  sort?: AssetSort;
  cursor?: string | null;
  page?: number | null;
  size?: number;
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

export interface BatchPayload {
  /** move：目标文件夹 UUID；"root" / 空串 / null 表示根目录。 */
  folderId?: string | null;
  /** addTags / removeTags：归一化后的非空标签数组。 */
  tags?: string[];
  /** delete：必须显式为 true。 */
  confirm?: boolean;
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

/** 可接收副本的候选项目（来自工作区项目列表，仅保留可写角色在 UI 层筛选）。 */
export interface CopyProjectOption {
  id: number;
  name: string;
  role: string;
}
