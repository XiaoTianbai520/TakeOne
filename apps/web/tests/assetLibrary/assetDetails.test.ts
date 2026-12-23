import { describe, expect, it } from "vitest";
import { buildAssetDetailRows, originLabel } from "@/components/assetLibrary/assetDetails";
import type { AssetView } from "@/components/assetLibrary/types";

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
    sizeBytes: 2048,
    width: 1920,
    height: 1080,
    durationMs: null,
    folderId: "f1",
    tags: ["角色", "主角"],
    favorite: false,
    curated: false,
    version: 3,
    createdAt: "2026-12-20T08:00:00Z",
    updatedAt: "2026-12-21T09:30:00Z",
    sha256: "abcdef1234567890abcdef",
    hasThumbnail: true,
    hasPreview: true,
    sourceAssetId: "src-1",
    sourceVersion: 2,
    sourceProjectId: 4,
    generationTaskId: "task-9",
    generationMeta: null,
    hasWorkflow: true,
    contentPath: "k",
    thumbnailPath: null,
    previewPath: null,
    capabilities: { canEdit: true, canDelete: true, canCurate: true, canCopyToProject: true, canUpdateFromSource: false },
    ...overrides,
  };
}

describe("assetDetails", () => {
  it("把素材来源映射为可读名称并保留未知来源", () => {
    expect(originLabel("upload")).toBe("本地上传");
    expect(originLabel("generation")).toBe("生成产物");
    expect(originLabel("generated")).toBe("生成产物");
    expect(originLabel("artifact")).toBe("项目产物");
    expect(originLabel("copy")).toBe("复制副本");
    expect(originLabel("import")).toBe("导入整理");
    expect(originLabel("workspace")).toBe("画布保存");
    expect(originLabel("composed")).toBe("成片合成");
    expect(originLabel("custom-x")).toBe("custom-x");
    expect(originLabel("")).toBe("未知来源");
  });

  it("按需详情包含名称、类型、来源、归属、文件夹与已有扩展信息", () => {
    const rows = buildAssetDetailRows({
      asset: asset(),
      folderLabel: "角色/主角",
      libraryLabel: "项目素材库「测试项目」",
    });
    const map = Object.fromEntries(rows.map(row => [row.key, row.value]));
    expect(map.name).toBe("角色设定.png");
    expect(map.type).toBe("图片 · image/png");
    expect(map.origin).toBe("本地上传");
    expect(map.library).toBe("项目素材库「测试项目」");
    expect(map.folder).toBe("角色/主角");
    expect(map.size).toBe("2 KB");
    expect(map.dimensions).toBe("1920×1080");
    expect(map.version).toBe("v3");
    expect(map.source).toBe("src-1 · v2");
    expect(map.sourceProject).toBe("#4");
    expect(map.generationTask).toBe("task-9");
    expect(map.workflow).toBe("有");
    expect(map.tags).toBe("#角色 #主角");
    expect(map.sha256).toBe("abcdef123456…");
  });

  it("缺少扩展信息时不输出空字段，音视频显示时长、文本显示格式", () => {
    const rows = buildAssetDetailRows({
      asset: asset({
        mediaType: "video",
        mimeType: "video/mp4",
        width: null,
        height: null,
        durationMs: 65_000,
        sha256: null,
        sourceAssetId: null,
        sourceVersion: null,
        sourceProjectId: null,
        generationTaskId: null,
        hasWorkflow: false,
        tags: [],
        origin: "upload",
      }),
      folderLabel: "根目录（未分类）",
      libraryLabel: "个人素材库",
    });
    const keys = rows.map(row => row.key);
    expect(keys).not.toContain("sha256");
    expect(keys).not.toContain("source");
    expect(keys).not.toContain("sourceProject");
    expect(keys).not.toContain("generationTask");
    expect(keys).not.toContain("tags");
    expect(keys).toContain("dimensions");
    expect(rows.find(row => row.key === "dimensions")?.value).toBe("1:05");
    expect(rows.find(row => row.key === "type")?.value).toBe("视频 · video/mp4");
    expect(rows.find(row => row.key === "origin")?.value).toBe("本地上传");
    expect(keys).toContain("workflow");
  });

  it("成片合成产物在详情中标记为成片合成", () => {
    const rows = buildAssetDetailRows({
      asset: asset({ origin: "composed", mediaType: "video", mimeType: "video/mp4", durationMs: 2500, generationTaskId: "job-1" }),
      folderLabel: "根目录（未分类）",
      libraryLabel: "项目素材库「测试项目」",
    });
    expect(rows.find(row => row.key === "origin")?.value).toBe("成片合成");
    expect(rows.find(row => row.key === "generationTask")?.value).toBe("job-1");
  });

  it("仅当存在当前创作者最近使用时间时输出最近使用行", () => {
    const withUse = buildAssetDetailRows({
      asset: asset({ lastUsedAt: "2026-12-22T10:00:00Z" }),
      folderLabel: "根目录（未分类）",
      libraryLabel: "项目素材库「测试项目」",
    });
    expect(withUse.find(row => row.key === "lastUsedAt")?.label).toBe("最近使用");
    expect(withUse.find(row => row.key === "lastUsedAt")?.value).not.toBe("");
    const withoutUse = buildAssetDetailRows({
      asset: asset({ lastUsedAt: null }),
      folderLabel: "根目录（未分类）",
      libraryLabel: "项目素材库「测试项目」",
    });
    expect(withoutUse.some(row => row.key === "lastUsedAt")).toBe(false);
  });
});
