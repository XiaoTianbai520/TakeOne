import { describe, expect, it } from "vitest";
import {
  DEFAULT_VIEW_PREFS,
  THUMB_SIZE_OPTIONS,
  addToSelection,
  isAllSelected,
  loadViewPrefs,
  parseAssetSort,
  removeFromSelection,
  resolveEffectiveLayoutMode,
  saveViewPrefs,
  supportsThumbSize,
  thumbMinTilePx,
  toggleSelectAll,
  toggleSelection,
  viewPrefsStorageKey,
} from "@/components/assetLibrary/assetWorkspace";

function memoryStorage(initial: Record<string, string> = {}) {
  const data = new Map(Object.entries(initial));
  return {
    data,
    getItem(key: string) {
      return data.has(key) ? (data.get(key) as string) : null;
    },
    setItem(key: string, value: string) {
      data.set(key, value);
    },
  };
}

describe("assetWorkspace view prefs", () => {
  it("无存储或损坏数据时回落到默认视图偏好", () => {
    const storage = memoryStorage({ [viewPrefsStorageKey("personal", null)]: "{not-json" });
    expect(loadViewPrefs("personal", null, storage)).toEqual(DEFAULT_VIEW_PREFS);
    expect(loadViewPrefs("personal", null, null)).toEqual(DEFAULT_VIEW_PREFS);
    expect(loadViewPrefs("project", 7, null)).toEqual(DEFAULT_VIEW_PREFS);
  });

  it("非法模式或尺寸逐项回落，不污染有效字段", () => {
    const storage = memoryStorage({
      [viewPrefsStorageKey("project", 9)]: JSON.stringify({ mode: "list", thumbSize: "huge" }),
      [viewPrefsStorageKey("project", 10)]: JSON.stringify({ mode: "carousel", thumbSize: "lg" }),
    });
    expect(loadViewPrefs("project", 9, storage)).toEqual({ mode: "list", thumbSize: DEFAULT_VIEW_PREFS.thumbSize });
    expect(loadViewPrefs("project", 10, storage)).toEqual({ mode: "grid", thumbSize: "lg" });
  });

  it("不同作用域与项目隔离保存视图偏好", () => {
    const storage = memoryStorage();
    saveViewPrefs("project", 3, { mode: "masonry", thumbSize: "lg" }, storage);
    saveViewPrefs("project", 4, { mode: "list", thumbSize: "sm" }, storage);
    saveViewPrefs("personal", null, { mode: "grid", thumbSize: "sm" }, storage);
    expect(loadViewPrefs("project", 3, storage)).toEqual({ mode: "masonry", thumbSize: "lg" });
    expect(loadViewPrefs("project", 4, storage)).toEqual({ mode: "list", thumbSize: "sm" });
    expect(loadViewPrefs("personal", null, storage)).toEqual({ mode: "grid", thumbSize: "sm" });
    expect(viewPrefsStorageKey("project", 3)).not.toBe(viewPrefsStorageKey("personal", 3));
    expect(viewPrefsStorageKey("project", null)).toBe(viewPrefsStorageKey("project", null));
  });

  it("存储抛错时不阻塞交互", () => {
    const broken = {
      getItem() {
        throw new Error("blocked");
      },
      setItem() {
        throw new Error("quota");
      },
    };
    expect(loadViewPrefs("personal", null, broken)).toEqual(DEFAULT_VIEW_PREFS);
    expect(() => saveViewPrefs("personal", null, { mode: "list", thumbSize: "sm" }, broken)).not.toThrow();
  });

  it("缩略图大小只适用于网格与瀑布流，并提供递增的列宽", () => {
    expect(THUMB_SIZE_OPTIONS.map(item => item.value)).toEqual(["sm", "md", "lg"]);
    expect(supportsThumbSize("grid")).toBe(true);
    expect(supportsThumbSize("masonry")).toBe(true);
    expect(supportsThumbSize("list")).toBe(false);
    expect(thumbMinTilePx("sm")).toBeLessThan(thumbMinTilePx("md"));
    expect(thumbMinTilePx("md")).toBeLessThan(thumbMinTilePx("lg"));
  });
});

describe("assetWorkspace selection", () => {
  it("切换单项选择返回新集合", () => {
    const base = new Set<string>(["a"]);
    const added = toggleSelection(base, "b");
    expect([...base]).toEqual(["a"]);
    expect([...added]).toEqual(["a", "b"]);
    expect([...toggleSelection(added, "a")]).toEqual(["b"]);
  });

  it("全选当前已加载项，再次触发则仅取消这些项", () => {
    const pageOne = ["a", "b", "c"];
    expect(isAllSelected(new Set(), pageOne)).toBe(false);
    expect(isAllSelected(new Set(["a"]), [])).toBe(false);
    const all = toggleSelectAll(new Set(["x"]), pageOne);
    expect(isAllSelected(all, pageOne)).toBe(true);
    expect([...all].sort()).toEqual(["a", "b", "c", "x"]);
    const partial = toggleSelectAll(new Set(["a", "b"]), pageOne);
    expect([...partial].sort()).toEqual(["a", "b", "c"]);
    expect([...toggleSelectAll(partial, pageOne)]).toEqual([]);
  });

  it("批量追加、单项移除与清理不存在的选中项", () => {
    const selected = addToSelection(new Set(["a"]), ["b", "c", "a", ""]);
    expect([...selected].sort()).toEqual(["a", "b", "c"]);
    expect([...removeFromSelection(selected, "b")].sort()).toEqual(["a", "c"]);
  });
});

describe("assetWorkspace compact layout & sort parsing", () => {
  it("紧凑抽屉模式下 masonry 回落为 grid，避免退化成单列", () => {
    expect(resolveEffectiveLayoutMode("grid", false)).toBe("grid");
    expect(resolveEffectiveLayoutMode("masonry", false)).toBe("masonry");
    expect(resolveEffectiveLayoutMode("list", false)).toBe("list");
    expect(resolveEffectiveLayoutMode("masonry", true)).toBe("grid");
    expect(resolveEffectiveLayoutMode("grid", true)).toBe("grid");
    expect(resolveEffectiveLayoutMode("list", true)).toBe("list");
  });

  it("仅接受合法排序值，非法输入返回 null", () => {
    expect(parseAssetSort("recent")).toBe("recent");
    expect(parseAssetSort("updated_desc")).toBe("updated_desc");
    expect(parseAssetSort("created_asc")).toBe("created_asc");
    expect(parseAssetSort("name_asc")).toBe("name_asc");
    expect(parseAssetSort("size_desc")).toBe("size_desc");
    expect(parseAssetSort("unknown_desc")).toBeNull();
    expect(parseAssetSort(123)).toBeNull();
  });
});
