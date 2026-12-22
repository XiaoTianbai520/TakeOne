import fs from "node:fs";
import { fileURLToPath } from "node:url";
import { describe, expect, it } from "vitest";
import {
  WORKFLOW_RETENTION_HINT,
  buildWorkflowRetentionInput,
  isWorkflowRetentionEnabled,
} from "@/nodes/nodeCore/workflowRetention";

function source(relative: string): string {
  return fs.readFileSync(fileURLToPath(new URL(relative, import.meta.url)), "utf8").replace(/\r\n/g, "\n");
}

describe("上游工作流保留选项纯逻辑", () => {
  it("缺省与任何非严格 true 的值都不启用保留", () => {
    expect(isWorkflowRetentionEnabled(undefined)).toBe(false);
    expect(isWorkflowRetentionEnabled(null)).toBe(false);
    expect(isWorkflowRetentionEnabled(false)).toBe(false);
    expect(isWorkflowRetentionEnabled("true")).toBe(false);
    expect(isWorkflowRetentionEnabled(1)).toBe(false);
    expect(isWorkflowRetentionEnabled(true)).toBe(true);
  });

  it("默认关闭时提交 preserveWorkflow=false 且不改写原始请求", () => {
    const base = { providerId: "p1", modelId: "m1", prompt: "一只猫", images: [{ path: "refs/a.png" }] };
    const request = buildWorkflowRetentionInput(base, undefined);
    expect(request).toEqual({ ...base, preserveWorkflow: false });
    expect(request).not.toBe(base);
    expect(base).not.toHaveProperty("preserveWorkflow");
  });

  it("显式勾选后提交 preserveWorkflow=true，并保留原请求字段", () => {
    const base = { providerId: "p1", modelId: "m1", prompt: "一只猫", preserveWorkflow: false };
    const request = buildWorkflowRetentionInput(base, true);
    expect(request.preserveWorkflow).toBe(true);
    expect(request.prompt).toBe("一只猫");
    expect((request as Record<string, unknown>).images).toBeUndefined();
  });

  it("旧请求中残留的 preserveWorkflow=true 不会被当成显式选择", () => {
    const base = { prompt: "旧任务", preserveWorkflow: true };
    expect(buildWorkflowRetentionInput(base, undefined).preserveWorkflow).toBe(false);
    expect(buildWorkflowRetentionInput(base, "true").preserveWorkflow).toBe(false);
  });

  it("选项说明写明保存范围、剔除范围，并明确默认关闭", () => {
    expect(WORKFLOW_RETENTION_HINT).toContain("工作流版本");
    expect(WORKFLOW_RETENTION_HINT).toContain("节点");
    expect(WORKFLOW_RETENTION_HINT).toContain("连接");
    expect(WORKFLOW_RETENTION_HINT).toContain("参数");
    expect(WORKFLOW_RETENTION_HINT).toContain("输入");
    expect(WORKFLOW_RETENTION_HINT).toContain("凭据");
    expect(WORKFLOW_RETENTION_HINT).toContain("令牌");
    expect(WORKFLOW_RETENTION_HINT).toContain("临时地址");
    expect(WORKFLOW_RETENTION_HINT).toContain("默认关闭");
  });
});

describe("节点保存处的显式保留入口接线", () => {
  const nodes = [
    "imageGenerationNode",
    "videoGenerationNode",
    "audioGenerationNode",
  ];

  for (const node of nodes) {
    it(`${node} 默认关闭、说明范围、仅显式勾选才提交保留标记`, () => {
      const text = source(`../../src/nodes/${node}/index.vue`);
      expect(text).toContain('from "@/nodes/nodeCore/workflowRetention"');
      expect(text).toContain("buildWorkflowRetentionInput");
      expect(text).toContain('from "@/nodes/nodeCore/components/workflowRetentionOption.vue"');
      expect(text).toContain('data.value.preserveWorkflow ??= false;');
      expect(text).toMatch(/<workflowRetentionOption[\s\S]*?v-model="data\.preserveWorkflow"/);
      const checkbox = text.indexOf("<workflowRetentionOption");
      const footer = text.indexOf('<div class="promptFooter">');
      expect(checkbox).toBeGreaterThan(0);
      expect(footer).toBeGreaterThan(checkbox);
      expect(text).toMatch(/return buildWorkflowRetentionInput\(\{[\s\S]*?\},\s*data\.value\.preserveWorkflow\);/);
      expect(text).toMatch(/const data = computed\(\(\) => node\.data as \{[\s\S]*?preserveWorkflow\?:\s*boolean;/);
    });
  }

  it("共享选项组件是受控复选框，禁用时不可改值且带无障碍说明", () => {
    const vue = source("../../src/nodes/nodeCore/components/workflowRetentionOption.vue");
    expect(vue).toContain('data-testid="workflow-retention-option"');
    expect(vue).toContain('data-testid="workflow-retention-checkbox"');
    expect(vue).toContain('data-testid="workflow-retention-hint"');
    expect(vue).toMatch(/type="checkbox"/);
    expect(vue).toMatch(/:checked="modelValue"/);
    expect(vue).toMatch(/:disabled="disabled"/);
    expect(vue).toMatch(/emit\("update:modelValue",\s*\(event\.target as HTMLInputElement\)\.checked\)/);
    expect(vue).toContain("WORKFLOW_RETENTION_HINT");
    expect(vue).toMatch(/<label[\s\S]*?data-testid="workflow-retention-option"[\s\S]*?data-testid="workflow-retention-hint"[\s\S]*?<\/label>/);
  });
});
