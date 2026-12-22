import { describe, expect, it } from "vitest";
import {
  AssetBatchValidationError,
  batchActionLabel,
  buildBatchRequest,
  dedupeAssetIds,
  normalizeBatchTags,
  shouldRemoveAfterBatchItem,
  summarizeBatchResult,
} from "@/components/assetLibrary/assetBatch";
import type { AssetView, BatchResult } from "@/components/assetLibrary/types";

function asset(overrides: Partial<AssetView> = {}): AssetView {
  return {
    id: "a1",
    scope: "project",
    ownerUserId: 1,
    projectId: 5,
    origin: "upload",
    mediaType: "image",
    name: "角色设定.png",
    mimeType: "image/png",
    sizeBytes: 10,
    width: 100,
    height: 80,
    durationMs: null,
    folderId: null,
    tags: [],
    favorite: false,
    curated: false,
    version: 1,
    createdAt: "2026-12-20T00:00:00Z",
    updatedAt: "2026-12-20T00:00:00Z",
    sha256: null,
    hasThumbnail: false,
    hasPreview: false,
    sourceAssetId: null,
    sourceVersion: null,
    sourceProjectId: null,
    generationTaskId: null,
    generationMeta: null,
    hasWorkflow: false,
    contentPath: "k",
    thumbnailPath: null,
    previewPath: null,
    capabilities: { canEdit: true, canDelete: true, canCurate: true, canCopyToProject: true, canUpdateFromSource: false },
    ...overrides,
  };
}

describe("assetBatch request building", () => {
  it("去重并保持首次出现顺序，拒绝空选择与重复上限溢出", () => {
    expect(dedupeAssetIds(["b", "a", "b", " c ", ""])).toEqual(["b", "a", "c"]);
    expect(() => buildBatchRequest("favorite", [], { scope: "personal" })).toThrow(AssetBatchValidationError);
    const tooMany = Array.from({ length: 101 }, (_, i) => `id-${i}`);
    expect(() => buildBatchRequest("favorite", tooMany, { scope: "personal" })).toThrow(/最多/);
  });

  it("项目库请求固定携带 scope 与 projectId，个人库不携带 projectId", () => {
    const project = buildBatchRequest("favorite", ["a", "a", "b"], { scope: "project", projectId: 12 });
    expect(project).toEqual({ action: "favorite", scope: "project", projectId: 12, assetIds: ["a", "b"] });
    const personal = buildBatchRequest("unfavorite", ["x"], { scope: "personal", projectId: 12 });
    expect(personal).toEqual({ action: "unfavorite", scope: "personal", assetIds: ["x"] });
    expect(() => buildBatchRequest("favorite", ["a"], { scope: "project", projectId: null })).toThrow(/项目/);
  });

  it("移动必须显式指定 folderId，根目录归一为 null", () => {
    expect(() => buildBatchRequest("move", ["a"], { scope: "personal" })).toThrow(AssetBatchValidationError);
    expect(buildBatchRequest("move", ["a"], { scope: "personal" }, { folderId: "   " })).toEqual({
      action: "move",
      scope: "personal",
      assetIds: ["a"],
      payload: { folderId: null },
    });
    expect(buildBatchRequest("move", ["a"], { scope: "project", projectId: 2 }, { folderId: "root" }).payload).toEqual({
      folderId: null,
    });
    expect(buildBatchRequest("move", ["a"], { scope: "project", projectId: 2 }, { folderId: " f-1 " }).payload).toEqual({
      folderId: "f-1",
    });
  });

  it("标签归一化去 #、空白与重复项，并拒绝非法标签", () => {
    expect(normalizeBatchTags("#角色, 场景，角色\n  #道具 ,, ")).toEqual(["角色", "场景", "道具"]);
    expect(normalizeBatchTags([" #A ", "a", "B"])).toEqual(["A", "a", "B"]);
    expect(() => normalizeBatchTags(" , # , ")).toThrow(AssetBatchValidationError);
    expect(() => normalizeBatchTags("x".repeat(49))).toThrow(/48/);
    expect(() => normalizeBatchTags(["ok", "bad\u0007tag"])).toThrow(AssetBatchValidationError);
    const many = Array.from({ length: 33 }, (_, i) => `t${i}`);
    expect(() => normalizeBatchTags(many)).toThrow(/32/);
  });

  it("增删标签必须携带归一化后的非空 tags，删除必须显式 confirm", () => {
    expect(buildBatchRequest("addTags", ["a"], { scope: "personal" }, { tags: [" #角色 ", "角色", "场景"] })).toEqual({
      action: "addTags",
      scope: "personal",
      assetIds: ["a"],
      payload: { tags: ["角色", "场景"] },
    });
    expect(() => buildBatchRequest("removeTags", ["a"], { scope: "personal" }, { tags: " # , " })).toThrow(
      AssetBatchValidationError,
    );
    expect(() => buildBatchRequest("delete", ["a"], { scope: "personal" })).toThrow(/确认/);
    // #39：批量删除必须逐项带一次性确认令牌与期望版本，不再存在仅凭 confirm=true 的旁路。
    expect(() => buildBatchRequest("delete", ["a"], { scope: "personal" }, { confirmed: true })).toThrow(/确认令牌/);
    const deleteItems = [{ id: "a", expectedVersion: 3, confirmationToken: "tok-a" }];
    expect(
      buildBatchRequest("delete", ["a"], { scope: "personal" }, { confirmed: true, deleteItems }).payload,
    ).toEqual({ confirm: true, items: deleteItems });
    expect(() =>
      buildBatchRequest("delete", ["a", "b"], { scope: "personal" }, { confirmed: true, deleteItems }),
    ).toThrow(/确认令牌/);
    expect(() =>
      buildBatchRequest(
        "delete",
        ["a"],
        { scope: "personal" },
        { confirmed: true, deleteItems: [{ id: "a", expectedVersion: 3, confirmationToken: " " }] },
      ),
    ).toThrow(/不完整/);
    expect(() => buildBatchRequest("delete", ["a"], { scope: "personal" }, { confirmed: false })).toThrow(/确认/);
    expect(() => buildBatchRequest("rename" as never, ["a"], { scope: "personal" })).toThrow(AssetBatchValidationError);
  });
});

describe("assetBatch outcome", () => {
  it("把逐项结果整理成可辨认的成功/失败报告，失败项保留名称与错误码", () => {
    const result: BatchResult = {
      total: 3,
      succeeded: 1,
      failed: 2,
      results: [
        { id: "a", ok: true, asset: asset({ id: "a" }) },
        { id: "b", ok: false, error: { status: 404, code: "SCOPE_MISMATCH", message: "素材不属于当前素材库" } },
        { id: "c", ok: false, error: { status: 409, code: "VERSION_CONFLICT", message: "素材已被其他操作修改，请刷新后重试" } },
      ],
    };
    const report = summarizeBatchResult("favorite", result, { a: "A.png", b: "B.png" });
    expect(report.action).toBe("favorite");
    expect(report.total).toBe(3);
    expect(report.succeeded).toBe(1);
    expect(report.failed).toEqual([
      { id: "b", name: "B.png", status: 404, code: "SCOPE_MISMATCH", message: "素材不属于当前素材库" },
      { id: "c", name: "c", status: 409, code: "VERSION_CONFLICT", message: "素材已被其他操作修改，请刷新后重试" },
    ]);
  });

  it("部分失败与全部成功给出不同提示，单项操作名可读", () => {
    const okReport = summarizeBatchResult(
      "addTags",
      { total: 2, succeeded: 2, failed: 0, results: [{ id: "a", ok: true, asset: asset() }, { id: "b", ok: true, asset: asset() }] },
      {},
    );
    const partial = summarizeBatchResult(
      "delete",
      { total: 2, succeeded: 1, failed: 1, results: [{ id: "a", ok: true }, { id: "b", ok: false, error: { status: 403, code: "FORBIDDEN", message: "无权限" } }] },
      {},
    );
    expect(batchActionLabel("favorite")).toBe("收藏");
    expect(batchActionLabel("unfavorite")).toBe("取消收藏");
    expect(batchActionLabel("move")).toBe("移动");
    expect(batchActionLabel("addTags")).toBe("添加标签");
    expect(batchActionLabel("removeTags")).toBe("移除标签");
    expect(batchActionLabel("delete")).toBe("删除");
    expect(partial.failed[0].name).toBe("b");
    expect(partial.failed[0].message).toBe("无权限");
    expect(okReport.failed).toEqual([]);
    expect(partial.succeeded).toBe(1);
  });

  it("按当前视图与文件夹筛选决定成功项是否应移出列表", () => {
    const moved = asset({ id: "m", folderId: "f-2" });
    expect(shouldRemoveAfterBatchItem(asset(), "delete", true, { activeView: "library", folderFilter: "all" })).toBe(true);
    expect(shouldRemoveAfterBatchItem(asset(), "delete", false, { activeView: "library", folderFilter: "all" })).toBe(false);
    expect(
      shouldRemoveAfterBatchItem(asset({ favorite: false }), "unfavorite", true, { activeView: "favorites", folderFilter: "all" }),
    ).toBe(true);
    expect(
      shouldRemoveAfterBatchItem(asset({ favorite: true }), "favorite", true, { activeView: "favorites", folderFilter: "all" }),
    ).toBe(false);
    expect(shouldRemoveAfterBatchItem(moved, "move", true, { activeView: "library", folderFilter: "f-1" })).toBe(true);
    expect(shouldRemoveAfterBatchItem(moved, "move", true, { activeView: "library", folderFilter: "f-2" })).toBe(false);
    expect(shouldRemoveAfterBatchItem(asset({ folderId: "f-1" }), "move", true, { activeView: "library", folderFilter: "root" })).toBe(true);
    expect(shouldRemoveAfterBatchItem(asset({ folderId: null }), "move", true, { activeView: "library", folderFilter: "root" })).toBe(false);
    expect(shouldRemoveAfterBatchItem(moved, "addTags", true, { activeView: "library", folderFilter: "f-1" })).toBe(false);
  });
});
