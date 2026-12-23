import fs from "node:fs";
import { fileURLToPath } from "node:url";
import { describe, expect, it } from "vitest";
import type { NodeOutput } from "@/nodes/nodeCore/values";
import {
  SAVE_WORKFLOW_HINT,
  buildNodeSaveRequest,
  canSaveToProject,
  defaultNodeSaveScope,
  resolveNodeOutputAssetId,
} from "@/components/assetLibrary/assetNodeSave";

function source(relative: string): string {
  return fs.readFileSync(fileURLToPath(new URL(relative, import.meta.url)), "utf8").replace(/\r\n/g, "\n");
}

const imageOutput: NodeOutput = { dataType: "IMAGE", value: { url: "assets/n/image-a.png", mimeType: "image/png" } };

describe("节点保存到素材库的纯逻辑（#57）", () => {
  it("项目保存范围仅对当前项目的可写成员开放，否则回落到个人", () => {
    expect(canSaveToProject(7, "owner")).toBe(true);
    expect(canSaveToProject(7, "manager")).toBe(true);
    expect(canSaveToProject(7, "editor")).toBe(true);
    expect(canSaveToProject(7, "viewer")).toBe(false);
    expect(canSaveToProject(null, "owner")).toBe(false);
    expect(defaultNodeSaveScope("project", 7, "editor")).toBe("project");
    expect(defaultNodeSaveScope("project", 7, "viewer")).toBe("personal");
    expect(defaultNodeSaveScope("personal", 7, "editor")).toBe("personal");
    expect(defaultNodeSaveScope("project", null, "owner")).toBe("personal");
  });

  it("从节点输出提取自动收录的稳定 assetId，兼容媒体值、显式字段与旧输出", () => {
    expect(resolveNodeOutputAssetId({ label: "图片", output: imageOutput, assetId: "asset-1" })).toBe("asset-1");
    expect(
      resolveNodeOutputAssetId({
        label: "图片",
        output: { dataType: "IMAGE", value: { url: "assets/n/image-a.png", mimeType: "image/png", assetId: "asset-2" } },
      }),
    ).toBe("asset-2");
    expect(resolveNodeOutputAssetId({ label: "图片", output: imageOutput })).toBeUndefined();
    expect(
      resolveNodeOutputAssetId({ label: "图片", output: imageOutput }, " fallback-asset "),
    ).toBe("fallback-asset");
  });

  it("有关联 assetId 时保存生成物走原地精选/跨空间复制，不再普通上传", () => {
    const request = buildNodeSaveRequest({
      assetId: "asset-1",
      targetScope: "project",
      targetProjectId: 7,
      activeProjectId: 7,
      name: "收藏.png",
      folderId: "folder-1",
      preserveWorkflow: true,
    });
    expect(request).toEqual({
      kind: "save-generated",
      assetId: "asset-1",
      payload: {
        scope: "project",
        projectId: 7,
        name: "收藏.png",
        folderId: "folder-1",
        preserveWorkflow: true,
      },
    });

    const crossSpace = buildNodeSaveRequest({
      assetId: "asset-1",
      targetScope: "personal",
      targetProjectId: 7,
      activeProjectId: 7,
      name: "个人收藏.png",
      folderId: "",
      preserveWorkflow: undefined,
    });
    expect(crossSpace).toEqual({
      kind: "save-generated",
      assetId: "asset-1",
      payload: {
        scope: "personal",
        projectId: null,
        name: "个人收藏.png",
        folderId: null,
        preserveWorkflow: false,
      },
    });
  });

  it("普通上传输出或缺少 assetId 时沿用既有上传保存流程", () => {
    expect(
      buildNodeSaveRequest({
        assetId: null,
        targetScope: "project",
        targetProjectId: 7,
        activeProjectId: 7,
        name: "手动.png",
        folderId: null,
        preserveWorkflow: true,
      }),
    ).toEqual({ kind: "upload" });
  });

  it("保留上游工作流默认关闭，勾选严格按布尔 true 处理，并明确授权与脱敏说明", () => {
    const defaultRequest = buildNodeSaveRequest({
      assetId: "asset-1",
      targetScope: "project",
      targetProjectId: 7,
      activeProjectId: 7,
      name: "收藏.png",
      folderId: null,
    });
    expect(defaultRequest.kind).toBe("save-generated");
    expect(defaultRequest.kind === "save-generated" && defaultRequest.payload.preserveWorkflow).toBe(false);
    const truthy = buildNodeSaveRequest({
      assetId: "asset-1",
      targetScope: "project",
      targetProjectId: 7,
      activeProjectId: 7,
      name: "收藏.png",
      folderId: null,
      preserveWorkflow: "true" as unknown as boolean,
    });
    expect(truthy.kind === "save-generated" && truthy.payload.preserveWorkflow).toBe(false);
    expect(SAVE_WORKFLOW_HINT).toContain("默认不保存");
    expect(SAVE_WORKFLOW_HINT).toContain("授权");
    expect(SAVE_WORKFLOW_HINT).toContain("脱敏");
  });
});

describe("真实节点保存入口接线（#57）", () => {
  it("节点保存弹窗展示项目/个人范围、生成参数与默认关闭的保留上游工作流选项", () => {
    const dialog = source("../../src/components/assetLibrary/workspaceAssetLibrary.vue");
    expect(dialog).toContain("saveGeneratedAsset");
    expect(dialog).toContain("describeGenerationMeta");
    expect(dialog).toContain("资产生成参数");
    expect(dialog).toContain("保留上游工作流");
    expect(dialog).toContain('data-testid="asset-save-workflow-option"');
    expect(dialog).toMatch(/preserveWorkflow\s*=\s*ref\(false\)/);
    expect(dialog).toContain("saveScope");
    expect(dialog).toContain("project");
    expect(dialog).toContain("personal");
    expect(dialog).toContain("outputs.length > 1");
    expect(dialog).toMatch(/preserveWorkflow\.value\s*=\s*false/);
  });

  it("节点骨架与四类节点透传自动收录的 assetId，文本节点消费生成事件返回的 assetId", () => {
    const skeleton = source("../../src/nodes/nodeCore/nodeSkeleton.vue");
    expect(skeleton).toContain("assetId");
    expect(skeleton).toContain("resolveNodeOutputAssetId");
    const image = source("../../src/nodes/imageGenerationNode/index.vue");
    const video = source("../../src/nodes/videoGenerationNode/index.vue");
    const audio = source("../../src/nodes/audioGenerationNode/index.vue");
    for (const node of [image, video, audio]) {
      expect(node).toContain("assetId: result.assetId");
      expect(node).toMatch(/assetId\?: string/);
    }
    const text = source("../../src/nodes/textNode/index.vue");
    expect(text).toContain("result.assetId");
    expect(text).toContain("data.value.assetId");
    const nodeAi = source("../../src/nodes/nodeCore/nodeAi.ts");
    expect(nodeAi).toContain("event.assetId");
    expect(nodeAi).toContain("assetIds");
  });
});
