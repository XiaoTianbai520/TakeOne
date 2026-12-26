import axios from "axios";
import type { AssetDeleteImpact } from "./assetDelete";
import { buildAssetQueryString } from "./assetQuery";
import type {
  CurationAnalysis,
  CurationAnalysisAuthorizePayload,
  CurationAnalysisCreatePayload,
  CurationAnalysisList,
  CurationAnalysisRejectPayload,
  CurationCorrectPayload,
  CurationModelList,
  CurationRunRequest,
  CurationRunResult,
  CurationSuggestion,
  CurationSuggestionList,
} from "./curationWorkbench";
import type {
  AbortResult,
  AssetList,
  AssetQuery,
  AssetScope,
  AssetTextContent,
  AssetUseResult,
  AssetView,
  BatchAssetsRequest,
  BatchResult,
  CompleteUploadRequest,
  CopyAssetRequest,
  CopyProjectOption,
  CreativeAssetTypeList,
  CreativeAssetTypeView,
  CreativeFieldDefinition,
  CreativeProfileList,
  CreativeProfilePayload,
  CreativeProfileRefList,
  CreativeProfileValues,
  CreativeProfileView,
  CreativeTypePayload,
  CreateFolderRequest,
  CreateUploadRequest,
  FolderList,
  FolderTree,
  FolderView,
  IssuePartsResponse,
  SaveGeneratedAssetRequest,
  TagList,
  UpdateAssetRequest,
  UpdateAssetContentRequest,
  UpdateFolderRequest,
  UpdateFromSourceRequest,
  UploadSessionView,
  WorkflowReuseResult,
} from "./types";
import type { UploadApi } from "./uploadManager";
import type { ContentUpdateApi } from "./assetContentUpdate";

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

// ------------------------------------------------------------------ 创作资产档案（#30）

export async function listCreativeTypes(
  scope: AssetScope,
  projectId?: number | null,
  signal?: AbortSignal,
): Promise<CreativeAssetTypeList> {
  const { data } = await axios.get<ApiEnvelope<CreativeAssetTypeList>>(`${BASE}/creative-asset-types`, {
    params: scopeParams(scope, projectId),
    signal,
  });
  return unwrap(data);
}

export async function createCreativeType(payload: CreativeTypePayload): Promise<CreativeAssetTypeView> {
  const { data } = await axios.post<ApiEnvelope<CreativeAssetTypeView>>(`${BASE}/creative-asset-types`, payload);
  return unwrap(data);
}

export async function updateCreativeType(
  id: string,
  expectedVersion: number,
  name: string,
  fields: CreativeFieldDefinition[],
): Promise<CreativeAssetTypeView> {
  const { data } = await axios.patch<ApiEnvelope<CreativeAssetTypeView>>(
    `${BASE}/creative-asset-types/${encodeURIComponent(id)}`,
    { expectedVersion, name, fields },
  );
  return unwrap(data);
}

export async function deleteCreativeType(id: string): Promise<void> {
  const { data } = await axios.delete<ApiEnvelope<Record<string, unknown>>>(
    `${BASE}/creative-asset-types/${encodeURIComponent(id)}`,
  );
  unwrap(data);
}

export async function listCreativeProfiles(
  scope: AssetScope,
  projectId?: number | null,
  signal?: AbortSignal,
): Promise<CreativeProfileList> {
  const { data } = await axios.get<ApiEnvelope<CreativeProfileList>>(`${BASE}/creative-profiles`, {
    params: scopeParams(scope, projectId),
    signal,
  });
  return unwrap(data);
}

export async function createCreativeProfile(payload: CreativeProfilePayload): Promise<CreativeProfileView> {
  const { data } = await axios.post<ApiEnvelope<CreativeProfileView>>(`${BASE}/creative-profiles`, payload);
  return unwrap(data);
}

export async function updateCreativeProfile(
  id: string,
  expectedVersion: number,
  name: string,
  values: CreativeProfileValues,
): Promise<CreativeProfileView> {
  const { data } = await axios.patch<ApiEnvelope<CreativeProfileView>>(
    `${BASE}/creative-profiles/${encodeURIComponent(id)}`,
    { expectedVersion, name, values },
  );
  return unwrap(data);
}

export async function deleteCreativeProfile(id: string): Promise<void> {
  const { data } = await axios.delete<ApiEnvelope<Record<string, unknown>>>(
    `${BASE}/creative-profiles/${encodeURIComponent(id)}`,
  );
  unwrap(data);
}

export async function linkCreativeProfileAsset(profileId: string, assetId: string): Promise<void> {
  const { data } = await axios.post<ApiEnvelope<Record<string, unknown>>>(
    `${BASE}/creative-profiles/${encodeURIComponent(profileId)}/assets`,
    { assetId },
  );
  unwrap(data);
}

export async function unlinkCreativeProfileAsset(profileId: string, assetId: string): Promise<void> {
  const { data } = await axios.delete<ApiEnvelope<Record<string, unknown>>>(
    `${BASE}/creative-profiles/${encodeURIComponent(profileId)}/assets/${encodeURIComponent(assetId)}`,
  );
  unwrap(data);
}

export async function listAssetCreativeProfiles(
  assetId: string,
  signal?: AbortSignal,
): Promise<CreativeProfileRefList> {
  const { data } = await axios.get<ApiEnvelope<CreativeProfileRefList>>(
    `${BASE}/assets/${encodeURIComponent(assetId)}/creative-profiles`,
    { signal },
  );
  return unwrap(data);
}

export async function getAsset(id: string, signal?: AbortSignal): Promise<AssetView> {
  const { data } = await axios.get<ApiEnvelope<AssetView>>(`${BASE}/assets/${encodeURIComponent(id)}`, { signal });
  return unwrap(data);
}

/**
 * #24 记录一次真实“使用”（打开预览/详情等）。服务端只刷新 last_used_at，不改版本与 updated_at；
 * 列表、缩略图、预览图等读取不会触发。记录失败不应阻断界面操作，调用方按 fire-and-forget 处理。
 */
export async function markAssetUsed(id: string): Promise<AssetUseResult> {
  const { data } = await axios.post<ApiEnvelope<AssetUseResult>>(
    `${BASE}/assets/${encodeURIComponent(id)}/use`,
  );
  return unwrap(data);
}

/** 按上游工作流快照新建（或幂等复用）一个可编辑工作流副本；权限与输入可用性由服务端判定。 */
export async function reuseAssetWorkflow(id: string, idempotencyKey: string): Promise<WorkflowReuseResult> {
  const { data } = await axios.post<ApiEnvelope<WorkflowReuseResult>>(
    `${BASE}/assets/${encodeURIComponent(id)}/workflow/reuse`,
    { idempotencyKey },
    { headers: { "Idempotency-Key": idempotencyKey } },
  );
  return unwrap(data);
}

export async function updateAsset(id: string, payload: UpdateAssetRequest): Promise<AssetView> {
  const { data } = await axios.patch<ApiEnvelope<AssetView>>(
    `${BASE}/assets/${encodeURIComponent(id)}`,
    payload,
  );
  return unwrap(data);
}

/** #57 保存生成产物：保存到当前空间时原地精选，跨空间时按授权复制独立副本。 */
export async function saveGeneratedAsset(id: string, payload: SaveGeneratedAssetRequest): Promise<AssetView> {
  const { data } = await axios.post<ApiEnvelope<AssetView>>(
    `${BASE}/assets/${encodeURIComponent(id)}/save`,
    payload,
  );
  return unwrap(data);
}

/** #57 生成之后再决定保存上游工作流：按当前用户权限补存脱敏快照，已有快照幂等复用。 */
export async function saveAssetWorkflowSnapshot(id: string): Promise<AssetView> {
  const { data } = await axios.post<ApiEnvelope<AssetView>>(
    `${BASE}/assets/${encodeURIComponent(id)}/workflow/snapshot`,
    {},
  );
  return unwrap(data);
}

/** 把个人素材复制为指定项目的独立副本；服务端按素材授权与项目成员身份校验，重复调用幂等。 */
export async function copyAssetToProject(id: string, projectId: number, token: string): Promise<AssetView> {
  return copyAsset(id, { targetProjectId: projectId }, token);
}

/**
 * 删除前影响说明（#39）：返回目标、关联与引用影响，以及绑定当前用户/版本的一次性确认令牌。
 * 不删除任何内容；取消、过期或被修改后需重新获取。
 */
export async function preflightDeleteAsset(id: string): Promise<AssetDeleteImpact> {
  const { data } = await axios.post<ApiEnvelope<AssetDeleteImpact>>(
    `${BASE}/assets/${encodeURIComponent(id)}/delete-confirmation`,
  );
  return unwrap(data);
}

/** 取消删除确认：保留全部内容，令牌作废；重复取消幂等。 */
export async function cancelDeleteConfirmation(assetId: string, token: string): Promise<void> {
  const { data } = await axios.post<ApiEnvelope<Record<string, unknown>>>(
    `${BASE}/assets/${encodeURIComponent(assetId)}/delete-confirmation/${encodeURIComponent(token)}/cancel`,
  );
  unwrap(data);
}

/**
 * 删除素材（#39）：必须携带由删除预检签发的一次性确认令牌，服务端校验令牌、当前版本与阻塞项；
 * 缺少令牌的请求会被 400 DELETE_CONFIRMATION_REQUIRED 拒绝。
 */
export async function deleteAsset(id: string, expectedVersion: number, confirmationToken: string): Promise<void> {
  const { data } = await axios.delete<ApiEnvelope<Record<string, unknown>>>(`${BASE}/assets/${encodeURIComponent(id)}`, {
    params: { expectedVersion, confirm: true, confirmationToken },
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

// ------------------------------------------------------------------ 项目副本与主动更新

export interface SharePlan {
  token: string;
  sourceVersion: number;
  name: string;
  projectName: string;
  memberCount: number;
}

export async function prepareShare(id: string, targetProjectId: number | null, signal?: AbortSignal): Promise<SharePlan> {
  const operation = targetProjectId === null ? "update-from-source" : "copy";
  const { data } = await axios.post<ApiEnvelope<SharePlan>>(
    `${BASE}/assets/${encodeURIComponent(id)}/${operation}/prepare`,
    targetProjectId === null ? undefined : { targetProjectId },
    { signal },
  );
  return unwrap(data);
}

/** 仅在用户确认预检范围后调用。同一幂等键重试返回同一业务副本。 */
export async function copyAsset(id: string, payload: CopyAssetRequest, token: string): Promise<AssetView> {
  const { data } = await axios.post<ApiEnvelope<AssetView>>(`${BASE}/assets/${encodeURIComponent(id)}/copy`, { ...payload, token, confirm: true });
  return unwrap(data);
}

/** 用原件的新内容主动更新项目副本：保留目标素材 ID 与位置，旧内容在新内容就绪后才切换。 */
export async function updateAssetFromSource(id: string, payload: UpdateFromSourceRequest, token: string): Promise<AssetView> {
  const { data } = await axios.post<ApiEnvelope<AssetView>>(
    `${BASE}/assets/${encodeURIComponent(id)}/update-from-source`,
    { ...payload, token, confirm: true },
  );
  return unwrap(data);
}

// ------------------------------------------------------------------ 公开原件内容更新（#54）

/** 创建原件内容更新会话：保留原素材 ID，expectedVersion 为乐观锁版本。 */
export async function createAssetContentUpdate(
  id: string,
  payload: UpdateAssetContentRequest,
): Promise<UploadSessionView> {
  const { data } = await axios.post<ApiEnvelope<UploadSessionView>>(
    `${BASE}/assets/${encodeURIComponent(id)}/content-updates`,
    payload,
  );
  return unwrap(data);
}

/** 完成原件内容更新：服务端校验暂存内容后原子切换当前内容指针并递增版本。 */
export async function completeAssetContentUpdate(id: string, uploadId: string): Promise<AssetView> {
  const { data } = await axios.post<ApiEnvelope<AssetView>>(
    `${BASE}/assets/${encodeURIComponent(id)}/content-updates/${encodeURIComponent(uploadId)}/complete`,
  );
  return unwrap(data);
}

/** 中止未完成的内容更新会话并清理暂存；已完成会话不可中止。 */
export async function abortAssetContentUpdate(id: string, uploadId: string): Promise<AbortResult> {
  const { data } = await axios.delete<ApiEnvelope<AbortResult>>(
    `${BASE}/assets/${encodeURIComponent(id)}/content-updates/${encodeURIComponent(uploadId)}`,
  );
  return unwrap(data);
}

/** 原件内容更新服务适配器。 */
export const assetContentUpdateApi: ContentUpdateApi = {
  createContentUpdate: createAssetContentUpdate,
  completeContentUpdate: completeAssetContentUpdate,
  abortContentUpdate: abortAssetContentUpdate,
};

/** 当前用户可访问的项目列表（复制确认弹窗的目标项目来源；可写角色在 UI 层筛选）。 */
export async function listCopyProjects(signal?: AbortSignal): Promise<CopyProjectOption[]> {
  const { data } = await axios.get<ApiEnvelope<unknown>>("/api/workspaces/projects", {
    params: { scope: "all" },
    signal,
  });
  const payload = unwrap(data);
  const rows = Array.isArray(payload) ? payload : [];
  const options: CopyProjectOption[] = [];
  for (const row of rows) {
    if (!row || typeof row !== "object") continue;
    const record = row as Record<string, unknown>;
    const id = typeof record.id === "number" ? record.id : Number(record.id);
    if (!Number.isSafeInteger(id) || id <= 0) continue;
    const name = typeof record.name === "string" && record.name.trim() ? record.name.trim() : `项目 #${id}`;
    const role = typeof record.role === "string" && record.role.trim() ? record.role.trim().toLowerCase() : "owner";
    options.push({ id, name, role });
  }
  return options;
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

// ------------------------------------------------------------------ 自动整理、人工纠错与授权后模型分析（#36）

const CURATION = `${BASE}/curation`;

/** 重跑确定性规则整理（只读当前空间的素材、既有设定与生成来源，不调用模型）。 */
export async function runCuration(payload: CurationRunRequest): Promise<CurationRunResult> {
  const { data } = await axios.post<ApiEnvelope<CurationRunResult>>(`${CURATION}/run`, payload);
  return unwrap(data);
}

/** 当前空间全部待整理候选（含信息不足的字段候选与冲突候选），按素材分组展示。 */
export async function listCurationSuggestions(
  scope: AssetScope,
  projectId?: number | null,
  assetId?: string | null,
  signal?: AbortSignal,
): Promise<CurationSuggestionList> {
  const params = scopeParams(scope, projectId);
  if (assetId) params.assetId = assetId;
  const { data } = await axios.get<ApiEnvelope<CurationSuggestionList>>(`${CURATION}/suggestions`, {
    params,
    signal,
  });
  const payload = unwrap(data);
  return {
    items: Array.isArray(payload?.items) ? payload.items : [],
    total: typeof payload?.total === "number" ? payload.total : (payload?.items?.length ?? 0),
    conflictCount: typeof payload?.conflictCount === "number" ? payload.conflictCount : 0,
  };
}

export async function confirmCurationSuggestion(id: string): Promise<CurationSuggestion> {
  const { data } = await axios.post<ApiEnvelope<CurationSuggestion>>(
    `${CURATION}/suggestions/${encodeURIComponent(id)}/confirm`,
  );
  return unwrap(data);
}

export async function correctCurationSuggestion(id: string, payload: CurationCorrectPayload): Promise<CurationSuggestion> {
  const { data } = await axios.post<ApiEnvelope<CurationSuggestion>>(
    `${CURATION}/suggestions/${encodeURIComponent(id)}/correct`,
    payload,
  );
  return unwrap(data);
}

export async function skipCurationSuggestion(id: string): Promise<CurationSuggestion> {
  const { data } = await axios.post<ApiEnvelope<CurationSuggestion>>(
    `${CURATION}/suggestions/${encodeURIComponent(id)}/skip`,
  );
  return unwrap(data);
}

export async function dismissCurationSuggestion(id: string): Promise<CurationSuggestion> {
  const { data } = await axios.post<ApiEnvelope<CurationSuggestion>>(
    `${CURATION}/suggestions/${encodeURIComponent(id)}/dismiss`,
  );
  return unwrap(data);
}

/** 对单个素材全部“跳过/解除”，记为人工跳过，后续自动整理不再覆盖。 */
export async function skipCurationAsset(assetId: string): Promise<Record<string, unknown>> {
  const { data } = await axios.post<ApiEnvelope<Record<string, unknown>>>(
    `${CURATION}/assets/${encodeURIComponent(assetId)}/skip`,
  );
  return unwrap(data);
}

export async function listCurationDecisions(assetId: string): Promise<Array<Record<string, unknown>>> {
  const { data } = await axios.get<ApiEnvelope<Array<Record<string, unknown>>>>(
    `${CURATION}/assets/${encodeURIComponent(assetId)}/decisions`,
  );
  const payload = unwrap(data);
  return Array.isArray(payload) ? payload : [];
}

/** 当前创作者有权使用的模型（来自其自己的供应商/模型配置；不发起任何模型请求）。 */
export async function listCurationModels(signal?: AbortSignal): Promise<CurationModelList> {
  const { data } = await axios.get<ApiEnvelope<CurationModelList>>(`${CURATION}/models`, { signal });
  const payload = unwrap(data);
  return { items: Array.isArray(payload?.items) ? payload.items : [] };
}

/** 创建模型分析预览：只计算范围、哈希与费用估算，任务处于待授权，不调用模型。 */
export async function createCurationAnalysis(payload: CurationAnalysisCreatePayload): Promise<CurationAnalysis> {
  const { data } = await axios.post<ApiEnvelope<CurationAnalysis>>(`${CURATION}/analyses`, payload);
  return unwrap(data);
}

export async function listCurationAnalyses(
  scope: AssetScope,
  projectId?: number | null,
  limit = 20,
  signal?: AbortSignal,
): Promise<CurationAnalysisList> {
  const params: Record<string, string | number> = { ...scopeParams(scope, projectId), limit };
  const { data } = await axios.get<ApiEnvelope<CurationAnalysisList>>(`${CURATION}/analyses`, { params, signal });
  const payload = unwrap(data);
  return { items: Array.isArray(payload?.items) ? payload.items : [] };
}

export async function getCurationAnalysis(id: string, signal?: AbortSignal): Promise<CurationAnalysis> {
  const { data } = await axios.get<ApiEnvelope<CurationAnalysis>>(`${CURATION}/analyses/${encodeURIComponent(id)}`, {
    signal,
  });
  return unwrap(data);
}

/** 明确授权并执行分析：服务端再次校验 scopeHash、范围、模型与一次性授权记录。 */
export async function authorizeCurationAnalysis(
  id: string,
  payload: CurationAnalysisAuthorizePayload,
): Promise<CurationAnalysis> {
  const { data } = await axios.post<ApiEnvelope<CurationAnalysis>>(
    `${CURATION}/analyses/${encodeURIComponent(id)}/authorize`,
    payload,
  );
  return unwrap(data);
}

export async function rejectCurationAnalysis(
  id: string,
  payload: CurationAnalysisRejectPayload,
): Promise<CurationAnalysis> {
  const { data } = await axios.post<ApiEnvelope<CurationAnalysis>>(
    `${CURATION}/analyses/${encodeURIComponent(id)}/reject`,
    payload,
  );
  return unwrap(data);
}
