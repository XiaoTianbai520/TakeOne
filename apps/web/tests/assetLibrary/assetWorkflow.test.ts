import fs from "node:fs";
import { fileURLToPath } from "node:url";
import { describe, expect, it } from "vitest";
import {
  describeWorkflowInspection,
  describeWorkflowReuseError,
  describeWorkflowReuseSuccess,
  isWorkflowReusable,
  newWorkflowReuseKey,
} from "@/components/assetLibrary/assetWorkflow";
import type { WorkflowInspection } from "@/components/assetLibrary/types";

function snapshot(overrides: Partial<WorkflowInspection> = {}): WorkflowInspection {
  return {
    status: "AVAILABLE",
    saveStatus: "COMPLETE",
    canReuse: true,
    message: "上游工作流快照可用",
    workflow: { workflowId: "wf-1", versionId: "ver-3", versionNumber: 3, modelId: "model-a", providerId: "provider-a" },
    nodes: [
      { id: "1", classType: "LoadImage", title: "读取输入", inputs: { image: "inputs/cat.png", note: "首帧" } },
      { id: "2", classType: "KSampler", title: "采样", inputs: { seed: 42, steps: 20 } },
    ],
    links: [
      { fromNode: "1", fromOutput: 0, toNode: "2", toInput: "latent_image" },
    ],
    params: { prompt: "一只橘猫", negativePrompt: "模糊", images: [{ path: "inputs/cat.png" }], steps: 20 },
    redactions: [{ path: "params.api_token", reason: "敏感凭据不可保存" }],
    references: [
      { kind: "workflow_version", id: "ver-3", workflowId: "wf-1", status: "AVAILABLE", versionNumber: 3, modelId: "model-a" },
      { kind: "input", path: "inputs/cat.png", mediaKind: "image", mimeType: "image/png", status: "AVAILABLE" },
    ],
    issues: [],
    ...overrides,
  };
}

function source(relative: string): string {
  return fs.readFileSync(fileURLToPath(new URL(relative, import.meta.url)), "utf8").replace(/\r\n/g, "\n");
}

describe("上游工作流详情视图（脱敏解析）", () => {
  it("未勾选保留的素材不展示上游工作流，即使响应夹带残留快照", () => {
    expect(describeWorkflowInspection({ hasWorkflow: false, workflow: null })).toBeNull();
    expect(describeWorkflowInspection({ hasWorkflow: false, workflow: snapshot() })).toBeNull();
    expect(describeWorkflowInspection(null)).toBeNull();
  });

  it("已保存但快照缺失/损坏时明确提示不可用且不可复用", () => {
    const view = describeWorkflowInspection({ hasWorkflow: true, workflow: null });
    expect(view).not.toBeNull();
    expect(view!.state).toBe("unavailable");
    expect(view!.tone).toBe("error");
    expect(view!.title).toContain("不可用");
    expect(view!.message).toContain("损坏");
    expect(view!.canReuse).toBe(false);
    expect(view!.nodes).toEqual([]);
    expect(view!.links).toEqual([]);
    expect(view!.params).toEqual([]);

    const damaged = describeWorkflowInspection({
      hasWorkflow: true,
      workflow: snapshot({ status: "WORKFLOW_UNAVAILABLE", code: "WORKFLOW_UNAVAILABLE", canReuse: false }),
    });
    expect(damaged!.state).toBe("unavailable");
    expect(damaged!.canReuse).toBe(false);
    expect(isWorkflowReusable(damaged)).toBe(false);
  });

  it("权限不足时返回明确错误，且不渲染服务器夹带的节点、连接、参数、脱敏路径", () => {
    const view = describeWorkflowInspection({
      hasWorkflow: true,
      workflow: snapshot({
        status: "WORKFLOW_ACCESS_DENIED",
        code: "WORKFLOW_ACCESS_DENIED",
        canReuse: true,
        message: "当前用户无权访问上游工作流 wf-secret",
        nodes: [{ id: "9", classType: "SecretNode", title: "他人私有节点", inputs: { secretPrompt: "私有提示词" } }],
        params: { prompt: "私有提示词" },
        redactions: [{ path: "params.token", reason: "secret" }],
        references: [{ kind: "workflow_version", workflowId: "wf-secret", status: "UNAVAILABLE", code: "WORKFLOW_ACCESS_DENIED" }],
        issues: ["WORKFLOW_ACCESS_DENIED: 当前用户无权访问上游工作流 wf-secret"],
      }),
    })!;
    expect(view.state).toBe("access-denied");
    expect(view.tone).toBe("error");
    expect(view.title).toContain("无权访问");
    expect(view.message).toContain("无权访问");
    expect(view.canReuse).toBe(false);
    expect(isWorkflowReusable(view)).toBe(false);
    expect(view.nodes).toEqual([]);
    expect(view.links).toEqual([]);
    expect(view.params).toEqual([]);
    expect(view.redactions).toEqual([]);
    expect(JSON.stringify(view)).not.toContain("私有提示词");
    expect(JSON.stringify(view)).not.toContain("SecretNode");
    expect(JSON.stringify(view)).not.toContain("params.token");
    expect(view.references).toHaveLength(1);
    expect(view.references[0].available).toBe(false);
    expect(view.references[0].statusLabel).toContain("无权访问");
  });

  it("输入失效时明确提示并禁止复用，可用节点/连接/参数仍可检查，引用标为失效", () => {
    const view = describeWorkflowInspection({
      hasWorkflow: true,
      workflow: snapshot({
        status: "INPUT_UNAVAILABLE",
        code: "INPUT_UNAVAILABLE",
        canReuse: true,
        message: "部分上游输入素材已失效或无权访问：inputs/cat.png",
        references: [
          { kind: "workflow_version", id: "ver-3", workflowId: "wf-1", status: "AVAILABLE" },
          { kind: "input", path: "inputs/cat.png", mediaKind: "image", status: "UNAVAILABLE", code: "INPUT_MISSING" },
        ],
        issues: ["INPUT_UNAVAILABLE: 输入素材 inputs/cat.png 已失效或无权访问"],
      }),
    })!;
    expect(view.state).toBe("input-unavailable");
    expect(view.tone).toBe("warn");
    expect(view.title).toContain("输入已失效");
    expect(view.message).toContain("inputs/cat.png");
    expect(view.message).toContain("已失效或无权访问");
    expect(view.canReuse).toBe(false);
    expect(isWorkflowReusable(view)).toBe(false);
    expect(view.nodes).toHaveLength(2);
    expect(view.links).toHaveLength(1);
    expect(view.params.some(row => row.key === "prompt" && row.value === "一只橘猫")).toBe(true);
    const missing = view.references.find(ref => ref.kind === "input")!;
    expect(missing.available).toBe(false);
    expect(missing.statusLabel).toBe("已失效或无权访问");
    expect(missing.targetLabel).toBe("inputs/cat.png");
    expect(view.notices.some(text => text.includes("已失效或无权访问"))).toBe(true);
  });

  it("可用快照完整展示节点、连接、参数、引用与已剔除项，并允许复用", () => {
    const view = describeWorkflowInspection({ hasWorkflow: true, workflow: snapshot() })!;
    expect(view.state).toBe("available");
    expect(view.tone).toBe("ok");
    expect(view.canReuse).toBe(true);
    expect(isWorkflowReusable(view)).toBe(true);
    expect(view.workflowLabel).toContain("wf-1");
    expect(view.workflowLabel).toContain("v3");
    expect(view.workflowLabel).toContain("model-a");
    expect(view.title).toContain("可用");
    expect(view.nodes).toHaveLength(2);
    expect(view.nodes[0].title).toBe("读取输入");
    expect(view.nodes[0].classType).toBe("LoadImage");
    expect(view.nodes[0].inputs).toEqual(expect.arrayContaining([
      { key: "image", value: "inputs/cat.png" },
      { key: "note", value: "首帧" },
    ]));
    expect(view.links[0]).toMatchObject({
      fromNode: "1",
      toNode: "2",
      fromLabel: "读取输入",
      toLabel: "采样",
      toInput: "latent_image",
      fromOutput: 0,
    });
    expect(view.links[0].label).toContain("读取输入");
    expect(view.links[0].label).toContain("采样");
    expect(view.links[0].label).toContain("latent_image");
    expect(view.params).toEqual(expect.arrayContaining([
      { key: "prompt", value: "一只橘猫" },
      { key: "images", value: "1 项：inputs/cat.png" },
      { key: "steps", value: "20" },
    ]));
    expect(view.references).toHaveLength(2);
    expect(view.references[0]).toMatchObject({ kindLabel: "工作流版本", available: true, statusLabel: "可用" });
    expect(view.references[0].targetLabel).toContain("wf-1");
    expect(view.references[1]).toMatchObject({ kindLabel: "图片输入", available: true, statusLabel: "可用", targetLabel: "inputs/cat.png" });
    expect(view.redactions).toEqual([{ path: "params.api_token", reason: "敏感凭据不可保存", source: "server" }]);
    expect(view.hiddenDisplayCount).toBe(0);
    expect(view.notices.some(text => text.includes("1 项"))).toBe(true);
  });

  it("对展示层再次兜底剔除凭据、令牌、临时地址与本地绝对路径，并显式标记", () => {
    const view = describeWorkflowInspection({
      hasWorkflow: true,
      workflow: snapshot({
        nodes: [
          {
            id: "1",
            classType: "LoadImage",
            title: "读取输入",
            inputs: {
              prompt: "正常内容",
              apiKey: "sk-live-node-secret",
              image: "https://temp.example/bucket/a.png?X-Amz-Signature=leak",
              localFile: "C:\\Users\\someone\\private.png",
              unixFile: "/home/someone/private.png",
              nested: { cookie: "sessionid=leak", safe: "可见" },
            },
          },
        ],
        params: {
          prompt: "一只橘猫",
          authorization: "Bearer secret-token-value",
          access_token: "secret-token-value",
          webhook: "https://temp.example/hook?token=leak",
          windowsPath: "D:\\data\\private.png",
          unixPath: "/tmp/private.png",
          safeUrlText: "不是链接 https://example.com 只是文本",
          nested: { password: "p@ss", description: "保留" },
          imageCount: 3,
        },
      }),
    })!;
    const serialized = JSON.stringify(view);
    expect(serialized).not.toContain("sk-live-node-secret");
    expect(serialized).not.toContain("secret-token-value");
    expect(serialized).not.toContain("temp.example");
    expect(serialized).not.toContain("C:\\\\Users");
    expect(serialized).not.toContain("/home/someone");
    expect(serialized).not.toContain("D:\\\\data");
    expect(serialized).not.toContain("/tmp/private");
    expect(serialized).not.toContain("p@ss");
    expect(serialized).not.toContain("sessionid=leak");
    expect(view.params.some(row => row.key === "prompt" && row.value === "一只橘猫")).toBe(true);
    expect(view.params.some(row => row.key === "nested.description" && row.value === "保留")).toBe(true);
    expect(view.params.some(row => row.key === "imageCount" && row.value === "3")).toBe(true);
    expect(view.nodes[0].inputs).toEqual(expect.arrayContaining([
      { key: "prompt", value: "正常内容" },
      { key: "nested.safe", value: "可见" },
    ]));
    expect(view.hiddenDisplayCount).toBeGreaterThanOrEqual(8);
    expect(view.redactions.some(item => item.path === "params.authorization" && item.source === "display")).toBe(true);
    expect(view.redactions.some(item => item.path === "params.webhook" && item.source === "display")).toBe(true);
    expect(view.notices.some(text => text.includes("敏感") || text.includes("隐藏"))).toBe(true);
    expect(isWorkflowReusable(view)).toBe(true);
  });
});

describe("复用上游工作流的结果与错误提示", () => {
  it("首次复用与幂等重放给出不同的明确结果", () => {
    const created = describeWorkflowReuseSuccess({
      created: true,
      reused: true,
      sourceAssetId: "asset-1",
      workflow: { id: "wf-copy-1", name: "橘猫工作流副本", workflowId: "wf-1", versionId: "ver-3" },
    });
    expect(created.title).toContain("已创建可编辑工作流");
    expect(created.message).toContain("橘猫工作流副本");
    expect(created.sequence).toBe("created");

    const reused = describeWorkflowReuseSuccess({
      created: false,
      reused: true,
      sourceAssetId: "asset-1",
      workflow: { id: "wf-copy-1", workflowId: "wf-1", versionId: "ver-3" },
    });
    expect(reused.title).toContain("已复用已有工作流");
    expect(reused.message).toContain("wf-copy-1");
    expect(reused.message).toContain("未重复创建");
    expect(reused.sequence).toBe("reused");
  });

  it("无权限、不存在、输入失效、未保存、冲突与水印缺失都有稳定提示", () => {
    const error = (code: string, status: number, message = "") => ({
      isAxiosError: true,
      response: { status, data: { code: status, message, data: { code } } },
    });
    expect(describeWorkflowReuseError(error("WORKFLOW_ACCESS_DENIED", 403, "当前用户无权访问上游工作流 wf-1"))).toMatchObject({
      code: "WORKFLOW_ACCESS_DENIED",
      status: 403,
    });
    expect(describeWorkflowReuseError(error("WORKFLOW_ACCESS_DENIED", 403)).message).toContain("无权访问");
    const missing = describeWorkflowReuseError(error("ASSET_NOT_FOUND", 404, "asset not found"));
    expect(missing.message).toContain("不存在或当前账号无权查看");
    expect(missing.message).not.toContain("asset not found");
    const bare404 = describeWorkflowReuseError({ response: { status: 404, data: { message: "找不到素材" } } });
    expect(bare404.message).toContain("不存在或当前账号无权查看");
    const bare403 = describeWorkflowReuseError({ response: { status: 403, data: { message: "原始内部拒绝理由" } } });
    expect(bare403.message).toContain("无权复用");
    expect(bare403.message).not.toContain("原始内部拒绝理由");
    expect(describeWorkflowReuseError(error("INPUT_UNAVAILABLE", 409)).message).toContain("输入素材已失效或无权访问");
    expect(describeWorkflowReuseError(error("WORKFLOW_NOT_SAVED", 409)).message).toContain("未保存上游工作流快照");
    expect(describeWorkflowReuseError(error("WORKFLOW_UNAVAILABLE", 409)).message).toContain("上游工作流或版本已过期或不可用");
    expect(describeWorkflowReuseError(error("IDEMPOTENCY_CONFLICT", 409)).message).toContain("复用请求与已有记录冲突");
    expect(describeWorkflowReuseError(error("IDEMPOTENCY_KEY_REQUIRED", 400)).message).toContain("复用请求编号");
    const generic = describeWorkflowReuseError({ isAxiosError: true, message: "Network Error" });
    expect(generic.message).toContain("网络异常");
    const fallback = describeWorkflowReuseError(new Error("boom"), "复用失败，请稍后重试");
    expect(fallback.message).toBe("boom");
  });

  it("每次复用请求生成唯一且长度合规的幂等编号", () => {
    const keys = new Set(Array.from({ length: 20 }, () => newWorkflowReuseKey()));
    expect(keys.size).toBe(20);
    for (const key of keys) {
      expect(key.trim().length).toBeGreaterThan(7);
      expect(key.length).toBeLessThanOrEqual(128);
    }
  });
});

describe("素材详情上游工作流面板接线", () => {
  const vue = source("../../src/components/assetLibrary/assetPreviewDialog.vue");

  it("展示结构化摘要、脱敏标记与失效/无权限提示", () => {
    expect(vue).toContain('data-testid="asset-workflow-section"');
    expect(vue).toContain('data-testid="asset-workflow-nodes"');
    expect(vue).toContain('data-testid="asset-workflow-links"');
    expect(vue).toContain('data-testid="asset-workflow-params"');
    expect(vue).toContain('data-testid="asset-workflow-references"');
    expect(vue).toContain('data-testid="asset-workflow-redactions"');
    expect(vue).toContain('data-testid="asset-workflow-status"');
    expect(vue).toContain('data-testid="asset-workflow-message"');
    expect(vue).toContain("workflowView");
    expect(vue).toContain("describeWorkflowInspection");
    expect(vue).toMatch(/data-testid="asset-workflow-message"[\s\S]*?role="alert"/);
  });

  it("提供检查、刷新与复用入口，复用受服务端结论和忙态约束", () => {
    expect(vue).toContain('data-testid="asset-workflow-check"');
    expect(vue).toContain('data-testid="asset-workflow-refresh"');
    expect(vue).toContain('data-testid="asset-workflow-reuse"');
    expect(vue).toContain("reuseAssetWorkflow");
    expect(vue).toContain("newWorkflowReuseKey");
    expect(vue).toContain("describeWorkflowReuseError");
    expect(vue).toContain("describeWorkflowReuseSuccess");
    expect(vue).toMatch(/:disabled="[^"]*workflowBusy[^"]*!workflowCanReuse[^"]*"/);
    expect(vue).toMatch(/@click="[^"]*reuseWorkflow[^"]*"/);
  });

  it("切换素材和关闭弹窗时清理上游工作流状态与在途请求", () => {
    expect(vue).toContain("workflowSeq");
    expect(vue).toMatch(/resetWorkflowInspection\(\)/);
    expect(vue).toMatch(/void loadWorkflowInspection\(\)/);
    expect(vue).toMatch(/workflowSeq\s*\+=\s*1/);
    expect(vue).toMatch(/workflowLoading\.value\s*=\s*false/);
  });
});
