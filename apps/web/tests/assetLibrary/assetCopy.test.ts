import { describe, expect, it } from "vitest";
import {
  beginCopyOperation,
  beginUpdateOperation,
  buildCopyRequest,
  buildUpdateRequest,
  copyErrorAction,
  copyProvenance,
  copyResultMessage,
  copyShareSummary,
  copyTargetProjects,
  evaluateUpdateSource,
  newIdempotencyKey,
  retargetCopyOperation,
  retargetUpdateOperation,
  updateErrorAction,
  updateResultMessage,
  type AssetCopyProject,
} from "@/components/assetLibrary/assetCopy";
import type { AssetView } from "@/components/assetLibrary/types";

function asset(overrides: Partial<AssetView> = {}): AssetView {
  return {
    id: "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
    scope: "project",
    ownerUserId: 1,
    projectId: 7,
    origin: "copy",
    status: "ready",
    mediaType: "image",
    name: "角色.png",
    mimeType: "image/png",
    sizeBytes: 2048,
    width: 512,
    height: 512,
    durationMs: null,
    folderId: null,
    tags: [],
    favorite: false,
    curated: false,
    version: 1,
    createdAt: "2026-12-20T10:00:00Z",
    updatedAt: "2026-12-20T10:00:00Z",
    sha256: null,
    hasThumbnail: true,
    hasPreview: false,
    sourceAssetId: null,
    sourceVersion: null,
    sourceProjectId: null,
    sourceScope: null,
    sharedByUserId: null,
    sharedByName: null,
    sharedAt: null,
    generationTaskId: null,
    generationMeta: null,
    hasWorkflow: false,
    contentPath: "projects/7/assets/x",
    thumbnailPath: null,
    previewPath: null,
    capabilities: {
      canEdit: true,
      canDelete: true,
      canCurate: true,
      canCopyToProject: true,
      canUpdateFromSource: false,
    },
    ...overrides,
  };
}

function copyAsset(overrides: Partial<AssetView> = {}): AssetView {
  return asset({
    origin: "copy",
    version: 3,
    sourceAssetId: "ssssssss-ssss-4sss-8sss-ssssssssssss",
    sourceVersion: 2,
    sourceProjectId: null,
    sourceScope: "personal",
    sharedByUserId: 11,
    sharedByName: "林小满",
    sharedAt: "2026-12-21T08:30:00Z",
    ...overrides,
  });
}

function sourceAsset(overrides: Partial<AssetView> = {}): AssetView {
  return asset({
    id: "ssssssss-ssss-4sss-8sss-ssssssssssss",
    scope: "personal",
    projectId: null,
    origin: "upload",
    ownerUserId: 11,
    version: 2,
    sizeBytes: 8192,
    ...overrides,
  });
}

describe("assetCopy 目标项目筛选", () => {
  const projects: AssetCopyProject[] = [
    { id: 1, name: "主项目", role: "owner" },
    { id: 2, name: "协作项目", role: "manager" },
    { id: 3, name: "编辑项目", role: "editor" },
    { id: 4, name: "只读项目", role: "viewer" },
    { id: 5, name: "访客项目", role: "guest" },
    { id: 6, name: "无角色项目" },
    { id: 7, name: "当前项目", role: "owner" },
    { id: 1, name: "重复项目", role: "owner" },
    { id: 0, name: "非法项目", role: "owner" },
    { id: -3, name: "负项目", role: "owner" },
  ];

  it("只保留可写的 owner/manager/editor 项目并去重、保持顺序", () => {
    const targets = copyTargetProjects(projects, null);
    expect(targets.map((p) => p.id)).toEqual([1, 2, 3, 7]);
    expect(targets.map((p) => p.name)).toEqual(["主项目", "协作项目", "编辑项目", "当前项目"]);
  });

  it("排除来源项目自身（项目素材不能复制回同一项目）", () => {
    expect(copyTargetProjects(projects, 7).map((p) => p.id)).toEqual([1, 2, 3]);
    expect(copyTargetProjects(projects, 2).map((p) => p.id)).toEqual([1, 3, 7]);
  });

  it("角色大小写不敏感，非法输入返回空数组", () => {
    expect(
      copyTargetProjects(
        [
          { id: 1, name: "大写", role: "OWNER" },
          { id: 2, name: "空格", role: " Editor " },
        ],
        null,
      ).map((p) => p.id),
    ).toEqual([1, 2]);
    expect(copyTargetProjects([], null)).toEqual([]);
    expect(copyTargetProjects(null as unknown as AssetCopyProject[], null)).toEqual([]);
    expect(copyTargetProjects(undefined as unknown as AssetCopyProject[], null)).toEqual([]);
  });

  it("不修改入参", () => {
    const snapshot = JSON.stringify(projects);
    copyTargetProjects(projects, 1);
    expect(JSON.stringify(projects)).toBe(snapshot);
  });
});

describe("assetCopy 幂等键与复制操作", () => {
  it("newIdempotencyKey 生成非空、≤128、互不相同的键", () => {
    const keys = new Set<string>();
    for (let i = 0; i < 20; i += 1) {
      const key = newIdempotencyKey("copy");
      expect(key.startsWith("copy-")).toBe(true);
      expect(key.length).toBeLessThanOrEqual(128);
      expect(key.trim()).toBe(key);
      keys.add(key);
    }
    expect(keys.size).toBe(20);
    expect(newIdempotencyKey().length).toBeLessThanOrEqual(128);
  });

  it("一次复制操作只生成一个幂等键；目标不变时沿用", () => {
    let count = 0;
    const keyFactory = () => `copy-key-${(count += 1)}`;
    const op = beginCopyOperation({ sourceAssetId: "asset-1", keyFactory });
    expect(op).toEqual({ sourceAssetId: "asset-1", targetProjectId: null, idempotencyKey: "copy-key-1" });
    const selected = retargetCopyOperation(op, 3, keyFactory);
    expect(selected).toEqual({ sourceAssetId: "asset-1", targetProjectId: 3, idempotencyKey: "copy-key-2" });
    const again = retargetCopyOperation(selected, 3, keyFactory);
    expect(again).toBe(selected);
    expect(count).toBe(2);
  });

  it("重复提交同一次操作携带相同幂等键，重新打开/重新开始才换键", () => {
    let count = 0;
    const keyFactory = () => `copy-key-${(count += 1)}`;
    const op = retargetCopyOperation(beginCopyOperation({ sourceAssetId: "a", keyFactory }), 5, keyFactory);
    const first = buildCopyRequest(op);
    const second = buildCopyRequest(op);
    expect(first).not.toBeNull();
    expect(second).toEqual(first);
    expect(first).toEqual({ targetProjectId: 5, idempotencyKey: "copy-key-2" });
    const renewed = beginCopyOperation({ sourceAssetId: "a", targetProjectId: 5, keyFactory });
    expect(buildCopyRequest(renewed)?.idempotencyKey).not.toBe(first?.idempotencyKey);
  });

  it("未选目标项目或非法目标时 buildCopyRequest 返回 null", () => {
    const base = beginCopyOperation({ sourceAssetId: "a", keyFactory: () => "k" });
    expect(buildCopyRequest(base)).toBeNull();
    expect(buildCopyRequest({ ...base, targetProjectId: 0 })).toBeNull();
    expect(buildCopyRequest({ ...base, targetProjectId: -1 })).toBeNull();
    expect(buildCopyRequest({ ...base, targetProjectId: 1.5 })).toBeNull();
    expect(buildCopyRequest({ ...base, targetProjectId: 2, idempotencyKey: "   " })).toBeNull();
  });
});

describe("assetCopy 共享确认摘要", () => {
  const project: AssetCopyProject = { id: 9, name: "第二季分镜", role: "editor" };

  it("明确展示目标项目、共享范围与内容", () => {
    const summary = copyShareSummary(asset({ name: "场景.png", sizeBytes: 2048, version: 4 }), project);
    expect(summary.contentLine).toContain("场景.png");
    expect(summary.contentLine).toContain("图片");
    expect(summary.contentLine).toContain("2 KB");
    expect(summary.contentLine).toContain("v4");
    expect(summary.shareLine).toContain("第二季分镜");
    expect(summary.shareLine).toContain("全体成员可读");
    expect(summary.shareLine).toContain("不会共享你的个人原件或私有上下文");
    expect(summary.independenceLine).toContain("独立");
    expect(summary.independenceLine).toContain("修改或移动原件");
  });

  it("未选择目标项目时提示选择，不出现 undefined", () => {
    const summary = copyShareSummary(asset(), null);
    expect(summary.shareLine).toContain("请先选择目标项目");
    expect(summary.shareLine).not.toContain("undefined");
    expect(summary.shareLine).not.toContain("null");
  });

  it("目标项目名为空时给出占位名称", () => {
    const summary = copyShareSummary(asset(), { id: 3, name: "   " });
    expect(summary.shareLine).toContain("未命名项目");
  });
});

describe("assetCopy 副本来源追溯", () => {
  it("非副本素材没有来源信息", () => {
    expect(copyProvenance(sourceAsset())).toBeNull();
    expect(copyProvenance(asset({ sourceAssetId: "" }))).toBeNull();
  });

  it("个人原件副本展示来源、共享者、时间与同步版本", () => {
    const prov = copyProvenance(copyAsset());
    expect(prov).not.toBeNull();
    expect(prov?.isCopy).toBe(true);
    expect(prov?.scopeLabel).toBe("个人素材库");
    expect(prov?.sharedByLabel).toBe("由 林小满 共享");
    expect(prov?.syncedSourceVersion).toBe(2);
    expect(prov?.sharedAtLabel).toBeTruthy();
    expect(prov?.short).toContain("副本");
    expect(prov?.short).toContain("来源 个人素材库");
    expect(prov?.short).toContain("v2");
    expect(prov?.short).toContain("由 林小满 共享");
    expect(prov?.detail).toContain("来源素材");
  });

  it("项目原件副本的来源作用域为项目素材库", () => {
    const prov = copyProvenance(
      copyAsset({ sourceScope: "project", sourceProjectId: 4, sharedByUserId: 22, sharedByName: "  " }),
    );
    expect(prov?.scopeLabel).toBe("项目素材库");
    expect(prov?.sharedByLabel).toBe("由 用户 #22 共享");
    expect(prov?.short).toContain("来源 项目素材库");
  });

  it("缺少 sourceScope 时按 sourceProjectId 推断；共享者缺失时显示未知", () => {
    const fromProject = copyProvenance(
      copyAsset({ sourceScope: null, sourceProjectId: 4, sharedByUserId: null, sharedByName: null }),
    );
    expect(fromProject?.scopeLabel).toBe("项目素材库");
    expect(fromProject?.sharedByLabel).toBe("共享者未知");

    const fromPersonal = copyProvenance(
      copyAsset({ sourceScope: null, sourceProjectId: null, sharedByUserId: null, sharedByName: "" }),
    );
    expect(fromPersonal?.scopeLabel).toBe("个人素材库");
    expect(fromPersonal?.sharedByLabel).toBe("共享者未知");
  });

  it("来源版本与共享时间缺失时仍可展示，不出现 undefined/null", () => {
    const prov = copyProvenance(
      copyAsset({ sourceVersion: null, sharedAt: null, sharedByUserId: null, sharedByName: null }),
    );
    expect(prov?.syncedSourceVersion).toBeNull();
    expect(prov?.sharedAtLabel).toBe("");
    expect(prov?.short).not.toContain("undefined");
    expect(prov?.detail).not.toContain("null");
    expect(prov?.short).not.toContain("vnull");
  });
});

describe("assetCopy 主动更新判定", () => {
  it("非副本不能从原件更新", () => {
    const result = evaluateUpdateSource(sourceAsset(), sourceAsset());
    expect(result.state).toBe("not-copy");
    expect(result.canConfirm).toBe(false);
    expect(result.statusLine).toContain("不是项目副本");
  });

  it("原件不可用时提示副本保持不变且不能确认", () => {
    const result = evaluateUpdateSource(copyAsset(), null);
    expect(result.state).toBe("source-unavailable");
    expect(result.canConfirm).toBe(false);
    expect(result.statusLine).toContain("原件不可用");
    expect(result.detailLine).toContain("副本保持不变");
  });

  it("原件没有更新版本时展示已同步", () => {
    const same = evaluateUpdateSource(copyAsset(), sourceAsset({ version: 2 }));
    expect(same.state).toBe("up-to-date");
    expect(same.canConfirm).toBe(false);
    expect(same.statusLine).toContain("已与原件同步");
    expect(same.statusLine).toContain("v2");

    const older = evaluateUpdateSource(copyAsset(), sourceAsset({ version: 1 }));
    expect(older.state).toBe("up-to-date");
    expect(older.canConfirm).toBe(false);
  });

  it("原件有更新版本时可确认，并展示新旧版本与保留目标 ID 的说明", () => {
    const result = evaluateUpdateSource(copyAsset({ version: 3, sourceVersion: 2 }), sourceAsset({ version: 4, sizeBytes: 8192 }));
    expect(result.state).toBe("source-newer");
    expect(result.canConfirm).toBe(true);
    expect(result.sourceVersion).toBe(4);
    expect(result.copyVersion).toBe(3);
    expect(result.syncedSourceVersion).toBe(2);
    expect(result.statusLine).toContain("v4");
    expect(result.statusLine).toContain("v3");
    expect(result.detailLine).toContain("素材 ID");
    expect(result.detailLine).toContain("8 KB");
    expect(result.detailLine).toContain("保持不变");
    expect(result.sourceLine).toContain("个人素材库");
    expect(result.sourceLine).toContain("v4");
    expect(result.copyLine).toContain("v3");
    expect(result.copyLine).toContain("v2");
  });

  it("副本缺少上次同步版本记录时仍允许主动更新", () => {
    const result = evaluateUpdateSource(copyAsset({ sourceVersion: null }), sourceAsset({ version: 1 }));
    expect(result.state).toBe("source-newer");
    expect(result.canConfirm).toBe(true);
    const same = evaluateUpdateSource(
      copyAsset({ sourceScope: "project", sourceVersion: null }),
      sourceAsset({ version: 1, scope: "project", projectId: 4 }),
    );
    expect(same.sourceLine).toContain("项目素材库");
    expect(same.copyLine).toContain("未知");
  });

  it("不修改传入对象", () => {
    const copy = copyAsset();
    const source = sourceAsset({ version: 9 });
    const snapshot = JSON.stringify([copy, source]);
    evaluateUpdateSource(copy, source);
    expect(JSON.stringify([copy, source])).toBe(snapshot);
  });
});

describe("assetCopy 更新操作与请求体", () => {
  it("固定 expectedVersion 为当前副本版本，确认前不改变", () => {
    let count = 0;
    const keyFactory = () => `update-key-${(count += 1)}`;
    const copy = copyAsset({ version: 5 });
    const op = beginUpdateOperation(copy, 7, keyFactory);
    expect(op).toEqual({ assetId: copy.id, expectedVersion: 5, sourceVersion: 7, idempotencyKey: "update-key-1" });
    expect(buildUpdateRequest(op)).toEqual({ expectedVersion: 5, sourceVersion: 7, idempotencyKey: "update-key-1" });
  });

  it("原件版本变化后换新幂等键；版本相同沿用", () => {
    let count = 0;
    const keyFactory = () => `update-key-${(count += 1)}`;
    const op = beginUpdateOperation(copyAsset(), 4, keyFactory);
    const same = retargetUpdateOperation(op, 4, keyFactory);
    expect(same).toBe(op);
    const changed = retargetUpdateOperation(op, 6, keyFactory);
    expect(changed.sourceVersion).toBe(6);
    expect(changed.idempotencyKey).toBe("update-key-2");
    expect(count).toBe(2);
  });

  it("expectedVersion 非法时拒绝构建更新请求", () => {
    const op = beginUpdateOperation(copyAsset(), 4, () => "k");
    expect(buildUpdateRequest({ ...op, expectedVersion: 0 })).toBeNull();
    expect(buildUpdateRequest({ ...op, expectedVersion: 1.5 })).toBeNull();
    expect(buildUpdateRequest({ ...op, expectedVersion: Number.NaN })).toBeNull();
    expect(buildUpdateRequest({ ...op, idempotencyKey: "" })).toBeNull();
    expect(buildUpdateRequest({ ...op, sourceVersion: 3, idempotencyKey: "  " })).toBeNull();
  });
});

describe("assetCopy 结果文案与错误恢复策略", () => {
  it("复制成功文案包含目标项目、副本版本与独立素材 ID", () => {
    const created = copyAsset({ id: "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb", version: 1 });
    const text = copyResultMessage(created, { id: 9, name: "第二季分镜", role: "editor" });
    expect(text).toContain("第二季分镜");
    expect(text).toContain("bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb");
    expect(text).toContain("v1");
  });

  it("更新成功文案展示新副本版本、同步来源版本且保留目标 ID", () => {
    const updated = copyAsset({ id: "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb", version: 6, sourceVersion: 4 });
    const text = updateResultMessage(updated);
    expect(text).toContain("v6");
    expect(text).toContain("原件 v4");
    expect(text).toContain("bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb");
    expect(text).toContain("保持不变");
  });

  it("复制失败：仅幂等键冲突/缺失时换键，其余保留同一键供重试", () => {
    expect(copyErrorAction("IDEMPOTENCY_KEY_CONFLICT")).toBe("renew");
    expect(copyErrorAction("IDEMPOTENCY_KEY_REQUIRED")).toBe("renew");
    expect(copyErrorAction("INVALID_IDEMPOTENCY_KEY")).toBe("renew");
    expect(copyErrorAction("TARGET_PROJECT_REQUIRED")).toBe("retain");
    expect(copyErrorAction("SOURCE_UNAVAILABLE")).toBe("retain");
    expect(copyErrorAction("CONFLICT")).toBe("retain");
    expect(copyErrorAction(null)).toBe("retain");
  });

  it("更新失败：版本/原件冲突需重新加载副本或原件，其余保留操作", () => {
    expect(updateErrorAction("VERSION_CONFLICT")).toBe("reload-copy");
    expect(updateErrorAction("NOT_A_COPY")).toBe("reload-copy");
    expect(updateErrorAction("COPY_TARGET_GONE")).toBe("reload-copy");
    expect(updateErrorAction("SOURCE_VERSION_CONFLICT")).toBe("reload-source");
    expect(updateErrorAction("SOURCE_UNAVAILABLE")).toBe("reload-source");
    expect(updateErrorAction("CONFLICT")).toBe("keep");
    expect(updateErrorAction("NETWORK_ERROR")).toBe("keep");
    expect(updateErrorAction(undefined)).toBe("keep");
  });
});
