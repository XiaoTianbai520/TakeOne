import fs from "node:fs";
import { fileURLToPath } from "node:url";
import { describe, expect, it } from "vitest";
import {
  classifyDeleteFailure,
  deleteAssociationRows,
  deleteCanConfirm,
  deleteConfirmHeadline,
  deleteConfirmHint,
  deleteFailureMessage,
  deleteReferenceRows,
  deleteScopeLabel,
  isDeleteConfirmationExpired,
  type AssetDeleteImpact,
} from "@/components/assetLibrary/assetDelete";

function impact(overrides: Partial<AssetDeleteImpact> = {}): AssetDeleteImpact {
  return {
    assetId: "11111111-1111-4111-8111-111111111111",
    token: "token-1",
    expectedVersion: 3,
    expiresAt: "2026-12-23T01:10:00Z",
    expiresInSeconds: 600,
    target: {
      id: "11111111-1111-4111-8111-111111111111",
      name: "分镜参考图",
      mediaType: "image",
      mimeType: "image/png",
      scope: "project",
      projectId: 7,
      folderId: null,
      version: 3,
      sizeBytes: 2048,
    },
    associations: {
      copies: { count: 2 },
      creativeProfiles: { count: 1 },
      savedWorkflows: { count: 0 },
      curation: { pendingSuggestions: 2, decisions: 1 },
    },
    references: {
      canvases: {
        count: 1,
        items: [{ canvasId: "c1", canvasName: "分镜草稿", nodeCount: 2, nodeIds: ["n1", "n2"] }],
      },
      conversations: { sessionCount: 2, messageCount: 3, ownMessageCount: 1 },
      compositions: { activeCount: 0, totalCount: 1 },
      curationAnalysis: { runningCount: 0, pendingCount: 1 },
    },
    blocking: [],
    canDelete: true,
    recoverable: false,
    notice: "删除后不可恢复；解除关联不会删除素材，项目副本、画布与历史对话中的引用会保留，但不再随原件更新。",
    ...overrides,
  };
}

const NOW = Date.parse("2026-12-23T01:00:00Z");

describe("删除确认影响说明（纯逻辑）", () => {
  it("按作用域给出安全的目标称谓与标题", () => {
    expect(deleteScopeLabel("personal")).toBe("个人素材");
    expect(deleteScopeLabel("project")).toBe("项目素材");
    expect(deleteScopeLabel("weird")).toBe("素材");
    expect(deleteConfirmHeadline(impact())).toBe("确定删除项目素材「分镜参考图」？");
    expect(deleteConfirmHeadline(impact({ target: { ...impact().target, scope: "personal" } }))).toBe(
      "确定删除个人素材「分镜参考图」？",
    );
  });

  it("关联影响逐项列出数量与保护说明（含 0 值）", () => {
    const rows = deleteAssociationRows(impact());
    const byKey = Object.fromEntries(rows.map(row => [row.key, row]));
    expect(Object.keys(byKey)).toEqual(["copies", "creativeProfiles", "savedWorkflows", "curation"]);
    expect(byKey.copies.value).toBe("2 份");
    expect(byKey.copies.hint).toContain("不会删除副本");
    expect(byKey.creativeProfiles.value).toBe("1 个");
    expect(byKey.creativeProfiles.hint).toContain("解除关联不会删除素材");
    expect(byKey.savedWorkflows.value).toBe("0 次复用");
    expect(byKey.curation.value).toContain("待定建议 2 条");
    expect(byKey.curation.value).toContain("人工决定 1 条");
    expect(byKey.curation.hint).toContain("失效");
  });

  it("引用影响只展示安全聚合：画布节点、历史对话计数与进行中状态", () => {
    const rows = deleteReferenceRows(impact());
    const byKey = Object.fromEntries(rows.map(row => [row.key, row]));
    expect(byKey.canvases.value).toBe("1 个画布 · 2 个节点");
    expect(byKey.canvases.hint).toContain("分镜草稿");
    expect(byKey.conversations.value).toBe("2 个会话 · 3 条消息");
    expect(byKey.conversations.hint).toContain("本人 1 条");
    expect(byKey.conversations.hint).toContain("不包含他人私有内容");
    expect(byKey.compositions.value).toBe("1 条（进行中 0 条）");
    expect(byKey.curationAnalysis.value).toContain("待授权 1 条");
    expect(byKey.curationAnalysis.value).toContain("进行中 0 条");
  });

  it("画布与对话为 0 时仍给出明确零值", () => {
    const empty = impact({
      references: {
        canvases: { count: 0, items: [] },
        conversations: { sessionCount: 0, messageCount: 0, ownMessageCount: 0 },
        compositions: { activeCount: 0, totalCount: 0 },
        curationAnalysis: { runningCount: 0, pendingCount: 0 },
      },
    });
    const byKey = Object.fromEntries(deleteReferenceRows(empty).map(row => [row.key, row]));
    expect(byKey.canvases.value).toBe("0 个画布");
    expect(byKey.canvases.hint).toBeUndefined();
    expect(byKey.conversations.value).toBe("0 个会话 · 0 条消息");
    expect(byKey.compositions.value).toBe("0 条（进行中 0 条）");
  });

  it("存在进行中任务时禁止确认，并把阻塞原因作为提示", () => {
    const blocked = impact({
      blocking: [{ code: "ACTIVE_COMPOSITION", message: "该素材正被进行中的合成任务使用，请等待任务结束后再删除" }],
      canDelete: false,
    });
    expect(deleteCanConfirm(blocked, false, NOW)).toBe(false);
    expect(deleteConfirmHint(blocked, false, NOW)).toContain("进行中的合成任务");
    expect(deleteCanConfirm(impact(), false, NOW)).toBe(true);
    expect(deleteConfirmHint(impact(), false, NOW)).toBe("");
  });

  it("确认过期后禁止确认；过期边界为 expiresAt <= now", () => {
    const fresh = impact({ expiresAt: "2026-12-23T01:00:01Z" });
    expect(isDeleteConfirmationExpired(fresh, NOW)).toBe(false);
    expect(deleteCanConfirm(fresh, false, NOW)).toBe(true);
    const boundary = impact({ expiresAt: "2026-12-23T01:00:00Z" });
    expect(isDeleteConfirmationExpired(boundary, NOW)).toBe(true);
    expect(deleteCanConfirm(boundary, false, NOW)).toBe(false);
    expect(deleteConfirmHint(boundary, false, NOW)).toContain("过期");
    expect(isDeleteConfirmationExpired(impact({ expiresAt: "not-a-date" }), NOW)).toBe(true);
  });

  it("忙碌时禁止再次确认与关闭", () => {
    expect(deleteCanConfirm(impact(), true, NOW)).toBe(false);
    expect(deleteConfirmHint(impact(), true, NOW)).toContain("正在删除");
  });

  it("区分版本冲突、令牌失效、进行中阻塞与素材已删除", () => {
    const error = (status: number, code: string) => ({
      response: { status, data: { code: status, message: "服务端消息", data: { code } } },
    });
    expect(classifyDeleteFailure(error(409, "VERSION_CONFLICT"))).toBe("stale");
    expect(classifyDeleteFailure(error(409, "DELETE_CONFIRMATION_EXPIRED"))).toBe("stale");
    expect(classifyDeleteFailure(error(409, "DELETE_CONFIRMATION_CONSUMED"))).toBe("stale");
    expect(classifyDeleteFailure(error(404, "DELETE_CONFIRMATION_INVALID"))).toBe("stale");
    expect(classifyDeleteFailure(error(409, "ASSET_IN_USE"))).toBe("blocked");
    expect(classifyDeleteFailure(error(404, "ASSET_NOT_FOUND"))).toBe("gone");
    expect(classifyDeleteFailure(new Error("boom"))).toBe("other");

    expect(deleteFailureMessage(error(409, "VERSION_CONFLICT"), "回退")).toContain("刷新影响说明");
    expect(deleteFailureMessage(error(409, "DELETE_CONFIRMATION_EXPIRED"), "回退")).toContain("重新确认");
    expect(deleteFailureMessage(error(409, "ASSET_IN_USE"), "回退")).toContain("进行中");
    expect(deleteFailureMessage(error(404, "ASSET_NOT_FOUND"), "回退")).toContain("已不存在");
    expect(deleteFailureMessage(new Error("boom"), "回退")).toBe("boom");
    expect(deleteFailureMessage({}, "回退")).toBe("回退");
  });
});

function source(relative: string): string {
  return fs.readFileSync(fileURLToPath(new URL(relative, import.meta.url)), "utf8").replace(/\r\n/g, "\n");
}

describe("删除确认弹窗接线（单删与批量删除）", () => {
  const preview = source("../../src/components/assetLibrary/assetPreviewDialog.vue");
  const view = source("../../src/components/assetLibrary/assetLibraryView.vue");
  const dialog = source("../../src/components/assetLibrary/assetDeleteDialog.vue");
  const api = source("../../src/components/assetLibrary/api.ts");

  it("预览与批量删除都打开影响说明弹窗，不再用旧确认框直接删除", () => {
    expect(preview).toContain("<assetDeleteDialog");
    expect(preview).toContain('v-model="deleteDialogOpen"');
    expect(preview).not.toMatch(/ElMessageBox\.confirm\(`确定删除素材/);
    expect(view).toContain("<assetDeleteDialog");
    expect(view).toContain("runBatchDelete");
    expect(view).toContain("deleteDialogOpen");
    expect(view).not.toContain('executeBatch("delete"');
  });

  it("弹窗先取影响说明，再携带一次性令牌确认；取消走 cancel 接口", () => {
    expect(dialog).toContain("preflightDeleteAsset(id)");
    expect(dialog).toContain("deleteAsset(impact.assetId, impact.expectedVersion, impact.token)");
    expect(dialog).toContain("cancelDeleteConfirmation(");
    expect(api).toContain("/delete-confirmation");
    expect(api).toContain("/cancel");
    expect(api).toContain("confirmationToken");
  });

  it("弹窗展示目标、关联、引用影响与取消，忙碌时禁用关闭与确认", () => {
    expect(dialog).toContain('data-testid="asset-delete-impact"');
    expect(dialog).toContain('data-testid="asset-delete-associations"');
    expect(dialog).toContain('data-testid="asset-delete-references"');
    expect(dialog).toContain('data-testid="asset-delete-cancel"');
    expect(dialog).toContain('data-testid="asset-delete-confirm"');
    expect(dialog).toContain(':disabled="busy"');
    expect(dialog).toContain(':disabled="!canConfirm"');
    expect(dialog).toMatch(/if \(busy\.value\) return;/);
    expect(dialog).toContain("deleteFailureMessage");
    expect(dialog).toContain("deleteCanConfirm");
  });
});
