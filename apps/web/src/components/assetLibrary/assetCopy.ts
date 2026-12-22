/**
 * 项目副本与主动更新的纯逻辑（无 DOM / 无请求依赖，便于单测）。
 *
 * - 复制：目标项目筛选、单次操作幂等键、共享确认摘要、结果文案；
 * - 副本追溯：来源作用域 / 共享者 / 共享时间 / 上次同步的原件版本；
 * - 主动更新：原件状态判定（非副本 / 原件不可用 / 已同步 / 有更新版本）、
 *   乐观锁操作（expectedVersion + sourceVersion + 幂等键）、错误恢复策略。
 *
 * 界面统一为「素材 / 副本 / 原件」的用语；服务端仍是最终授权与冲突判定方。
 */
import type { AssetView } from "./types";
import { formatAssetDate, formatBytes, mediaTypeLabel } from "./assetFormat";

export interface AssetCopyProject {
  id: number;
  name: string;
  role?: string | null;
}

const WRITABLE_ROLES = new Set(["owner", "manager", "editor"]);
const MAX_IDEMPOTENCY_KEY_LENGTH = 128;

/** 只有具备写入能力的项目角色才能接收副本（只读/访客角色不可选）。 */
export function isWritableProjectRole(role: string | null | undefined): boolean {
  return WRITABLE_ROLES.has(String(role ?? "").trim().toLowerCase());
}

function validProjectId(value: number | null | undefined): number | null {
  if (typeof value !== "number" || !Number.isSafeInteger(value) || value <= 0) return null;
  return value;
}

/** 复制目标项目：仅可写角色（owner/manager/editor），排除来源项目自身，按 id 去重并保持原顺序。 */
export function copyTargetProjects<T extends AssetCopyProject>(
  projects: readonly T[] | null | undefined,
  sourceProjectId?: number | null,
): T[] {
  if (!Array.isArray(projects)) return [];
  const sourceId = validProjectId(sourceProjectId);
  const seen = new Set<number>();
  const targets: T[] = [];
  for (const project of projects) {
    if (!project) continue;
    const id = validProjectId(project.id);
    if (id === null || id === sourceId || seen.has(id)) continue;
    if (!isWritableProjectRole(project.role)) continue;
    seen.add(id);
    targets.push(project);
  }
  return targets;
}

function cleanKey(value: string | null | undefined): string {
  return String(value ?? "").trim().slice(0, MAX_IDEMPOTENCY_KEY_LENGTH);
}

let fallbackSequence = 0;

/** 生成幂等键：优先 UUID；无 crypto.randomUUID 的环境退化为时间 + 序号 + 随机数。 */
export function newIdempotencyKey(prefix = "asset"): string {
  const safePrefix =
    String(prefix ?? "")
      .trim()
      .replace(/[^a-zA-Z0-9_-]+/g, "-")
      .slice(0, 24) || "asset";
  const cryptoApi = typeof globalThis !== "undefined" ? globalThis.crypto : undefined;
  let token: string;
  if (cryptoApi && typeof cryptoApi.randomUUID === "function") {
    token = cryptoApi.randomUUID();
  } else {
    fallbackSequence += 1;
    token = `${Date.now().toString(36)}-${fallbackSequence.toString(36)}-${Math.random().toString(36).slice(2, 12)}`;
  }
  return `${safePrefix}-${token}`.slice(0, MAX_IDEMPOTENCY_KEY_LENGTH);
}

// ------------------------------------------------------------------ 复制操作

export interface CopyOperationInit {
  sourceAssetId: string;
  targetProjectId?: number | null;
  /** 测试注入；缺省用 newIdempotencyKey("copy")。 */
  keyFactory?: () => string;
}

export interface CopyOperation {
  sourceAssetId: string;
  targetProjectId: number | null;
  idempotencyKey: string;
}

export interface CopyAssetPayload {
  targetProjectId: number;
  idempotencyKey: string;
}

/** 打开一次复制确认：整个确认窗口内只生成一个幂等键，重复提交/网络重试都复用它。 */
export function beginCopyOperation(init: CopyOperationInit): CopyOperation {
  const keyFactory = init.keyFactory ?? (() => newIdempotencyKey("copy"));
  const targetProjectId = validProjectId(init.targetProjectId);
  const op: CopyOperation = {
    sourceAssetId: init.sourceAssetId,
    targetProjectId,
    idempotencyKey: cleanKey(keyFactory()),
  };
  return op;
}

/**
 * 切换目标项目就是另一笔复制操作，必须换新幂等键；
 * 目标未变时返回原操作对象（沿用同一幂等键，重复提交不会多出副本）。
 */
export function retargetCopyOperation(
  op: CopyOperation,
  targetProjectId: number | null | undefined,
  keyFactory: () => string = () => newIdempotencyKey("copy"),
): CopyOperation {
  const nextTarget = validProjectId(targetProjectId);
  if (op.targetProjectId === nextTarget) return op;
  return { ...op, targetProjectId: nextTarget, idempotencyKey: cleanKey(keyFactory()) };
}

/** 构建复制请求体；未选择目标或幂等键为空时返回 null（不发起请求）。 */
export function buildCopyRequest(op: CopyOperation | null | undefined): CopyAssetPayload | null {
  if (!op) return null;
  const targetProjectId = validProjectId(op.targetProjectId);
  const idempotencyKey = cleanKey(op.idempotencyKey);
  if (targetProjectId === null || !idempotencyKey) return null;
  return { targetProjectId, idempotencyKey };
}

// ------------------------------------------------------------------ 确认摘要

export interface CopyShareSummary {
  contentLine: string;
  shareLine: string;
  independenceLine: string;
}

export function projectDisplayName(project: AssetCopyProject | null | undefined): string {
  const name = typeof project?.name === "string" ? project.name.trim() : "";
  return name || "未命名项目";
}

/** 复制确认弹窗的三行摘要：内容、共享范围、独立性说明。 */
export function copyShareSummary(
  asset: Pick<AssetView, "name" | "mediaType" | "sizeBytes" | "version">,
  targetProject: AssetCopyProject | null | undefined,
): CopyShareSummary {
  const contentLine = `内容：${asset.name} · ${mediaTypeLabel(asset.mediaType)} · ${formatBytes(asset.sizeBytes) || "—"} · 当前版本 v${asset.version}`;
  const shareLine = targetProject
    ? `共享范围：目标项目「${projectDisplayName(targetProject)}」的全体成员可读，副本归属该项目；不会共享你的个人原件或私有上下文。`
    : "共享范围：请先选择目标项目；副本仅对该项目成员可见，不会共享你的个人原件或私有上下文。";
  const independenceLine = "副本使用独立存储对象与独立素材 ID，之后修改或移动原件不会影响副本。";
  return { contentLine, shareLine, independenceLine };
}

// ------------------------------------------------------------------ 副本追溯

export interface CopyProvenance {
  isCopy: true;
  sourceScope: "personal" | "project";
  scopeLabel: string;
  sharedByLabel: string;
  sharedAtLabel: string;
  syncedSourceVersion: number | null;
  /** 卡片/列表的一行摘要。 */
  short: string;
  /** 弹窗/标题的完整来源说明。 */
  detail: string;
}

function resolveSourceScope(asset: AssetView): "personal" | "project" {
  const raw = typeof asset.sourceScope === "string" ? asset.sourceScope.trim().toLowerCase() : "";
  if (raw === "project" || raw === "personal") return raw;
  return asset.sourceProjectId != null ? "project" : "personal";
}

function scopeLabelOf(scope: string | null | undefined): string {
  return scope === "project" ? "项目素材库" : "个人素材库";
}

function sharedByLabelOf(asset: AssetView): string {
  const name = typeof asset.sharedByName === "string" ? asset.sharedByName.trim() : "";
  if (name) return `由 ${name} 共享`;
  if (asset.sharedByUserId != null) return `由 用户 #${asset.sharedByUserId} 共享`;
  return "共享者未知";
}

/** 非副本返回 null；副本返回来源作用域、共享者、共享时间与上次同步版本。 */
export function copyProvenance(asset: AssetView | null | undefined): CopyProvenance | null {
  if (!asset || !asset.sourceAssetId) return null;
  const sourceScope = resolveSourceScope(asset);
  const scopeLabel = scopeLabelOf(sourceScope);
  const sharedByLabel = sharedByLabelOf(asset);
  const sharedAtLabel = formatAssetDate(asset.sharedAt);
  const syncedSourceVersion =
    typeof asset.sourceVersion === "number" && Number.isSafeInteger(asset.sourceVersion) && asset.sourceVersion > 0
      ? asset.sourceVersion
      : null;
  const versionText = syncedSourceVersion != null ? ` v${syncedSourceVersion}` : "";
  const short = `副本 · 来源 ${scopeLabel}${versionText} · ${sharedByLabel}`;
  const detailParts = [`来源素材 ${asset.sourceAssetId}`, `来源 ${scopeLabel}${versionText}`, sharedByLabel];
  if (sharedAtLabel) detailParts.push(`共享于 ${sharedAtLabel}`);
  return {
    isCopy: true,
    sourceScope,
    scopeLabel,
    sharedByLabel,
    sharedAtLabel,
    syncedSourceVersion,
    short,
    detail: detailParts.join(" · "),
  };
}

// ------------------------------------------------------------------ 主动更新判定

export type UpdateSourceState = "not-copy" | "source-unavailable" | "up-to-date" | "source-newer";

export interface UpdateSourceEvaluation {
  state: UpdateSourceState;
  canConfirm: boolean;
  sourceVersion: number | null;
  copyVersion: number;
  syncedSourceVersion: number | null;
  statusLine: string;
  sourceLine: string;
  copyLine: string;
  detailLine: string;
}

function syncedVersionOf(copy: AssetView | null | undefined): number | null {
  if (!copy) return null;
  const value = copy.sourceVersion;
  return typeof value === "number" && Number.isSafeInteger(value) && value > 0 ? value : null;
}

function copyLineOf(copy: AssetView | null | undefined): string {
  if (!copy) return "";
  const scopeLabel = scopeLabelOf(copy.scope);
  const synced = syncedVersionOf(copy);
  return `副本：${scopeLabel} · ${copy.name} · v${copy.version} · ${formatBytes(copy.sizeBytes) || "—"} · 上次同步自原件 ${synced != null ? `v${synced}` : "未知"}`;
}

function sourceLineOf(source: AssetView | null | undefined): string {
  if (!source) return "原件：不可用";
  return `原件：${scopeLabelOf(source.scope)} · ${source.name} · v${source.version} · ${formatBytes(source.sizeBytes) || "—"}`;
}

/**
 * 判定副本能否主动更新：
 * - 非副本（无 sourceAssetId）→ 不可更新；
 * - 原件不可读（source 为空）→ 不可确认，副本保持原样；
 * - 原件版本 ≤ 上次同步的原件版本 → 已同步；
 * - 否则原件有更新版本 → 可确认（更新请求会带上首次看到原件时的 sourceVersion）。
 */
export function evaluateUpdateSource(
  copy: AssetView | null | undefined,
  source: AssetView | null | undefined,
): UpdateSourceEvaluation {
  const copyVersion = typeof copy?.version === "number" ? copy.version : 0;
  const syncedSourceVersion = syncedVersionOf(copy);
  const copyLine = copyLineOf(copy);
  if (!copy || !copy.sourceAssetId) {
    return {
      state: "not-copy",
      canConfirm: false,
      sourceVersion: typeof source?.version === "number" ? source.version : null,
      copyVersion,
      syncedSourceVersion,
      statusLine: "当前素材不是项目副本，无法从原件主动更新。",
      sourceLine: sourceLineOf(source),
      copyLine,
      detailLine: "只有复制到项目中的副本才记录来源；原件本身不会被反向覆盖。",
    };
  }
  if (!source) {
    return {
      state: "source-unavailable",
      canConfirm: false,
      sourceVersion: null,
      copyVersion,
      syncedSourceVersion,
      statusLine: "原件不可用，或你当前无权读取原件；副本保持不变。",
      sourceLine: "原件：不可用",
      copyLine,
      detailLine: "副本保持不变；可稍后重试。在原件可读之前服务端不会读取原件，也不会改动当前副本。",
    };
  }
  const sourceVersion = source.version;
  const sourceLine = sourceLineOf(source);
  if (syncedSourceVersion != null && sourceVersion <= syncedSourceVersion) {
    return {
      state: "up-to-date",
      canConfirm: false,
      sourceVersion,
      copyVersion,
      syncedSourceVersion,
      statusLine: `副本已与原件同步（原件 v${sourceVersion}，副本 v${copyVersion}）。`,
      sourceLine,
      copyLine,
      detailLine: "原件没有更新的版本，无需更新。",
    };
  }
  return {
    state: "source-newer",
    canConfirm: true,
    sourceVersion,
    copyVersion,
    syncedSourceVersion,
    statusLine: `原件已有新版本 v${sourceVersion}（当前副本 v${copyVersion}，上次同步自原件 ${syncedSourceVersion != null ? `v${syncedSourceVersion}` : "未知"}）。`,
    sourceLine,
    copyLine,
    detailLine: `确认后将用原件 v${sourceVersion} 的内容（${formatBytes(source.sizeBytes) || "—"}）替换副本内容；副本素材 ID 与所在位置保持不变，其他副本不受影响。`,
  };
}

// ------------------------------------------------------------------ 更新操作

export interface UpdateOperation {
  assetId: string;
  expectedVersion: number;
  sourceVersion: number | null;
  idempotencyKey: string;
}

export interface UpdateFromSourcePayload {
  expectedVersion: number;
  sourceVersion: number | null;
  idempotencyKey: string;
}

function normalizeSourceVersion(value: number | null | undefined): number | null {
  if (typeof value !== "number" || !Number.isSafeInteger(value) || value <= 0) return null;
  return value;
}

/** 打开一次主动更新确认：固定所见副本版本 expectedVersion 与原件版本 sourceVersion。 */
export function beginUpdateOperation(
  copy: AssetView,
  sourceVersion?: number | null,
  keyFactory: () => string = () => newIdempotencyKey("update"),
): UpdateOperation {
  return {
    assetId: copy.id,
    expectedVersion: copy.version,
    sourceVersion: normalizeSourceVersion(sourceVersion),
    idempotencyKey: cleanKey(keyFactory()),
  };
}

/**
 * 重新读取原件后版本变化：请求参数已变，换新幂等键避免重放旧结果；
 * 原件版本未变则沿用原操作（同一确认的重复提交保持幂等）。
 */
export function retargetUpdateOperation(
  op: UpdateOperation,
  sourceVersion: number | null | undefined,
  keyFactory: () => string = () => newIdempotencyKey("update"),
): UpdateOperation {
  const nextSource = normalizeSourceVersion(sourceVersion);
  if (op.sourceVersion === nextSource) return op;
  return { ...op, sourceVersion: nextSource, idempotencyKey: cleanKey(keyFactory()) };
}

/** 构建更新请求体；expectedVersion 非法或幂等键为空时返回 null。 */
export function buildUpdateRequest(op: UpdateOperation | null | undefined): UpdateFromSourcePayload | null {
  if (!op) return null;
  if (!Number.isSafeInteger(op.expectedVersion) || op.expectedVersion <= 0) return null;
  if (op.sourceVersion != null && normalizeSourceVersion(op.sourceVersion) === null) return null;
  const idempotencyKey = cleanKey(op.idempotencyKey);
  if (!idempotencyKey) return null;
  return { expectedVersion: op.expectedVersion, sourceVersion: op.sourceVersion, idempotencyKey };
}

// ------------------------------------------------------------------ 结果文案与恢复策略

export function copyResultMessage(created: AssetView, targetProject?: AssetCopyProject | null): string {
  const scope = targetProject ? `项目「${projectDisplayName(targetProject)}」` : "项目";
  return `已复制到${scope}：副本「${created.name}」v${created.version}，素材 ID ${created.id}`;
}

export function updateResultMessage(updated: AssetView): string {
  const synced = typeof updated.sourceVersion === "number" && updated.sourceVersion > 0 ? `v${updated.sourceVersion}` : "未知";
  return `已从原件更新「${updated.name}」：副本 v${updated.version}，当前同步自原件 ${synced}，素材 ID ${updated.id} 保持不变`;
}

export type CopyErrorAction = "retain" | "renew";
export type UpdateErrorAction = "keep" | "reload-copy" | "reload-source";

/** 复制失败后的幂等键策略：只有键本身失效/冲突才换键，其余错误保留同一键以便安全重试。 */
export function copyErrorAction(code: string | null | undefined): CopyErrorAction {
  if (code === "IDEMPOTENCY_KEY_CONFLICT" || code === "IDEMPOTENCY_KEY_REQUIRED" || code === "INVALID_IDEMPOTENCY_KEY") {
    return "renew";
  }
  return "retain";
}

/** 更新失败后的刷新策略：副本冲突重读副本；原件版本/可用性变化重读原件；其余保留当前操作。 */
export function updateErrorAction(code: string | null | undefined): UpdateErrorAction {
  if (code === "VERSION_CONFLICT" || code === "NOT_A_COPY" || code === "COPY_TARGET_GONE") return "reload-copy";
  if (code === "SOURCE_VERSION_CONFLICT" || code === "SOURCE_UNAVAILABLE") return "reload-source";
  return "keep";
}
