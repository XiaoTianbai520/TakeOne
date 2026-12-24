import { createServer } from "node:http";
import { expect, test } from "@playwright/test";
import { loginOrBootstrapAdmin } from "./e2eAdmin";

const authToken = "e2e-wf-secret-112233";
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
const submittedPrompts: Array<Record<string, unknown>> = [];

const mockComfy = createServer((request, response) => {
  const auth = request.headers.authorization;
  if (auth !== `Bearer ${authToken}`) {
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
      const body = JSON.parse(Buffer.concat(chunks).toString("utf8")) as Record<string, unknown>;
      submittedPrompts.push(body);
      const promptId = `e2e-prompt-${++promptSeq}`;
      response.writeHead(200, { "Content-Type": "application/json" });
      response.end(JSON.stringify({ prompt_id: promptId }));
    });
    return;
  }
  if (url.startsWith("/history/")) {
    const promptId = url.slice("/history/".length);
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

function buildWorkflowGraph(ckptName: string) {
  return JSON.stringify({
    "4": { class_type: "CheckpointLoaderSimple", inputs: { ckpt_name: ckptName } },
    "6": { class_type: "CLIPTextEncode", inputs: { text: "", clip: ["4", 1] } },
    "3": { class_type: "KSampler", inputs: { seed: 1, steps: 20 } },
    "9": { class_type: "SaveImage", inputs: { filename_prefix: "TakeOne", images: ["3", 0] } },
  }, null, 2);
}

test("ComfyUI 工作流全链路：导入 JSON、验证失败修复发布、试运行并在画布生成图片", async ({ page }) => {
  const admin = await loginOrBootstrapAdmin(page);
  expect(admin.role).toBe("admin");

  // 通过 API 添加公共 ComfyUI 实例，聚焦验证工作流管理与画布生成 E2E
  const createdInstance = await page.request.post("/api/comfyui/instances", {
    data: {
      name: "E2E 工作流实例",
      scope: "public",
      endpointUrl: comfyUrl,
      authType: "bearer",
      auth: { token: authToken },
      accessPolicy: "all_creators",
    },
  });
  await expect(createdInstance).toBeOK();

  // 1. 打开设置 -> 媒体模型供应商 -> 管理工作流
  await page.goto("/#/home");
  await page.reload();
  await page.getByRole("button", { name: "设置", exact: true }).click();
  await page.getByRole("button", { name: "媒体模型供应商", exact: true }).click();

  const card = page.locator(".instanceCard", { hasText: "E2E 工作流实例" });
  await expect(card).toBeVisible();
  await card.getByRole("button", { name: "管理工作流" }).click();

  const workflowsDialog = page.getByRole("dialog", { name: /ComfyUI 工作流：E2E 工作流实例/ });
  await expect(workflowsDialog).toBeVisible();
  await workflowsDialog.getByRole("button", { name: "导入 ComfyUI API JSON" }).click();

  // 2. 导入含缺失模型文件的 JSON，配置自定义参数与绑定，先触发验证失败（保留草稿）
  const editorDialog = page.getByRole("dialog", { name: /导入 ComfyUI 工作流 JSON|编辑工作流：SDXL E2E 文生图/ });
  await expect(editorDialog).toBeVisible();
  await editorDialog.getByRole("textbox", { name: "工作流名称" }).fill("SDXL E2E 文生图");
  await editorDialog.getByRole("textbox", { name: "媒体模型 ID" }).fill("sdxlE2eImage");
  await editorDialog.getByRole("textbox", { name: "ComfyUI API JSON" }).fill(buildWorkflowGraph("missing_ckpt.safetensors"));
  await expect(editorDialog.getByText("已识别 4 个 API 节点")).toBeVisible();

  // 添加自定义参数 steps
  await editorDialog.getByRole("button", { name: "添加参数" }).click();
  await editorDialog.getByRole("textbox", { name: "自定义参数名", exact: true }).fill("steps");
  await editorDialog.getByRole("textbox", { name: "自定义参数名称", exact: true }).fill("步数");
  await editorDialog.getByRole("textbox", { name: "自定义参数默认值", exact: true }).fill("24");

  // 添加绑定：6.text -> prompt
  await editorDialog.getByRole("button", { name: "添加绑定" }).click();
  const bindingRows = editorDialog.locator(".bindingRow");
  await bindingRows.nth(0).locator(".el-select").nth(0).click();
  await page.getByRole("option", { name: "#6 CLIPTextEncode" }).click();
  await bindingRows.nth(0).locator(".el-select").nth(1).click();
  await page.getByRole("option", { name: "text", exact: true }).click();

  // 添加绑定：3.steps -> custom.steps
  await editorDialog.getByRole("button", { name: "添加绑定" }).click();
  await bindingRows.nth(1).locator(".el-select").nth(0).click();
  await page.getByRole("option", { name: "#3 KSampler" }).click();
  await bindingRows.nth(1).locator(".el-select").nth(1).click();
  await page.getByRole("option", { name: "steps", exact: true }).click();
  await bindingRows.nth(1).locator(".el-select").nth(3).click();
  await page.getByRole("option", { name: /custom\.steps/ }).click();

  // 先点击验证：应报告缺失模型文件且保留草稿
  await editorDialog.getByRole("button", { name: "验证工作流" }).click();
  await expect(editorDialog.getByRole("alert")).toContainText("MISSING_MODEL_FILE");
  await expect(editorDialog.getByRole("textbox", { name: "工作流名称" })).toHaveValue("SDXL E2E 文生图");

  // 3. 修复模型文件后发布版本
  await editorDialog.getByRole("textbox", { name: "ComfyUI API JSON" }).fill(buildWorkflowGraph("sd_xl_base_1.0.safetensors"));
  await editorDialog.getByRole("button", { name: "发布版本" }).click();
  await expect(editorDialog).toBeHidden();

  const wfCard = workflowsDialog.locator(".workflowCard", { hasText: "SDXL E2E 文生图" });
  await expect(wfCard).toBeVisible();
  await expect(wfCard.getByText("已发布 v1")).toBeVisible();

  // 4. 试运行验证真实提交与图片预览
  await wfCard.getByRole("button", { name: "试运行" }).click();
  const dryRunDialog = page.getByRole("dialog", { name: /试运行工作流：SDXL E2E 文生图/ });
  await expect(dryRunDialog).toBeVisible();
  await dryRunDialog.getByRole("textbox", { name: "试运行提示词" }).fill("试运行古风山谷");
  await dryRunDialog.getByRole("button", { name: "开始试运行" }).click();
  await expect(dryRunDialog.getByRole("img", { name: "试运行生成预览" })).toBeVisible();
  await dryRunDialog.getByRole("button", { name: "关闭", exact: true }).click();
  await expect(dryRunDialog).toBeHidden();

  // 关闭设置弹窗并创建项目进入画布
  await page.keyboard.press("Escape");
  await page.keyboard.press("Escape");

  // 5. 新建项目并在画布中使用该已发布模型生成图片
  await page.goto("/#/home");
  await page.getByRole("button", { name: "新建项目", exact: true }).click();
  const createDialog = page.getByRole("dialog", { name: "新建项目" });
  await createDialog.getByRole("textbox").fill("ComfyUI 画布项目");
  await createDialog.getByRole("button", { name: "创建" }).click();
  await expect(page.locator(".vue-flow__pane")).toBeVisible();

  // 等待画布就绪后双击空白处打开节点菜单，再添加图片生成节点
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

  // 选择 SDXL E2E 文生图，并且自定义参数「步数」可展示
  await imageNode.locator(".promptCard .el-select.modelSelect").click();
  await page.getByRole("option", { name: "SDXL E2E 文生图" }).click();
  const settingsBtn = page.getByRole("button", { name: "图片生成设置" });
  await expect(settingsBtn).toBeEnabled();
  await settingsBtn.click();
  await expect(page.getByText("工作流参数")).toBeVisible();
  await expect(page.getByText("步数")).toBeVisible();
  await settingsBtn.click();

  // 输入提示词并触发生成
  const promptArea = page.locator(".promptCard .el-textarea__inner, .promptCard [contenteditable='true']").first();
  await promptArea.click();
  await page.keyboard.type("画布水墨古亭飞雪");

  const beforeCount = submittedPrompts.length;
  await page.getByRole("button", { name: "生成图片", exact: true }).click();

  await expect(imageNode.getByRole("img", { name: "生成图片", exact: true })).toBeVisible({ timeout: 20000 });
  expect(submittedPrompts.length).toBeGreaterThan(beforeCount);
  const lastSubmitted = submittedPrompts[submittedPrompts.length - 1] as {
    prompt?: Record<string, { inputs?: Record<string, unknown> }>;
  };
  expect(lastSubmitted.prompt?.["6"]?.inputs?.text).toBe("画布水墨古亭飞雪");
  expect(lastSubmitted.prompt?.["3"]?.inputs?.steps).toBe(24);
});
