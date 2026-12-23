import type {
  AssetBatchAction,
  AssetLibraryView,
  AssetScope,
  AssetView,
  BatchAssetsRequest,
  BatchDeleteItem,
  BatchPayload,
  BatchResult,
} from "./types";

/** 与后端 AssetLibraryService 对齐的批量限制。 */
export const MAX_BATCH_SIZE = 100;
export const MAX_BATCH_TAGS = 32;
export const MAX_BATCH_TAG_LENGTH = 48;

export class AssetBatchValidationError extends Error {
  constructor(message: string) {
    super(message);
    this.name = "AssetBatchValidationError";
  }
}

const BATCH_ACTIONS: ReadonlyArray<AssetBatchAction> = [
  "favorite",
  "unfavorite",
  "move",
  "addTags",
  "removeTags",
  "delete",
];

const ACTION_LABELS: Record<AssetBatchAction, string> = {
  favorite: "收藏",
  unfavorite: "取消收藏",
  move: "移动",
  addTags: "添加标签",
  removeTags: "移除标签",
  delete: "删除",
};

export function batchActionLabel(action: AssetBatchAction): string {
  return ACTION_LABELS[action] ?? action;
}

function isBatchAction(value: string): value is AssetBatchAction {
  return (BATCH_ACTIONS as ReadonlyArray<string>).includes(value);
}

/** 统一去重素材 ID：去除首尾空白、空项与重复项，保留首次出现顺序。 */
export function dedupeAssetIds(ids: ReadonlyArray<string> | null | undefined): string[] {
  const seen = new Set<string>();
  const out: string[] = [];
  for (const raw of ids ?? []) {
    if (typeof raw !== "string") continue;
    const id = raw.trim();
    if (!id || seen.has(id)) continue;
    seen.add(id);
    out.push(id);
  }
  return out;
}

/**
 * 归一化批量标签输入：支持逗号/中文逗号/换行分隔的字符串或数组；
 * 去掉前导 #、首尾空白、空项与重复项；与后端一致校验长度、控制字符与数量。
 */
export function normalizeBatchTags(input: string | ReadonlyArray<string> | null | undefined): string[] {
  const pieces: string[] = [];
  const items = typeof input === "string" ? [input] : Array.isArray(input) ? input : [];
  for (const item of items) {
    if (typeof item !== "string") continue;
    for (const part of item.split(/[,，\r\n]+/)) pieces.push(part);
  }
  const unique = new Set<string>();
  for (const piece of pieces) {
    const tag = piece.trim().replace(/^#+/, "").trim();
    if (!tag) continue;
    if (tag.length > MAX_BATCH_TAG_LENGTH) {
      throw new AssetBatchValidationError(`单个标签不能超过 ${MAX_BATCH_TAG_LENGTH} 个字符`);
    }
    if (/[\u0000-\u001f\u007f]/.test(tag)) {
      throw new AssetBatchValidationError("标签不能包含控制字符");
    }
    unique.add(tag);
  }
  if (unique.size === 0) throw new AssetBatchValidationError("请输入至少一个有效标签");
  if (unique.size > MAX_BATCH_TAGS) throw new AssetBatchValidationError(`单次最多操作 ${MAX_BATCH_TAGS} 个标签`);
  return [...unique];
}

export interface BatchContext {
  scope: AssetScope;
  projectId?: number | null;
}

export interface BatchOptions {
  /** move 必传：目标文件夹 UUID、"root"/空串/null 表示根目录。 */
  folderId?: string | null;
  /** addTags / removeTags：标签字符串（逗号分隔）或数组。 */
  tags?: string | ReadonlyArray<string>;
  /** delete 必须显式为 true。 */
  confirmed?: boolean;
  /** delete：与 ids 一一对应的逐项确认（来自 preflightDeleteAsset 的一次性令牌）。 */
  deleteItems?: ReadonlyArray<BatchDeleteItem>;
}

/**
 * 构造批量请求：始终带当前作用域（项目库还带 projectId），由服务端把整批限定在本素材库内，
 * 避免把其他库的素材 ID 混入本库批量写入。
 */
export function buildBatchRequest(
  action: AssetBatchAction,
  ids: ReadonlyArray<string>,
  ctx: BatchContext,
  options?: BatchOptions,
): BatchAssetsRequest {
  if (!isBatchAction(action)) throw new AssetBatchValidationError("不支持的批量操作");
  if (ctx.scope !== "personal" && ctx.scope !== "project") {
    throw new AssetBatchValidationError("缺少素材库作用域");
  }
  if (ctx.scope === "project" && (ctx.projectId === null || ctx.projectId === undefined)) {
    throw new AssetBatchValidationError("缺少项目上下文，无法执行批量操作");
  }
  const assetIds = dedupeAssetIds(ids);
  if (assetIds.length === 0) throw new AssetBatchValidationError("请先选择要操作的素材");
  if (assetIds.length > MAX_BATCH_SIZE) {
    throw new AssetBatchValidationError(`单次批量操作最多 ${MAX_BATCH_SIZE} 项`);
  }
  const request: BatchAssetsRequest = { action, scope: ctx.scope, assetIds };
  if (ctx.scope === "project") request.projectId = ctx.projectId as number;

  let payload: BatchPayload | undefined;
  if (action === "move") {
    if (!options || !Object.prototype.hasOwnProperty.call(options, "folderId") || options.folderId === undefined) {
      throw new AssetBatchValidationError("请选择目标文件夹");
    }
    const raw = typeof options.folderId === "string" ? options.folderId.trim() : "";
    payload = { folderId: raw === "" || raw === "root" ? null : raw };
  } else if (action === "addTags" || action === "removeTags") {
    payload = { tags: normalizeBatchTags(options?.tags ?? []) };
  } else if (action === "delete") {
    if (options?.confirmed !== true) throw new AssetBatchValidationError("删除素材需要确认");
    const byId = new Map<string, BatchDeleteItem>();
    for (const item of options.deleteItems ?? []) {
      const token = typeof item?.confirmationToken === "string" ? item.confirmationToken.trim() : "";
      if (
        !item ||
        typeof item.id !== "string" ||
        token === "" ||
        !Number.isInteger(item.expectedVersion) ||
        item.expectedVersion < 1
      ) {
        throw new AssetBatchValidationError("删除确认信息不完整，请重新确认");
      }
      if (byId.has(item.id)) throw new AssetBatchValidationError("删除确认信息包含重复素材");
      byId.set(item.id, { id: item.id, expectedVersion: item.expectedVersion, confirmationToken: token });
    }
    const items = assetIds.map(id => byId.get(id));
    if (items.some(item => !item) || byId.size !== assetIds.length) {
      throw new AssetBatchValidationError("批量删除必须为每个素材提供确认令牌");
    }
    payload = { confirm: true, items: items as BatchDeleteItem[] };
  }
  if (payload) request.payload = payload;
  return request;
}

export interface BatchFailure {
  id: string;
  name: string;
  status: number;
  code: string;
  message: string;
}

export interface BatchReport {
  action: AssetBatchAction;
  total: number;
  succeeded: number;
  failed: BatchFailure[];
}

/** 把逐项结果整理为可辨认的成功/失败报告；名称缺失时回落到素材 ID。 */
export function summarizeBatchResult(
  action: AssetBatchAction,
  result: BatchResult,
  names: Record<string, string>,
): BatchReport {
  const entries = Array.isArray(result.results) ? result.results : [];
  const failed: BatchFailure[] = entries
    .filter(entry => entry && !entry.ok)
    .map(entry => ({
      id: entry.id,
      name: names[entry.id] || entry.id,
      status: entry.error?.status ?? 0,
      code: entry.error?.code ?? "REQUEST_FAILED",
      message: entry.error?.message ?? "操作失败，请稍后重试",
    }));
  return {
    action,
    total: result.total ?? entries.length,
    succeeded: result.succeeded ?? entries.filter(entry => entry?.ok).length,
    failed,
  };
}

export interface BatchViewContext {
  activeView: AssetLibraryView;
  folderFilter: string;
}

/**
 * 批量成功后，某条素材是否不再属于当前视图（需从列表移除）：
 * 删除；收藏视图取消收藏；按文件夹筛选时被移出当前文件夹。
 */
export function shouldRemoveAfterBatchItem(
  item: AssetView,
  action: AssetBatchAction,
  resultOk: boolean,
  ctx: BatchViewContext,
): boolean {
  if (!resultOk) return false;
  if (action === "delete") return true;
  if (action === "unfavorite" && ctx.activeView === "favorites" && !item.favorite) return true;
  if (action === "move" && ctx.folderFilter !== "all") {
    const expected = ctx.folderFilter === "root" ? null : ctx.folderFilter;
    return (item.folderId ?? null) !== expected;
  }
  return false;
}
