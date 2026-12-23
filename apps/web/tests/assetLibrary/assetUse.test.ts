import { describe, expect, it } from "vitest";
import { applyRecordedUse, compareRecentAssets } from "@/components/assetLibrary/assetUse";
import type { AssetView } from "@/components/assetLibrary/types";

function asset(overrides: Partial<AssetView> = {}): AssetView {
  return {
    id: "asset-1",
    scope: "project",
    ownerUserId: 1,
    projectId: 7,
    origin: "upload",
    mediaType: "text",
    name: "note.txt",
    mimeType: "text/plain",
    sizeBytes: 12,
    width: null,
    height: null,
    durationMs: null,
    folderId: null,
    tags: [],
    favorite: false,
    curated: true,
    version: 1,
    createdAt: "2026-12-20T12:00:00Z",
    updatedAt: "2026-12-20T12:00:00Z",
    lastUsedAt: null,
    sha256: null,
    hasThumbnail: false,
    hasPreview: false,
    sourceAssetId: null,
    sourceVersion: null,
    sourceProjectId: null,
    generationTaskId: null,
    generationMeta: null,
    hasWorkflow: false,
    contentPath: "/api/asset-library/assets/asset-1/content",
    thumbnailPath: null,
    previewPath: null,
    capabilities: {
      canEdit: true,
      canDelete: true,
      canCurate: true,
      canCopyToProject: false,
      canUpdateFromSource: false,
    },
    ...overrides,
  };
}

describe("assetUse", () => {
  it("普通视图只更新对应素材的 lastUsedAt，不改变顺序或原数组", () => {
    const a = asset({ id: "a" });
    const b = asset({ id: "b" });
    const items = [a, b];
    const next = applyRecordedUse(items, { id: "b", lastUsedAt: "2026-12-23T10:00:00Z" }, "library");
    expect(next.map(item => item.id)).toEqual(["a", "b"]);
    expect(next[0]).toBe(a);
    expect(next[1]?.lastUsedAt).toBe("2026-12-23T10:00:00Z");
    expect(b.lastUsedAt).toBeNull();
    expect(items[1]?.lastUsedAt).toBeNull();
  });

  it("最近使用视图按 lastUsedAt DESC NULLS LAST 重排，未使用项再按 updatedAt DESC/id ASC", () => {
    const a = asset({ id: "a", lastUsedAt: "2026-12-22T10:00:00Z" });
    const b = asset({ id: "b", updatedAt: "2026-12-23T08:00:00Z" });
    const c = asset({ id: "c", lastUsedAt: "2026-12-22T11:00:00Z" });
    const d = asset({ id: "d", updatedAt: "2026-12-23T09:00:00Z" });
    const next = applyRecordedUse([a, b, c, d], { id: "b", lastUsedAt: "2026-12-23T10:00:00Z" }, "recent");
    expect(next.map(item => item.id)).toEqual(["b", "c", "a", "d"]);
    expect(next[0]?.lastUsedAt).toBe("2026-12-23T10:00:00Z");
  });

  it("最近使用排序对缺失/非法时间回落到更新时间和 id，且不修改未匹配项", () => {
    expect(
      compareRecentAssets(
        asset({ id: "b", updatedAt: "2026-12-20T00:00:00Z" }),
        asset({ id: "a", updatedAt: "2026-12-20T00:00:00Z" }),
      ),
    ).toBeGreaterThan(0);
    const items = [asset({ id: "a" }), asset({ id: "b" })];
    const next = applyRecordedUse(items, { id: "missing", lastUsedAt: "2026-12-23T10:00:00Z" }, "recent");
    expect(next).toEqual(items);
    expect(next).not.toBe(items);
  });
});
