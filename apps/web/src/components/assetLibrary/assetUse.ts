import type { AssetLibraryView, AssetView } from "./types";

export interface AssetUseRecord {
  id: string;
  lastUsedAt: string;
}

function timeValue(value: string | null | undefined): number {
  if (!value) return Number.NEGATIVE_INFINITY;
  const parsed = Date.parse(value);
  return Number.isFinite(parsed) ? parsed : Number.NEGATIVE_INFINITY;
}

/**
 * 与服务端 view=recent 一致：last_used_at DESC NULLS LAST, updated_at DESC, id ASC。
 * 时间字段无法解析时按缺失（排在已使用项之后）处理。
 */
export function compareRecentAssets(a: AssetView, b: AssetView): number {
  const aUsed = timeValue(a.lastUsedAt);
  const bUsed = timeValue(b.lastUsedAt);
  const aHasUsed = aUsed !== Number.NEGATIVE_INFINITY;
  const bHasUsed = bUsed !== Number.NEGATIVE_INFINITY;
  if (aHasUsed !== bHasUsed) return aHasUsed ? -1 : 1;
  if (aHasUsed && aUsed !== bUsed) return bUsed - aUsed;
  const updatedDiff = timeValue(b.updatedAt) - timeValue(a.updatedAt);
  if (updatedDiff !== 0) return updatedDiff;
  return a.id.localeCompare(b.id);
}

/**
 * #59：记录一次真实使用后同步本地素材列表，让“最近使用”排序与详情时间立即可见，
 * 不依赖用户手动刷新。仅更新目标素材；其它素材保持原对象引用。
 */
export function applyRecordedUse(
  items: ReadonlyArray<AssetView>,
  use: AssetUseRecord,
  view: AssetLibraryView,
): AssetView[] {
  let matched = false;
  const next = items.map(item => {
    if (item.id !== use.id) return item;
    matched = true;
    return { ...item, lastUsedAt: use.lastUsedAt };
  });
  if (!matched) return [...items];
  return view === "recent" ? next.sort(compareRecentAssets) : next;
}
