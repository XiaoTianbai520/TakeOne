import axios from "axios";
import { buildAssetQueryString } from "./assetQuery";
import type {
  AbortResult,
  AssetList,
  AssetQuery,
  AssetScope,
  AssetTextContent,
  AssetView,
  BatchAssetsRequest,
  BatchResult,
  CompleteUploadRequest,
  CreateFolderRequest,
  CreateUploadRequest,
  FolderList,
  FolderTree,
  FolderView,
  IssuePartsResponse,
  TagList,
  UpdateAssetRequest,
  UpdateFolderRequest,
  UploadSessionView,
} from "./types";
import type { UploadApi } from "./uploadManager";

const BASE = "/api/asset-library";

interface ApiEnvelope<T> {
  code: number;
  data?: T | null;
  message?: string | null;
}

function unwrap<T>(envelope: ApiEnvelope<T>): T {
  if (!envelope || envelope.code !== 200 || envelope.data === null || envelope.data === undefined) {
    throw new Error(envelope?.message || "请求失败");
  }
  return envelope.data;
}

function scopeParams(scope: AssetScope, projectId?: number | null): Record<string, string | number> {
  const params: Record<string, string | number> = { scope };
  if (projectId !== null && projectId !== undefined) params.projectId = projectId;
  return params;
}

// ------------------------------------------------------------------ 上传会话

export async function createUpload(payload: CreateUploadRequest): Promise<UploadSessionView> {
  const { data } = await axios.post<ApiEnvelope<UploadSessionView>>(`${BASE}/uploads`, payload);
  return unwrap(data);
}

export async function issueParts(uploadId: string, partNumbers: number[]): Promise<IssuePartsResponse> {
  const { data } = await axios.post<ApiEnvelope<IssuePartsResponse>>(
    `${BASE}/uploads/${encodeURIComponent(uploadId)}/parts`,
    { partNumbers },
  );
  return unwrap(data);
}

export async function completeUpload(uploadId: string, payload: CompleteUploadRequest): Promise<AssetView> {
  const { data } = await axios.post<ApiEnvelope<AssetView>>(
    `${BASE}/uploads/${encodeURIComponent(uploadId)}/complete`,
    payload,
  );
  return unwrap(data);
}

export async function renewUpload(uploadId: string): Promise<UploadSessionView> {
  const { data } = await axios.post<ApiEnvelope<UploadSessionView>>(
    `${BASE}/uploads/${encodeURIComponent(uploadId)}/renew`,
  );
  return unwrap(data);
}

export async function abortUpload(uploadId: string): Promise<AbortResult> {
  const { data } = await axios.post<ApiEnvelope<AbortResult>>(
    `${BASE}/uploads/${encodeURIComponent(uploadId)}/abort`,
  );
  return unwrap(data);
}

/** uploadManager 使用的默认 API 适配器。 */
export const assetUploadApi: UploadApi = {
  createUpload,
  issueParts,
  completeUpload,
  renewUpload,
  abortUpload,
};

// ------------------------------------------------------------------ 素材

export async function listAssets(query: AssetQuery, signal?: AbortSignal): Promise<AssetList> {
  const queryString = buildAssetQueryString(query);
  const url = `${BASE}/assets${queryString ? `?${queryString}` : ""}`;
  const { data } = await axios.get<ApiEnvelope<AssetList>>(url, { signal });
  return unwrap(data);
}

export async function getAsset(id: string, signal?: AbortSignal): Promise<AssetView> {
  const { data } = await axios.get<ApiEnvelope<AssetView>>(`${BASE}/assets/${encodeURIComponent(id)}`, { signal });
  return unwrap(data);
}

export async function updateAsset(id: string, payload: UpdateAssetRequest): Promise<AssetView> {
  const { data } = await axios.patch<ApiEnvelope<AssetView>>(
    `${BASE}/assets/${encodeURIComponent(id)}`,
    payload,
  );
  return unwrap(data);
}

export async function deleteAsset(id: string, expectedVersion: number): Promise<void> {
  const { data } = await axios.delete<ApiEnvelope<Record<string, unknown>>>(`${BASE}/assets/${encodeURIComponent(id)}`, {
    params: { expectedVersion, confirm: true },
  });
  unwrap(data);
}

export async function readAssetText(id: string, maxBytes?: number, signal?: AbortSignal): Promise<AssetTextContent> {
  const { data } = await axios.get<ApiEnvelope<AssetTextContent>>(`${BASE}/assets/${encodeURIComponent(id)}/text`, {
    params: maxBytes ? { maxBytes } : undefined,
    signal,
  });
  return unwrap(data);
}

/**
 * 批量管理（#24）：一次提交多条素材，返回逐项结果。
 * 单项失败不影响其余项；跨库/无权限的 ID 由服务端逐项拒绝（404 SCOPE_MISMATCH 等）。
 */
export async function batchAssets(payload: BatchAssetsRequest): Promise<BatchResult> {
  const { data } = await axios.post<ApiEnvelope<BatchResult>>(`${BASE}/assets/batch`, payload);
  return unwrap(data);
}

/** 同源中转地址：302 到短期预签名 URL（inline 或 attachment）。 */
export function assetContentUrl(id: string, download = false): string {
  return `${BASE}/assets/${encodeURIComponent(id)}/content${download ? "?download=1" : ""}`;
}

/** 原始文件字节（服务端按当前作用域鉴权后流式返回）；供拖入画布时按素材 ID 读取内容。 */
export function assetRawUrl(id: string): string {
  return `${BASE}/assets/${encodeURIComponent(id)}/raw`;
}

export function assetThumbnailUrl(id: string): string {
  return `${BASE}/assets/${encodeURIComponent(id)}/thumbnail`;
}

export function assetPreviewUrl(id: string): string {
  return `${BASE}/assets/${encodeURIComponent(id)}/preview`;
}

/** 图片列表/预览优先使用服务端缩略图，其次预览图，最后原件。 */
export function assetImageUrl(asset: AssetView, variant: "thumbnail" | "preview" | "content" = "thumbnail"): string {
  if (variant === "thumbnail" && asset.hasThumbnail) return assetThumbnailUrl(asset.id);
  if (variant !== "content" && asset.hasPreview) return assetPreviewUrl(asset.id);
  return assetContentUrl(asset.id);
}

// ------------------------------------------------------------------ 文件夹与标签

export async function listFolders(scope: AssetScope, projectId?: number | null): Promise<FolderList> {
  const { data } = await axios.get<ApiEnvelope<FolderList>>(`${BASE}/folders`, {
    params: scopeParams(scope, projectId),
  });
  return unwrap(data);
}

export async function getFolderTree(scope: AssetScope, projectId?: number | null): Promise<FolderTree> {
  const { data } = await axios.get<ApiEnvelope<FolderTree>>(`${BASE}/folders/tree`, {
    params: scopeParams(scope, projectId),
  });
  return unwrap(data);
}

export async function createFolder(payload: CreateFolderRequest): Promise<FolderView> {
  const { data } = await axios.post<ApiEnvelope<FolderView>>(`${BASE}/folders`, payload);
  return unwrap(data);
}

export async function updateFolder(id: string, payload: UpdateFolderRequest): Promise<FolderView> {
  const { data } = await axios.patch<ApiEnvelope<FolderView>>(`${BASE}/folders/${encodeURIComponent(id)}`, payload);
  return unwrap(data);
}

export async function deleteFolder(id: string): Promise<void> {
  const { data } = await axios.delete<ApiEnvelope<Record<string, unknown>>>(`${BASE}/folders/${encodeURIComponent(id)}`);
  unwrap(data);
}

export async function listTags(scope: AssetScope, projectId?: number | null): Promise<TagList> {
  const { data } = await axios.get<ApiEnvelope<TagList>>(`${BASE}/tags`, {
    params: scopeParams(scope, projectId),
  });
  return unwrap(data);
}
