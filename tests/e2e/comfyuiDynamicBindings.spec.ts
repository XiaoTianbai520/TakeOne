import { createServer } from "node:http";
import { expect, test } from "@playwright/test";
import { loginOrBootstrapAdmin } from "./e2eAdmin";

const authToken = "e2e-bind-secret-998877";

function buildMinimalMp4(): Buffer {
  const ftyp = Buffer.alloc(20);
  ftyp.writeUInt32BE(20, 0);
  ftyp.write("ftypisom", 4, "ascii");
  ftyp.writeUInt32BE(512, 12);
  ftyp.write("isom", 16, "ascii");

  const mvhd = Buffer.alloc(32);
  mvhd.writeUInt32BE(32, 0);
  mvhd.write("mvhd", 4, "ascii");
  mvhd.writeUInt32BE(1000, 20);
  mvhd.writeUInt32BE(5000, 24);

  const moov = Buffer.alloc(8 + mvhd.length);
  moov.writeUInt32BE(moov.length, 0);
  moov.write("moov", 4, "ascii");
  mvhd.copy(moov, 8);
  return Buffer.concat([ftyp, moov]);
}

const validMp4 = buildMinimalMp4();
const validFlac = Buffer.from([
  0x66, 0x4c, 0x61, 0x43, 0x00, 0x00, 0x00, 0x22,
  0x10, 0x00, 0x10, 0x00, 0x00, 0x00, 0x00, 0x00,
  0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
]);

const objectInfoJson = JSON.stringify({
  MiniMaxH3ImageToVideo: {
    input: {
      required: {
        prompt: ["STRING", {}],
        width: ["INT", {}],
        height: ["INT", {}],
        length: ["INT", {}],
      },
    },
    output_node: false,
  },
  BasicScheduler: {
    input: { required: { steps: ["INT", {}] } },
    output_node: false,
  },
  SaveVideo: {
    input: { required: { video: ["VIDEO"], filename_prefix: ["STRING", {}] } },
    output_node: true,
  },
  LoadAudio: {
    input: { required: { audio: ["STRING", {}] } },
    output_node: false,
  },
  BreezeTTS2VoiceClone: {
    input: { required: { text: ["STRING", {}], reference_audio: ["AUDIO"], max_new_tokens: ["INT", {}] } },
    output_node: false,
  },
  SaveAudioAdvanced: {
    input: { required: { audio: ["AUDIO"], format: [["flac", "mp3", "opus"]] } },
    output_node: true,
  },
});

let comfyUrl = "";
let promptSeq = 0;
const submittedPrompts: Array<{ prompt?: Record<string, { class_type?: string; inputs?: Record<string, unknown> }> }> = [];

const mockComfy = createServer((request, response) => {
  if (request.headers.authorization !== `Bearer ${authToken}`) {
    response.writeHead(401).end();
    return;
  }
  const url = request.url || "";
  if (url === "/system_stats") {
    response.writeHead(200, { "Content-Type": "application/json" });
    response.end(JSON.stringify({ system: { comfyui_version: "0.3.30" }, devices: [{ name: "cuda:0" }] }));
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
        prompt?: Record<string, { class_type?: string; inputs?: Record<string, unknown> }>;
      };
      submittedPrompts.push(body);
      const promptId = `e2e-bind-${++promptSeq}`;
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
          "14": { videos: [{ filename: `${promptId}.mp4`, subfolder: "", type: "output" }] },
          "9": { audio: [{ filename: `${promptId}.flac`, subfolder: "", type: "output" }] },
        },
      },
    }));
    return;
  }
  if (url.startsWith("/view?")) {
    const isFlac = url.includes(".flac");
    response.writeHead(200, { "Content-Type": isFlac ? "audio/flac" : "video/mp4" });
    response.end(isFlac ? validFlac : validMp4);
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

test("ComfyUI 动态绑定与多参考工作流：界面配置派生绑定并在画布视频/音频节点验证生效与预校验", async ({ page }) => {
  const admin = await loginOrBootstrapAdmin(page);
  expect(admin.role).toBe("admin");

  const instRes = await page.request.post("/api/comfyui/instances", {
    data: {
      name: "E2E 动态绑定实例",
      scope: "public",
      endpointUrl: comfyUrl,
      authType: "bearer",
      auth: { token: authToken },
      accessPolicy: "all_creators",
    },
  });
  await expect(instRes).toBeOK();
  const instJson = await instRes.json() as { data: { id: string } };
  const instanceId = instJson.data.id;

  // 通过 API 注册并发布一个需要必填参考音频的自定义音频工作流，用于验证画布音频节点预校验与动态参数展示
  const audioDraftRes = await page.request.post(`/api/comfyui/instances/${instanceId}/workflows`, {
    data: {
      scope: "public",
      definition: {
        name: "E2E 条件声音克隆",
        modelId: "e2eVoiceClone",
        mediaType: "audio",
        generationMode: "voice_clone",
        workflowJson: {
          "2": { class_type: "LoadAudio", inputs: { audio: "" } },
          "4": { class_type: "BreezeTTS2VoiceClone", inputs: { text: "", reference_audio: ["2", 0], max_new_tokens: 400 } },
          "9": { class_type: "SaveAudioAdvanced", inputs: { audio: ["4", 0], format: "flac" } },
        },
        inputs: {
          prompt: { enabled: true, required: true },
          supportedFormats: ["wav", "mp3"],
          customParameters: [
            { name: "cfgScale", label: "克隆强度", type: "number", default: 1.5, min: 0.5, max: 5.0, step: 0.5 },
          ],
          referenceInputs: {
            audios: { enabled: true, required: true, minCount: 1, maxCount: 1, acceptsTranscript: true },
          },
        },
        bindings: [
          { nodeId: "2", inputName: "audio", kind: "input", source: "ref.audios[0]" },
          { nodeId: "4", inputName: "text", kind: "input", source: "prompt" },
          {
            nodeId: "4",
            inputName: "max_new_tokens",
            kind: "derived",
            operator: "textFrameBudget",
            params: { source: "prompt", multiplier: 3, min: 400, max: 3000 },
          },
        ],
        outputs: [{ nodeId: "9", mediaType: "audio", field: "audio" }],
      },
    },
  });
  await expect(audioDraftRes).toBeOK();
  const audioWfId = ((await audioDraftRes.json()) as { data: { id: string } }).data.id;
  await expect(await page.request.post(`/api/comfyui/workflows/${audioWfId}/publish`, { data: {} })).toBeOK();

  // 1. 在设置界面通过编辑器导入并配置带有 derived 派生算子与自定义参数的视频工作流
  await page.goto("/#/home");
  await page.reload();
  await page.getByRole("button", { name: "设置", exact: true }).click();
  await page.getByRole("button", { name: "媒体模型供应商", exact: true }).click();

  const card = page.locator(".instanceCard", { hasText: "E2E 动态绑定实例" });
  await expect(card).toBeVisible();
  await card.getByRole("button", { name: "管理工作流" }).click();

  const workflowsDialog = page.getByRole("dialog", { name: /ComfyUI 工作流：E2E 动态绑定实例/ });
  await expect(workflowsDialog).toBeVisible();
  await workflowsDialog.getByRole("button", { name: "导入 ComfyUI API JSON" }).click();

  const editorDialog = page.getByRole("dialog", { name: /导入 ComfyUI 工作流 JSON/ });
  await expect(editorDialog).toBeVisible();
  await editorDialog.getByRole("textbox", { name: "工作流名称" }).fill("E2E 动态帧率视频");
  await editorDialog.getByRole("textbox", { name: "媒体模型 ID" }).fill("e2eDynamicVideo");

  // 切换媒体类型为视频
  await editorDialog.locator(".metaGrid .el-select").first().click();
  await page.getByRole("option", { name: "视频 (video)" }).click();

  const videoGraph = JSON.stringify({
    "5": { class_type: "MiniMaxH3ImageToVideo", inputs: { prompt: "", width: 608, height: 352, length: 124 } },
    "7": { class_type: "BasicScheduler", inputs: { steps: 20 } },
    "14": { class_type: "SaveVideo", inputs: { video: ["5", 0], filename_prefix: "e2eVid" } },
  }, null, 2);
  await editorDialog.getByRole("textbox", { name: "ComfyUI API JSON" }).fill(videoGraph);
  await expect(editorDialog.getByText("已识别 3 个 API 节点")).toBeVisible();

  await editorDialog.getByRole("textbox", { name: "支持时长" }).fill("5, 8");

  // 添加自定义参数 profile (select: official, turbo4, default turbo4)
  await editorDialog.getByRole("button", { name: "添加参数" }).click();
  await editorDialog.getByRole("textbox", { name: "自定义参数名", exact: true }).fill("profile");
  await editorDialog.getByRole("textbox", { name: "自定义参数名称", exact: true }).fill("加速档位");
  await editorDialog.locator(".paramRow .el-select").first().click();
  await page.getByRole("option", { name: "下拉 (select)" }).click();
  await editorDialog.getByRole("textbox", { name: "自定义参数默认值", exact: true }).fill("turbo4");
  await editorDialog.getByRole("textbox", { name: "下拉选项", exact: true }).fill("official, turbo4");

  // 绑定 1：5.prompt <- prompt
  await editorDialog.getByRole("button", { name: "添加绑定" }).click();
  const bindingCards = editorDialog.locator(".bindingCard");
  await bindingCards.nth(0).locator(".bindingRow .el-select").nth(0).click();
  await page.getByRole("option", { name: "#5 MiniMaxH3ImageToVideo" }).click();
  await bindingCards.nth(0).locator(".bindingRow .el-select").nth(1).click();
  await page.getByRole("option", { name: "prompt", exact: true }).click();

  // 绑定 2：5.length <- derived durationToFrames (17k+5 网格)
  await editorDialog.getByRole("button", { name: "添加绑定" }).click();
  await bindingCards.nth(1).locator(".bindingRow .el-select").nth(0).click();
  await page.getByRole("option", { name: "#5 MiniMaxH3ImageToVideo" }).click();
  await bindingCards.nth(1).locator(".bindingRow .el-select").nth(1).click();
  await page.getByRole("option", { name: "length", exact: true }).click();
  await bindingCards.nth(1).locator(".bindingRow .el-select").nth(2).click();
  await page.getByRole("option", { name: "派生计算", exact: true }).click();
  await bindingCards.nth(1).locator(".bindingRow .el-select").nth(3).click();
  await page.getByRole("option", { name: /durationToFrames/ }).click();

  // 绑定 3：7.steps <- derived mapLookup (official:20, turbo4:4)
  await editorDialog.getByRole("button", { name: "添加绑定" }).click();
  await bindingCards.nth(2).locator(".bindingRow .el-select").nth(0).click();
  await page.getByRole("option", { name: "#7 BasicScheduler" }).click();
  await bindingCards.nth(2).locator(".bindingRow .el-select").nth(1).click();
  await page.getByRole("option", { name: "steps", exact: true }).click();
  await bindingCards.nth(2).locator(".bindingRow .el-select").nth(2).click();
  await page.getByRole("option", { name: "派生计算", exact: true }).click();
  await bindingCards.nth(2).locator(".bindingRow .el-select").nth(3).click();
  await page.getByRole("option", { name: /mapLookup/ }).click();
  await bindingCards.nth(2).getByRole("textbox", { name: "派生参数 JSON" }).fill(
    JSON.stringify({ source: "custom.profile", map: { official: 20, turbo4: 4 }, fallback: 20 }),
  );

  // 发布版本
  await editorDialog.getByRole("button", { name: "发布版本" }).click();
  await expect(editorDialog).toBeHidden();
  await expect(workflowsDialog.locator(".workflowCard", { hasText: "E2E 动态帧率视频" })).toBeVisible();

  // 2. 关闭设置弹窗并新建项目进入画布，验证视频节点的动态自定义参数与派生帧数生效
  await page.keyboard.press("Escape");
  await page.keyboard.press("Escape");
  await page.goto("/#/home");
  await page.reload();
  await page.getByRole("button", { name: "新建项目", exact: true }).click();
  const createDialog = page.getByRole("dialog", { name: "新建项目" });
  await createDialog.getByRole("textbox").fill("动态绑定画布项目");
  await createDialog.getByRole("button", { name: "创建" }).click();
  await expect(page.locator(".vue-flow__pane")).toBeVisible();
  const canvasPicker = page.getByRole("button", { name: "切换画布" });
  await expect(canvasPicker).toBeEnabled({ timeout: 15000 });
  await expect(canvasPicker).toContainText("画布1", { timeout: 15000 });

  // 收起默认停靠展开的 Agent 面板，避免遮挡画布右侧生成的音频节点操作按钮。
  const closeAgent = page.locator("#agentPanel").getByRole("button", { name: "关闭对话" });
  if (await closeAgent.isVisible()) await closeAgent.click();

  // 添加视频生成节点
  const pane = page.locator(".vue-flow__pane");
  await pane.dblclick({ position: { x: 160, y: 180 } });
  const videoMenuItem = page.getByRole("menuitem", { name: "视频生成", exact: true });
  await expect(videoMenuItem).toBeVisible();
  await videoMenuItem.click();
  const videoNode = page.locator(".vue-flow__node-videoGenerationNode").first();
  await expect(videoNode).toBeVisible();
  await videoNode.click();

  // 打开视频设置弹窗，验证自定义参数「加速档位」并切换时长为 8 秒
  await videoNode.locator(".promptCard .el-select.modelSelect").click();
  await page.getByRole("option", { name: "E2E 动态帧率视频" }).click();
  const videoSettingsBtn = page.getByRole("button", { name: "视频生成设置" });
  await expect(videoSettingsBtn).toBeEnabled();
  await videoSettingsBtn.click();
  await expect(page.getByText("工作流参数")).toBeVisible();
  await expect(page.getByText("加速档位")).toBeVisible();
  await page.locator(".generationSettings .outputField .el-select").first().click();
  await page.getByRole("option", { name: "8秒", exact: true }).click();
  await videoSettingsBtn.click();

  // 输入提示词并点击生成视频
  const promptArea = page.locator(".promptCard .el-textarea__inner, .promptCard [contenteditable='true']").first();
  await promptArea.click();
  await page.keyboard.type("赛博雨夜镜头推进");

  const beforeCount = submittedPrompts.length;
  await page.getByRole("button", { name: "生成视频", exact: true }).click();

  // 核实 ComfyUI 收到 8s -> 192 帧与 profile=turbo4 -> steps=4
  await expect.poll(() => submittedPrompts.length, { timeout: 20000 }).toBeGreaterThan(beforeCount);
  const submitted = submittedPrompts[submittedPrompts.length - 1];
  expect(submitted?.prompt?.["5"]?.inputs?.prompt).toBe("赛博雨夜镜头推进");
  expect(submitted?.prompt?.["5"]?.inputs?.length).toBe(192);
  expect(submitted?.prompt?.["7"]?.inputs?.steps).toBe(4);

  // 3. 添加音频生成节点，验证缺少必填参考音频时提交前即弹出清晰错误提示（不提交到 ComfyUI）
  await expect(canvasPicker).toBeEnabled();
  await pane.dblclick({ position: { x: 900, y: 180 } });
  const audioMenuItem = page.getByRole("menuitem", { name: "音频生成", exact: true });
  await expect(audioMenuItem).toBeVisible();
  await audioMenuItem.click();
  const audioNode = page.locator(".vue-flow__node-audioGenerationNode").first();
  await expect(audioNode).toBeVisible();
  await audioNode.click();

  await audioNode.locator(".promptCard .el-select.modelSelect").click();
  await page.getByRole("option", { name: "E2E 条件声音克隆" }).click();
  const audioSettingsBtn = page.getByRole("button", { name: "音频生成设置" });
  await expect(audioSettingsBtn).toBeEnabled();
  await audioSettingsBtn.click();
  await expect(page.getByText("参考转写")).toBeVisible();
  await expect(page.getByText("克隆强度")).toBeVisible();
  await audioSettingsBtn.click();

  const audioPromptArea = page.locator(".promptCard .el-textarea__inner, .promptCard [contenteditable='true']").last();
  await audioPromptArea.click();
  await page.keyboard.type("没有参考音频的克隆尝试");

  const promptsBeforeAudio = submittedPrompts.length;
  await page.getByRole("button", { name: "生成音频", exact: true }).click();
  await expect(page.getByText(/缺少必填参考素材：参考音频/)).toBeVisible({ timeout: 10000 });
  expect(submittedPrompts.length).toBe(promptsBeforeAudio);
});
