import { describe, expect, it } from "vitest";
import type { AssetView } from "@/components/assetLibrary/types";
import {
  canToggleCurated,
  curationLabel,
  curationPatch,
  describeGenerationMeta,
  shouldRemoveAfterUpdate,
} from "@/components/assetLibrary/assetCuration";

function asset(overrides: Partial<AssetView> = {}): AssetView {
  return {
    id: "asset-1",
    scope: "project",
    ownerUserId: 0,
    projectId: 7,
    origin: "generated",
    mediaType: "image",
    name: "out.png",
    mimeType: "image/png",
    sizeBytes: 120,
    width: 64,
    height: 64,
    durationMs: null,
    folderId: null,
    tags: [],
    favorite: false,
    curated: false,
    version: 1,
    createdAt: "2026-12-22T12:00:00Z",
    updatedAt: "2026-12-22T12:00:00Z",
    sha256: null,
    hasThumbnail: false,
    hasPreview: false,
    sourceAssetId: null,
    sourceVersion: null,
    sourceProjectId: null,
    generationTaskId: "task-1",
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

describe("assetCuration", () => {
  it("精选开关只以服务端 capabilities.canCurate 为依据", () => {
    expect(canToggleCurated(asset())).toBe(true);
    expect(
      canToggleCurated(
        asset({
          capabilities: {
            canEdit: false,
            canDelete: false,
            canCurate: false,
            canCopyToProject: false,
            canUpdateFromSource: false,
          },
        }),
      ),
    ).toBe(false);
    expect(canToggleCurated(null)).toBe(false);
    expect(canToggleCurated(undefined)).toBe(false);
  });

  it("项目编辑者仅对本人生成的项目产物显示精选入口，对他人未精选产物保持隐藏", () => {
    const ownGenerated = asset({
      origin: "generated",
      curated: false,
      capabilities: {
        canEdit: true,
        canDelete: true,
        canCurate: true,
        canCopyToProject: false,
        canUpdateFromSource: false,
      },
    });
    const otherGenerated = asset({
      id: "asset-2",
      origin: "generated",
      curated: false,
      capabilities: {
        canEdit: true,
        canDelete: true,
        canCurate: false,
        canCopyToProject: false,
        canUpdateFromSource: false,
      },
    });
    expect(canToggleCurated(ownGenerated)).toBe(true);
    expect(curationLabel(ownGenerated)).toBe("加入精选");
    expect(canToggleCurated(otherGenerated)).toBe(false);
    expect(curationLabel(otherGenerated)).toBe("加入精选");
    expect(curationPatch(ownGenerated)).toEqual({ curated: true });
  });

  it("精选切换只翻转 curated，不改动素材身份字段", () => {
    expect(curationPatch(asset({ curated: false }))).toEqual({ curated: true });
    expect(curationPatch(asset({ curated: true }))).toEqual({ curated: false });
    expect(Object.keys(curationPatch(asset()))).toEqual(["curated"]);
    expect(curationLabel(asset({ curated: false }))).toBe("加入精选");
    expect(curationLabel(asset({ curated: true }))).toBe("已精选");
  });

  it("列表中收到更新后按视图决定是否移除：取消精选离开常规库，候选稿仍留在全部产物", () => {
    expect(shouldRemoveAfterUpdate("library", asset({ curated: false }))).toBe(true);
    expect(shouldRemoveAfterUpdate("library", asset({ curated: true }))).toBe(false);
    expect(shouldRemoveAfterUpdate("artifacts", asset({ curated: false }))).toBe(false);
    expect(shouldRemoveAfterUpdate("artifacts", asset({ curated: true }))).toBe(false);
    expect(shouldRemoveAfterUpdate("favorites", asset({ curated: false, favorite: false }))).toBe(true);
    expect(shouldRemoveAfterUpdate("favorites", asset({ curated: false, favorite: true }))).toBe(false);
    expect(shouldRemoveAfterUpdate("recent", asset({ curated: false }))).toBe(false);
  });

  it("把脱敏生成元数据整理为详情可读的来源、模型、工作流版本、输出位次与参数", () => {
    const info = describeGenerationMeta(
      asset({
        generationMeta: {
          taskSource: "agent",
          providerId: "openai",
          modelId: "gpt-image-1",
          workflow: { workflowId: "flux-basic", versionId: "ver-9", versionNumber: 3 },
          mediaType: "image",
          outputIndex: 1,
          outputCount: 2,
          originalFileName: "out.png",
          params: { prompt: "a fox under snow", width: 1024, seed: 42, hd: true, size: "1:1" },
        },
      }),
    );
    expect(info).not.toBeNull();
    expect(info?.sourceLabel).toBe("助手");
    expect(info?.modelLabel).toBe("openai / gpt-image-1");
    expect(info?.workflowLabel).toBe("flux-basic · v3 · ver-9");
    expect(info?.outputLabel).toBe("第 2 / 2 项");
    expect(info?.params).toEqual([
      { label: "prompt", value: "a fox under snow" },
      { label: "width", value: "1024" },
      { label: "seed", value: "42" },
      { label: "hd", value: "true" },
      { label: "size", value: "1:1" },
    ]);
  });

  it("兼容字符串形式元数据、缺失版本号与空参数，画布来源显示为画布", () => {
    const info = describeGenerationMeta(
      asset({
        generationMeta: JSON.stringify({
          taskSource: "canvas",
          modelId: "only-model",
          outputIndex: 0,
          params: {},
        }),
      }),
    );
    expect(info?.sourceLabel).toBe("画布");
    expect(info?.modelLabel).toBe("only-model");
    expect(info?.workflowLabel).toBe("");
    expect(info?.outputLabel).toBe("第 1 项");
    expect(info?.params).toEqual([]);

    const workflowOnly = describeGenerationMeta(
      asset({ generationMeta: { workflow: { workflowId: "wf-1", versionId: "ver-2" } } }),
    );
    expect(workflowOnly?.workflowLabel).toBe("wf-1 · ver-2");
    expect(workflowOnly?.sourceLabel).toBe("");
  });

  it("无元数据或格式非法时返回 null，嵌套参数序列化为紧凑 JSON", () => {
    expect(describeGenerationMeta(asset({ generationMeta: null }))).toBeNull();
    expect(describeGenerationMeta(asset({ generationMeta: "" }))).toBeNull();
    expect(describeGenerationMeta(asset({ generationMeta: "not-json" }))).toBeNull();
    expect(describeGenerationMeta(asset({ generationMeta: 42 }))).toBeNull();
    expect(describeGenerationMeta(asset({ generationMeta: [] }))).toBeNull();

    const nested = describeGenerationMeta(
      asset({ generationMeta: { params: { adapter: { lora: "x" }, refs: ["a", "b"], skipped: null } } }),
    );
    expect(nested?.params).toEqual([
      { label: "adapter", value: '{"lora":"x"}' },
      { label: "refs", value: '["a","b"]' },
    ]);
  });

  it("识别成片合成的脱敏元数据，展示来源、格式与合成参数", () => {
    const info = describeGenerationMeta(
      asset({
        origin: "composed",
        generationMeta: {
          source: "composition",
          jobId: "job-1",
          format: "mp4",
          width: 640,
          height: 360,
          fps: 25,
          durationMs: 1750,
          inputs: [
            { role: "video", position: 0, assetId: "a1", sourceNodeId: "node-1", sourceCanvasId: "canvas-1" },
            { role: "video", position: 1, assetId: "a2", sourceNodeId: "node-2" },
            { role: "audio", position: 0, assetId: "a3" },
          ],
        },
      }),
    );
    expect(info?.sourceLabel).toBe("成片合成");
    expect(info?.modelLabel).toBe("");
    expect(info?.workflowLabel).toBe("");
    expect(info?.outputLabel).toBe("MP4");
    expect(info?.params).toEqual([
      { label: "任务", value: "job-1" },
      { label: "分辨率", value: "640×360" },
      { label: "帧率", value: "25 fps" },
      { label: "时长", value: "0:01" },
      { label: "视频片段", value: "2 段" },
      { label: "音频轨", value: "1 条" },
      { label: "画布来源", value: "2 个节点 · 1 个画布" },
    ]);
  });

  it("成片元数据兼容 JSON 字符串与缺字段，非成片元数据保持原有解释", () => {
    const info = describeGenerationMeta(
      asset({
        generationMeta: JSON.stringify({
          source: "composition",
          format: "webm",
          inputs: [{ role: "video" }, null, "x", { role: "audio" }, { role: "other", sourceCanvasId: "c" }],
        }),
      }),
    );
    expect(info?.sourceLabel).toBe("成片合成");
    expect(info?.outputLabel).toBe("WEBM");
    expect(info?.params).toEqual([
      { label: "视频片段", value: "1 段" },
      { label: "音频轨", value: "1 条" },
      { label: "画布来源", value: "1 个画布" },
    ]);

    const onlySource = describeGenerationMeta(asset({ generationMeta: { source: "composition" } }));
    expect(onlySource?.sourceLabel).toBe("成片合成");
    expect(onlySource?.outputLabel).toBe("");
    expect(onlySource?.params).toEqual([]);

    const legacy = describeGenerationMeta(asset({ generationMeta: { taskSource: "agent", modelId: "m" } }));
    expect(legacy?.sourceLabel).toBe("助手");
    expect(legacy?.modelLabel).toBe("m");
  });
});
