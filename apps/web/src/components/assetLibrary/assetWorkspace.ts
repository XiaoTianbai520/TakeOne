import type { AssetScope, AssetSort } from "./types";

/** 素材库浏览视图模式（#24）。 */
export type AssetLayoutMode = "grid" | "masonry" | "list";

/** 网格/瀑布流缩略图大小档位。 */
export type AssetThumbSize = "sm" | "md" | "lg";

export interface AssetViewPrefs {
  mode: AssetLayoutMode;
  thumbSize: AssetThumbSize;
}

export const DEFAULT_VIEW_PREFS: AssetViewPrefs = { mode: "grid", thumbSize: "md" };

export const LAYOUT_MODES: ReadonlyArray<{ value: AssetLayoutMode; label: string }> = [
  { value: "grid", label: "网格" },
  { value: "masonry", label: "瀑布流" },
  { value: "list", label: "列表" },
];

export const THUMB_SIZE_OPTIONS: ReadonlyArray<{ value: AssetThumbSize; label: string; minTilePx: number }> = [
  { value: "sm", label: "小", minTilePx: 132 },
  { value: "md", label: "中", minTilePx: 168 },
  { value: "lg", label: "大", minTilePx: 232 },
];

export interface PrefsStorage {
  getItem(key: string): string | null;
  setItem(key: string, value: string): void;
}

const STORAGE_PREFIX = "takeone:asset-library:view";

/** 视图偏好按「作用域 + 项目」隔离，个人库与各项目互不影响。 */
export function viewPrefsStorageKey(scope: AssetScope, projectId?: number | null): string {
  const space = scope === "project" ? `project-${projectId ?? "none"}` : "personal";
  return `${STORAGE_PREFIX}:${space}`;
}

function resolveStorage(storage?: PrefsStorage | null): PrefsStorage | null {
  if (storage !== undefined) return storage;
  try {
    return typeof window !== "undefined" ? window.localStorage : null;
  } catch {
    return null;
  }
}

function isLayoutMode(value: unknown): value is AssetLayoutMode {
  return value === "grid" || value === "masonry" || value === "list";
}

function isThumbSize(value: unknown): value is AssetThumbSize {
  return value === "sm" || value === "md" || value === "lg";
}

/** 读取持久化的视图偏好；存储不可用或内容损坏时逐项回落到默认值。 */
export function loadViewPrefs(
  scope: AssetScope,
  projectId?: number | null,
  storage?: PrefsStorage | null,
): AssetViewPrefs {
  const target = resolveStorage(storage);
  if (!target) return { ...DEFAULT_VIEW_PREFS };
  try {
    const raw = target.getItem(viewPrefsStorageKey(scope, projectId));
    if (!raw) return { ...DEFAULT_VIEW_PREFS };
    const parsed = JSON.parse(raw) as Partial<AssetViewPrefs> | null;
    if (!parsed || typeof parsed !== "object") return { ...DEFAULT_VIEW_PREFS };
    return {
      mode: isLayoutMode(parsed.mode) ? parsed.mode : DEFAULT_VIEW_PREFS.mode,
      thumbSize: isThumbSize(parsed.thumbSize) ? parsed.thumbSize : DEFAULT_VIEW_PREFS.thumbSize,
    };
  } catch {
    return { ...DEFAULT_VIEW_PREFS };
  }
}

/** 保存视图偏好；存储失败（隐私模式/配额）不影响当前会话交互。 */
export function saveViewPrefs(
  scope: AssetScope,
  projectId: number | null | undefined,
  prefs: AssetViewPrefs,
  storage?: PrefsStorage | null,
): void {
  const target = resolveStorage(storage);
  if (!target) return;
  try {
    target.setItem(viewPrefsStorageKey(scope, projectId), JSON.stringify({ mode: prefs.mode, thumbSize: prefs.thumbSize }));
  } catch {
    // 忽略存储异常：偏好仅在本次会话内生效。
  }
}

/** 列表视图下缩略图为固定行高列，不适用缩略图大小调节。 */
export function supportsThumbSize(mode: AssetLayoutMode): boolean {
  return mode === "grid" || mode === "masonry";
}

export function thumbMinTilePx(size: AssetThumbSize): number {
  return (THUMB_SIZE_OPTIONS.find(option => option.value === size) ?? THUMB_SIZE_OPTIONS[1]).minTilePx;
}

/** 紧凑抽屉宽度有限，瀑布流自动回落为 2 列网格以免退化成单列。 */
export function resolveEffectiveLayoutMode(mode: AssetLayoutMode, compact: boolean): AssetLayoutMode {
  if (compact && mode === "masonry") return "grid";
  return mode;
}

const VALID_ASSET_SORTS: ReadonlySet<string> = new Set<AssetSort>([
  "recent",
  "updated_desc",
  "updated_asc",
  "created_desc",
  "created_asc",
  "name_asc",
  "name_desc",
  "size_desc",
  "size_asc",
]);

/** 校验并解析排序命令值，非法输入返回 null。 */
export function parseAssetSort(value: unknown): AssetSort | null {
  return typeof value === "string" && VALID_ASSET_SORTS.has(value) ? (value as AssetSort) : null;
}

// ------------------------------------------------------------------ 多选集合（不可变更新）

export function toggleSelection(selected: ReadonlySet<string>, id: string): Set<string> {
  const next = new Set(selected);
  if (next.has(id)) next.delete(id);
  else next.add(id);
  return next;
}

export function removeFromSelection(selected: ReadonlySet<string>, id: string): Set<string> {
  if (!selected.has(id)) return new Set(selected);
  const next = new Set(selected);
  next.delete(id);
  return next;
}

export function addToSelection(selected: ReadonlySet<string>, ids: Iterable<string>): Set<string> {
  const next = new Set(selected);
  for (const id of ids) {
    if (id) next.add(id);
  }
  return next;
}

export function isAllSelected(selected: ReadonlySet<string>, ids: ReadonlyArray<string>): boolean {
  if (ids.length === 0) return false;
  return ids.every(id => selected.has(id));
}

/** 全选当前已加载项；若当前已加载项全部选中，再次触发只取消这些项（保留其他页的选择）。 */
export function toggleSelectAll(selected: ReadonlySet<string>, ids: ReadonlyArray<string>): Set<string> {
  const next = new Set(selected);
  if (isAllSelected(selected, ids)) {
    for (const id of ids) next.delete(id);
  } else {
    for (const id of ids) next.add(id);
  }
  return next;
}
