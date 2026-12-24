/**
 * 删除确认与引用保护（#39）的纯逻辑模块。
 *
 * 服务端在删除前返回影响说明（目标、关联、引用影响与阻塞项）并签发一次性短时效令牌；
 * 本模块只负责把该影响说明整理成界面/测试可断言的稳定文案、判断能否确认，
 * 以及对删除失败做分类（版本冲突、令牌失效、进行中阻塞、素材已不存在）。
 * 不发起任何请求，也不持有任何状态。
 */
import { assetErrorCode, assetErrorStatus, describeAssetError } from "./assetErrors";

export interface AssetDeleteTarget {
  id: string;
  name: string;
  mediaType: string;
  mimeType: string;
  scope: string;
  projectId: number | null;
  folderId: string | null;
  version: number;
  sizeBytes: number;
}

export interface AssetDeleteBlocking {
  code: string;
  message: string;
}

export interface AssetDeleteCanvasRef {
  canvasId: string;
  canvasName: string;
  nodeCount: number;
  nodeIds: string[];
}

export interface AssetDeleteImpact {
  assetId: string;
  token: string;
  expectedVersion: number;
  expiresAt: string;
  expiresInSeconds: number;
  target: AssetDeleteTarget;
  associations: {
    copies: { count: number };
    creativeProfiles: { count: number };
    savedWorkflows: { count: number };
    curation: { pendingSuggestions: number; decisions: number };
  };
  references: {
    canvases: { count: number; items: AssetDeleteCanvasRef[] };
    conversations: { sessionCount: number; messageCount: number; ownMessageCount: number };
    compositions: { activeCount: number; totalCount: number };
    curationAnalysis: { runningCount: number; pendingCount: number };
  };
  blocking: AssetDeleteBlocking[];
  canDelete: boolean;
  recoverable: boolean;
  notice: string;
}

/** 删除确认弹窗要删除的目标（可直接来自列表行或详情）。 */
export interface AssetDeleteTargetRef {
  id: string;
  name?: string;
  version?: number;
}

export interface AssetDeleteImpactRow {
  key: string;
  label: string;
  value: string;
  hint?: string;
}

export type DeleteFailureKind = "stale" | "blocked" | "gone" | "other";

const DELETE_TOKEN_ERROR_CODES = new Set([
  "DELETE_CONFIRMATION_INVALID",
  "DELETE_CONFIRMATION_EXPIRED",
  "DELETE_CONFIRMATION_CONSUMED",
  "DELETE_CONFIRMATION_CANCELLED",
]);

const MAX_CANVAS_NAMES = 4;

function safeCount(value: unknown): number {
  return typeof value === "number" && Number.isFinite(value) && value > 0 ? Math.floor(value) : 0;
}

/** 作用域称谓：只区分个人素材与项目素材，未知作用域回落为「素材」。 */
export function deleteScopeLabel(scope: unknown): string {
  if (scope === "personal") return "个人素材";
  if (scope === "project") return "项目素材";
  return "素材";
}

/** 删除确认标题（不包含任何他人的信息）。 */
export function deleteConfirmHeadline(impact: AssetDeleteImpact): string {
  return `确定删除${deleteScopeLabel(impact.target?.scope)}「${impact.target?.name ?? ""}」？`;
}

function canvasHint(items: AssetDeleteCanvasRef[]): string | undefined {
  const valid = (items ?? []).filter(item => item && typeof item.canvasName === "string" && item.canvasName.length > 0);
  if (valid.length === 0) return undefined;
  const names = valid.slice(0, MAX_CANVAS_NAMES).map(item => `${item.canvasName}（${safeCount(item.nodeCount)} 个节点）`);
  const suffix = valid.length > MAX_CANVAS_NAMES ? ` 等 ${valid.length} 个画布` : "";
  return `画布：${names.join("、")}${suffix}`;
}

/** 关联影响：独立副本、创作档案、保存的工作流、自动整理记录。 */
export function deleteAssociationRows(impact: AssetDeleteImpact): AssetDeleteImpactRow[] {
  const associations = impact.associations;
  const curation = associations?.curation;
  return [
    {
      key: "copies",
      label: "项目副本",
      value: `${safeCount(associations?.copies?.count)} 份`,
      hint: "删除原件不会删除副本，副本仍可独立使用",
    },
    {
      key: "creativeProfiles",
      label: "创作资产关联",
      value: `${safeCount(associations?.creativeProfiles?.count)} 个`,
      hint: "解除关联不会删除素材，仍可重新关联",
    },
    {
      key: "savedWorkflows",
      label: "保存的工作流引用",
      value: `${safeCount(associations?.savedWorkflows?.count)} 次复用`,
      hint: "已保存的工作流记录会保留，但不再随原件更新",
    },
    {
      key: "curation",
      label: "自动整理记录",
      value: `待定建议 ${safeCount(curation?.pendingSuggestions)} 条 · 人工决定 ${safeCount(curation?.decisions)} 条`,
      hint: "待定建议删除后标记为失效；人工决定保留",
    },
  ];
}

/** 引用影响：只展示安全聚合数量，不包含他人的私有引用详情。 */
export function deleteReferenceRows(impact: AssetDeleteImpact): AssetDeleteImpactRow[] {
  const references = impact.references;
  const canvases = references?.canvases;
  const conversations = references?.conversations;
  const compositions = references?.compositions;
  const curationAnalysis = references?.curationAnalysis;
  const canvasCount = safeCount(canvases?.count);
  const canvasNodeCount = (canvases?.items ?? []).reduce((sum, item) => sum + safeCount(item?.nodeCount), 0);
  return [
    {
      key: "canvases",
      label: "画布引用",
      value: canvasCount > 0 ? `${canvasCount} 个画布 · ${canvasNodeCount} 个节点` : "0 个画布",
      hint: canvasCount > 0 ? canvasHint(canvases?.items ?? []) : undefined,
    },
    {
      key: "conversations",
      label: "历史对话引用",
      value: `${safeCount(conversations?.sessionCount)} 个会话 · ${safeCount(conversations?.messageCount)} 条消息`,
      hint: `其中本人 ${safeCount(conversations?.ownMessageCount)} 条；仅展示聚合数量，不包含他人私有内容`,
    },
    {
      key: "compositions",
      label: "合成记录",
      value: `${safeCount(compositions?.totalCount)} 条（进行中 ${safeCount(compositions?.activeCount)} 条）`,
    },
    {
      key: "curationAnalysis",
      label: "整理分析",
      value: `待授权 ${safeCount(curationAnalysis?.pendingCount)} 条 · 进行中 ${safeCount(curationAnalysis?.runningCount)} 条`,
    },
  ];
}

/** 阻塞项文案（进行中的合成任务 / 整理分析等）。 */
export function deleteBlockingMessages(impact: AssetDeleteImpact): string[] {
  return (impact.blocking ?? [])
    .map(item => (typeof item?.message === "string" ? item.message.trim() : ""))
    .filter(message => message.length > 0);
}

/** 删除确认是否已过期：过期时刻 <= 当前时刻即视为过期；无法解析时按过期处理。 */
export function isDeleteConfirmationExpired(impact: AssetDeleteImpact, now: number = Date.now()): boolean {
  const expiresAt = Date.parse(impact.expiresAt ?? "");
  if (!Number.isFinite(expiresAt)) return true;
  return expiresAt <= now;
}

/** 是否需要（重新）向服务端获取影响说明：过期、被阻塞、或 canDelete 为 false。 */
export function deleteNeedsRefresh(impact: AssetDeleteImpact, now: number = Date.now()): boolean {
  return isDeleteConfirmationExpired(impact, now) || !impact.canDelete || (impact.blocking?.length ?? 0) > 0;
}

/** 只有在未忙碌、服务端允许、无阻塞且确认未过期时才允许点击「确认删除」。 */
export function deleteCanConfirm(impact: AssetDeleteImpact, busy: boolean, now: number = Date.now()): boolean {
  if (busy) return false;
  if (!impact.canDelete) return false;
  if ((impact.blocking?.length ?? 0) > 0) return false;
  if (isDeleteConfirmationExpired(impact, now)) return false;
  return true;
}

/** 确认按钮被禁用时的原因提示；可以确认时返回空字符串。 */
export function deleteConfirmHint(impact: AssetDeleteImpact, busy: boolean, now: number = Date.now()): string {
  if (busy) return "正在删除，请稍候…";
  const blocking = deleteBlockingMessages(impact);
  if (blocking.length > 0) return blocking.join("；");
  if (impact.canDelete === false) return "当前素材暂不可删除";
  if (isDeleteConfirmationExpired(impact, now)) return "删除确认已过期，请重新获取影响说明";
  return "";
}

/** 删除失败分类：过期/版本冲突需要刷新影响说明，阻塞需展示原因，404 视为已删除。 */
export function classifyDeleteFailure(error: unknown): DeleteFailureKind {
  const code = assetErrorCode(error);
  if (code === "VERSION_CONFLICT") return "stale";
  if (code && DELETE_TOKEN_ERROR_CODES.has(code)) return "stale";
  if (code === "ASSET_IN_USE") return "blocked";
  if (assetErrorStatus(error) === 404) return "gone";
  return "other";
}

/** 删除失败时给用户看的一句中文；其他错误回落到 describeAssetError/fallback。 */
export function deleteFailureMessage(error: unknown, fallback: string): string {
  const kind = classifyDeleteFailure(error);
  if (kind === "stale") return "素材状态或删除确认已变化，已刷新影响说明，请重新确认后重试";
  if (kind === "blocked") return "该素材正被进行中的任务使用，暂时无法删除";
  if (kind === "gone") return "素材已不存在，已从列表移除";
  return describeAssetError(error, fallback);
}

/** 删除成功后的提示文案。 */
export function deleteSuccessMessage(count: number): string {
  return count > 1 ? `已删除 ${count} 个素材` : "素材已删除";
}

/** 把目标引用整理成请求顺序（去重、忽略空 ID）。 */
export function normalizeDeleteTargets(targets: AssetDeleteTargetRef[]): AssetDeleteTargetRef[] {
  const seen = new Set<string>();
  const result: AssetDeleteTargetRef[] = [];
  for (const target of targets ?? []) {
    const id = typeof target?.id === "string" ? target.id.trim() : "";
    if (!id || seen.has(id)) continue;
    seen.add(id);
    result.push(target);
  }
  return result;
}
