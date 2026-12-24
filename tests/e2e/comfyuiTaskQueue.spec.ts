import { createServer } from "node:http";
import { expect, test } from "@playwright/test";
import { loginOrBootstrapAdmin } from "./e2eAdmin";

const authToken = "e2e-queue-secret-445566";
const tinyPng = Buffer.from(
  "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aXe0AAAAASUVORK5CYII=",
  "base64",
);

const objectInfoJson = JSON.stringify({
  CheckpointLoaderSimple: {
    input: { required: { ckpt_name: [["sd_xl_base_1.0.safetensors"]] } },
    output_node: false,
  },
  CLIPTextEncode: {
    input: { required: { text: ["STRING", {}], clip: ["CLIP"] } },
    output_node: false,
  },
  KSampler: {
    input: { required: { seed: ["INT", {}], steps: ["INT", {}] } },
    output_node: false,
  },
  SaveImage: {
    input: { required: { filename_prefix: ["STRING", {}], images: ["IMAGE"] } },
    output_node: true,
  },
});

let comfyUrl = "";
let promptSeq = 0;
let holdHistory = false;
let currentRunningPromptId: string | null = null;
const cancelledPromptIds = new Set<string>();
const submittedPrompts: string[] = [];

const mockComfy = createServer((request, response) => {
  if (request.headers.authorization !== `Bearer ${authToken}`) {
    response.writeHead(401).end();
    return;
  }
  const url = request.url || "";
  if (url === "/system_stats") {
    response.writeHead(200, { "Content-Type": "application/json" });
    response.end(JSON.stringify({
      system: { comfyui_version: "0.3.30", os: "posix" },
      devices: [{ name: "cuda:0 RTX 4090" }],
    }));
    return;
  }
  if (url === "/object_info") {
    response.writeHead(200, { "Content-Type": "application/json" });
    response.end(objectInfoJson);
    return;
  }
  if (url === "/prompt" && request.method === "POST") {
    const chunks: Buffer[] = [];
    request.on("data", (chunk) => chunks.push(Buffer.from(chunk)));
    request.on("end", () => {
      const body = JSON.parse(Buffer.concat(chunks).toString("utf8")) as {
        prompt?: Record<string, { inputs?: { text?: string } }>;
      };
      const text = body.prompt?.["6"]?.inputs?.text ?? "";
      submittedPrompts.push(text);
      const promptId = `e2e-q-${++promptSeq}`;
      currentRunningPromptId = promptId;
      response.writeHead(200, { "Content-Type": "application/json" });
      response.end(JSON.stringify({ prompt_id: promptId }));
    });
    return;
  }
  if (url === "/queue") {
    const running = currentRunningPromptId && !cancelledPromptIds.has(currentRunningPromptId)
      ? [[0, currentRunningPromptId]]
      : [];
    response.writeHead(200, { "Content-Type": "application/json" });
    response.end(JSON.stringify({ queue_running: running, queue_pending: [] }));
    return;
  }
  if (url.startsWith("/api/jobs/") && url.endsWith("/cancel") && request.method === "POST") {
    const pid = url.slice("/api/jobs/".length, -"/cancel".length);
    cancelledPromptIds.add(pid);
    if (currentRunningPromptId === pid) {
      currentRunningPromptId = null;
    }
    response.writeHead(200, { "Content-Type": "application/json" });
    response.end("{}");
    return;
  }
  if (url.startsWith("/history/")) {
    const promptId = url.slice("/history/".length);
    if (holdHistory || cancelledPromptIds.has(promptId)) {
      response.writeHead(200, { "Content-Type": "application/json" });
      response.end("{}");
      return;
    }
    if (currentRunningPromptId === promptId) {
      currentRunningPromptId = null;
    }
    response.writeHead(200, { "Content-Type": "application/json" });
    response.end(JSON.stringify({
      [promptId]: {
        status: { completed: true, status_str: "success" },
        outputs: {
          "9": {
            images: [{ filename: `${promptId}.png`, subfolder: "", type: "output" }],
          },
        },
      },
    }));
    return;
  }
  if (url.startsWith("/view?")) {
    response.writeHead(200, { "Content-Type": "image/png" });
    response.end(tinyPng);
    return;
  }
  response.writeHead(404).end();
});

test.beforeAll(async () => {
  await new Promise<void>((resolve) => mockComfy.listen(0, "127.0.0.1", resolve));
  const address = mockComfy.address();
  if (!address || typeof address === "string") throw new Error("模拟 ComfyUI 启动失败");
  comfyUrl = `http://127.0.0.1:${address.port}`;
});

test.afterAll(() => {
  mockComfy.close();
});

test("ComfyUI 实例任务队列展示、排队与运行取消及画布刷新重连恢复", async ({ page }) => {
  const admin = await loginOrBootstrapAdmin(page);
  expect(admin.role).toBe("admin");

  // 1. 创建公共实例并发布且启用工作流
  const instResp = await page.request.post("/api/comfyui/instances", {
    data: {
      name: "E2E 队列实例",
      scope: "public",
      endpointUrl: comfyUrl,
      authType: "bearer",
      auth: { token: authToken },
      accessPolicy: "all_creators",
    },
  });
  await expect(instResp).toBeOK();
  const instanceId = ((await instResp.json()) as { data: { id: string } }).data.id;

  try {
  const wfResp = await page.request.post(`/api/comfyui/instances/${instanceId}/workflows`, {
    data: {
      scope: "public",
      definition: {
        name: "队列验证模型",
        modelId: "queueE2eModel",
        mediaType: "image",
        generationMode: "text2image",
        workflowJson: {
          "4": { class_type: "CheckpointLoaderSimple", inputs: { ckpt_name: "sd_xl_base_1.0.safetensors" } },
          "6": { class_type: "CLIPTextEncode", inputs: { text: "", clip: ["4", 1] } },
          "3": { class_type: "KSampler", inputs: { seed: 1, steps: 20 } },
          "9": { class_type: "SaveImage", inputs: { filename_prefix: "QueueE2E", images: ["3", 0] } },
        },
        inputs: { prompt: { enabled: true, required: true }, customParameters: [] },
        bindings: [{ nodeId: "6", inputName: "text", kind: "input", source: "prompt" }],
        outputs: [{ nodeId: "9", mediaType: "image", field: "images" }],
      },
    },
  });
  await expect(wfResp).toBeOK();
  const workflowId = ((await wfResp.json()) as { data: { id: string } }).data.id;
  await expect(await page.request.post(`/api/comfyui/workflows/${workflowId}/publish`, { data: {} })).toBeOK();
  await expect(await page.request.put(`/api/comfyui/workflows/${workflowId}/enabled`, { data: { enabled: true } })).toBeOK();

  // 创建项目供队列与画布使用
  const projResp = await page.request.post("/api/workspaces/projects", {
    data: { name: "队列重连项目" },
  });
  await expect(projResp).toBeOK();
  const projectData = ((await projResp.json()) as { data: { id: number } }).data;

  // 2. 挂起 ComfyUI 历史完成态，提交 1 个运行中任务 + 1 个排队中任务
  holdHistory = true;
  const submit1 = await page.request.post("/api/ai/media/tasks", {
    data: {
      projectId: projectData.id,
      mediaType: "image",
      providerId: instanceId,
      modelId: "queueE2eModel",
      prompt: "队列运行任务一号",
      outputDirectory: "assets/e2eQueue1",
    },
  });
  await expect(submit1).toBeOK();
  const task1Id = ((await submit1.json()) as { data: { id: string } }).data.id;

  // 等待 task1 进入 running
  await expect.poll(async () => {
    const r = await page.request.get(`/api/ai/media/tasks/${task1Id}`);
    const body = (await r.json()) as { data: { status: string } };
    return body.data.status;
  }, { timeout: 10000 }).toBe("running");

  const submit2 = await page.request.post("/api/ai/media/tasks", {
    data: {
      projectId: projectData.id,
      mediaType: "image",
      providerId: instanceId,
      modelId: "queueE2eModel",
      prompt: "队列排队任务二号",
      outputDirectory: "assets/e2eQueue2",
    },
  });
  await expect(submit2).toBeOK();
  const task2Id = ((await submit2.json()) as { data: { id: string } }).data.id;

  // 3. 在设置 -> 媒体模型供应商 -> 打开实例「任务队列」查看实时状态并取消排队中与运行中任务
  await page.goto("/#/home");
  await page.reload();
  await page.getByRole("button", { name: "设置", exact: true }).click();
  await page.getByRole("button", { name: "媒体模型供应商", exact: true }).click();

  const card = page.locator(".instanceCard", { hasText: "E2E 队列实例" });
  await expect(card).toBeVisible();
  await card.getByRole("button", { name: "任务队列" }).click();

  const dialog = page.getByRole("dialog", { name: /ComfyUI 工作流：E2E 队列实例/ });
  await expect(dialog).toBeVisible();

  const task2Card = dialog.locator(`.taskCard[data-task-id="${task2Id}"]`);
  const task1Card = dialog.locator(`.taskCard[data-task-id="${task1Id}"]`);
  await expect(task2Card).toBeVisible({ timeout: 10000 });
  await expect(task1Card).toBeVisible({ timeout: 10000 });
  await expect(task2Card).toContainText("排队中");
  await expect(task1Card).toContainText("生成中");
  await expect(task1Card).toContainText("v1");

  // 取消排队中的任务二号 -> 不会提交至 ComfyUI
  await task2Card.getByRole("button", { name: "取消任务" }).click();
  await expect(task2Card).toContainText("已取消", { timeout: 10000 });
  expect(submittedPrompts).not.toContain("队列排队任务二号");

  // 取消运行中的任务一号 -> 触发定向取消
  await task1Card.getByRole("button", { name: "取消任务" }).click();
  await expect(task1Card).toContainText("已取消", { timeout: 10000 });

  // 关闭弹窗并进入项目画布，验证页面刷新后的任务重连恢复
  await page.keyboard.press("Escape");
  await page.keyboard.press("Escape");

  await page.goto("/#/home");
  await page.getByText("队列重连项目").click();
  await expect(page.locator(".vue-flow__pane")).toBeVisible({ timeout: 15000 });

  const canvasPicker = page.getByRole("button", { name: "切换画布" });
  await expect(canvasPicker).toBeEnabled({ timeout: 15000 });
  await expect(canvasPicker).toContainText("画布1", { timeout: 15000 });
  await page.locator(".vue-flow__pane").dblclick({ position: { x: 160, y: 180 } });
  const imageMenuItem = page.getByRole("menuitem", { name: "图片生成", exact: true });
  await expect(imageMenuItem).toBeVisible();
  await imageMenuItem.click();
  const imageNode = page.locator(".vue-flow__node-imageGenerationNode").first();
  await expect(imageNode).toBeVisible();
  await imageNode.click();

  // 确保画布已将新节点保存至磁盘，以便刷新页面后该节点依然存在
  const promptArea = page.locator(".promptCard .el-textarea__inner, .promptCard [contenteditable='true']").first();
  await promptArea.click();
  await page.keyboard.type("画布刷新重连恢复任务");
  await page.waitForTimeout(1200);

  await imageNode.locator(".promptCard .el-select.modelSelect").click();
  await page.getByRole("option", { name: "队列验证模型" }).click();
  const beforeCanvasSubmit = submittedPrompts.length;
  await page.getByRole("button", { name: "生成图片", exact: true }).click();

  // 等待后端已将画布任务提交至模拟 ComfyUI（仍在 holdHistory 挂起中）
  await expect.poll(() => submittedPrompts.length, { timeout: 15000 }).toBe(beforeCanvasSubmit + 1);
  expect(submittedPrompts[submittedPrompts.length - 1]).toBe("画布刷新重连恢复任务");

  // 任务执行期间刷新浏览器页面 -> 前端重连查询已有任务，不应重复提交
  await page.reload();
  await expect(page.locator(".vue-flow__node-imageGenerationNode").first()).toBeVisible({ timeout: 15000 });

  // 释放 ComfyUI 历史完成态 -> 节点自动恢复并展示已落盘的生成图片
  holdHistory = false;
  const reloadedNode = page.locator(".vue-flow__node-imageGenerationNode").first();
  await expect(reloadedNode.getByRole("img", { name: "生成图片", exact: true })).toBeVisible({ timeout: 20000 });
  expect(submittedPrompts.length).toBe(beforeCanvasSubmit + 1);
  } finally {
    await page.request.delete(`/api/comfyui/instances/${instanceId}`).catch(() => {});
  }
});
