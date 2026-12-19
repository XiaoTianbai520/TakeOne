import { createServer } from "node:http";
import { expect, test } from "@playwright/test";
import { loginOrBootstrapAdmin } from "./e2eAdmin";

function buildMinimalWav(): Buffer {
  const sampleRate = 24000;
  const dataBytes = 4800;
  const wav = Buffer.alloc(44 + dataBytes);
  wav.write("RIFF", 0, "ascii");
  wav.writeUInt32LE(36 + dataBytes, 4);
  wav.write("WAVE", 8, "ascii");
  wav.write("fmt ", 12, "ascii");
  wav.writeUInt32LE(16, 16);
  wav.writeUInt16LE(1, 20);
  wav.writeUInt16LE(1, 22);
  wav.writeUInt32LE(sampleRate, 24);
  wav.writeUInt32LE(sampleRate * 2, 28);
  wav.writeUInt16LE(2, 32);
  wav.writeUInt16LE(16, 34);
  wav.write("data", 36, "ascii");
  wav.writeUInt32LE(dataBytes, 40);
  return wav;
}

const validWav = buildMinimalWav();
const validFlac = Buffer.from([
  0x66, 0x4c, 0x61, 0x43, 0x00, 0x00, 0x00, 0x22,
  0x10, 0x00, 0x10, 0x00, 0x00, 0x00, 0x00, 0x00,
  0x00, 0x00, 0x00, 0x00, 0x01, 0x02, 0x03, 0x04,
]);
const validMp3 = Buffer.from([
  0x49, 0x44, 0x33, 0x03, 0x00, 0x00, 0x00, 0x00,
  0x00, 0x00, 0xff, 0xfb, 0x90, 0x00, 0x00, 0x00,
]);

const breezeObjectInfoJson = JSON.stringify({
  BreezeTTS2LoadModel: {
    input: {
      required: {
        model: [["int8 hybrid (recommended)", "fp16"]],
        dtype: [["auto"]],
        device: [["auto"]],
        attention: [["auto"]],
        decode_mode: [["cuda_graphs"]],
        download_if_missing: ["BOOLEAN", {}],
      },
    },
    output_node: false,
  },
  LoadAudio: {
    input: { required: { audio: [["existing_clip.wav"], { audio_upload: true }] } },
    output_node: false,
  },
  BreezeWhisperTranscribe: {
    input: {
      required: {
        audio: ["AUDIO"],
        model: [["whisper-large-v3-turbo"]],
        dtype: [["auto"]],
        language: [["auto"]],
        task: [["transcribe"]],
        chunk_length_s: ["INT", {}],
        download_if_missing: ["BOOLEAN", {}],
      },
    },
    output_node: false,
  },
  BreezeTTS2VoiceDesign: {
    input: {
      required: {
        breeze_model: ["BREEZE_MODEL"],
        text: ["STRING", {}],
        instruction: ["STRING", {}],
        cfg_scale: ["FLOAT", {}],
        max_new_tokens: ["INT", {}],
        temperature: ["FLOAT", {}],
        top_k: ["INT", {}],
        top_p: ["FLOAT", {}],
        repetition_penalty: ["FLOAT", {}],
        depth_temperature: ["FLOAT", {}],
        depth_top_k: ["INT", {}],
        depth_top_p: ["FLOAT", {}],
        seed: ["INT", {}],
      },
    },
    output_node: false,
  },
  BreezeTTS2VoiceClone: {
    input: {
      required: {
        breeze_model: ["BREEZE_MODEL"],
        text: ["STRING", {}],
        reference_audio: ["AUDIO"],
        reference_text: ["STRING", {}],
        cfg_scale: ["FLOAT", {}],
        max_new_tokens: ["INT", {}],
        temperature: ["FLOAT", {}],
        top_k: ["INT", {}],
        top_p: ["FLOAT", {}],
        repetition_penalty: ["FLOAT", {}],
        depth_temperature: ["FLOAT", {}],
        depth_top_k: ["INT", {}],
        depth_top_p: ["FLOAT", {}],
        seed: ["INT", {}],
      },
    },
    output_node: false,
  },
  BreezeTTS2VoiceDirection: {
    input: {
      required: {
        breeze_model: ["BREEZE_MODEL"],
        text: ["STRING", {}],
        reference_audio: ["AUDIO"],
        reference_text: ["STRING", {}],
        instruction: ["STRING", {}],
        stitch_reference: [["none", "prepend"]],
        cfg_scale: ["FLOAT", {}],
        max_new_tokens: ["INT", {}],
        temperature: ["FLOAT", {}],
        top_k: ["INT", {}],
        top_p: ["FLOAT", {}],
        repetition_penalty: ["FLOAT", {}],
        depth_temperature: ["FLOAT", {}],
        depth_top_k: ["INT", {}],
        depth_top_p: ["FLOAT", {}],
        seed: ["INT", {}],
      },
    },
    output_node: false,
  },
  SaveAudioAdvanced: {
    input: {
      required: {
        audio: ["AUDIO"],
        filename_prefix: ["STRING", {}],
        format: [["flac", "mp3", "opus"]],
      },
    },
    output_node: true,
  },
});

let comfyUrl = "";
let promptSeq = 0;
let uploadCount = 0;
const submittedPrompts: Array<{ prompt?: Record<string, { class_type?: string; inputs?: Record<string, unknown> }> }> = [];
const promptFormatMap = new Map<string, string>();

const mockComfy = createServer((request, response) => {
  const url = request.url || "";
  if (url === "/system_stats") {
    response.writeHead(200, { "Content-Type": "application/json" });
    response.end(JSON.stringify({ system: { comfyui_version: "0.3.32" }, devices: [{ name: "cuda:0" }] }));
    return;
  }
  if (url === "/object_info") {
    response.writeHead(200, { "Content-Type": "application/json" });
    response.end(breezeObjectInfoJson);
    return;
  }
  if (url === "/upload/image" && request.method === "POST") {
    request.on("data", () => {});
    request.on("end", () => {
      const idx = ++uploadCount;
      response.writeHead(200, { "Content-Type": "application/json" });
      response.end(JSON.stringify({ name: `e2e_breeze_ref_${idx}.wav`, subfolder: "", type: "input" }));
    });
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
      const promptId = `e2e-breeze-${++promptSeq}`;
      const fmt = String(body.prompt?.["9"]?.inputs?.format ?? "flac");
      promptFormatMap.set(promptId, fmt);
      response.writeHead(200, { "Content-Type": "application/json" });
      response.end(JSON.stringify({ prompt_id: promptId }));
    });
    return;
  }
  if (url.startsWith("/history/")) {
    const promptId = url.slice("/history/".length);
    const fmt = promptFormatMap.get(promptId) ?? "flac";
    const ext = fmt === "mp3" ? ".mp3" : ".flac";
    response.writeHead(200, { "Content-Type": "application/json" });
    response.end(JSON.stringify({
      [promptId]: {
        status: { completed: true, status_str: "success" },
        outputs: {
          "9": { audio: [{ filename: `${promptId}${ext}`, subfolder: "", type: "output" }] },
        },
      },
    }));
    return;
  }
  if (url === "/queue") {
    response.writeHead(200, { "Content-Type": "application/json" });
    response.end(JSON.stringify({ queue_running: [], queue_pending: [] }));
    return;
  }
  if (url.startsWith("/view?")) {
    if (url.includes(".mp3")) {
      response.writeHead(200, { "Content-Type": "audio/mpeg" });
      response.end(validMp3);
    } else {
      response.writeHead(200, { "Content-Type": "audio/flac" });
      response.end(validFlac);
    }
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

test("ComfyUI Breeze TTS 预设与旧供应商迁移：三种模式安装迁移、旧音频画布直接生成与参考音频克隆", async ({ page, request }) => {
  const admin = await loginOrBootstrapAdmin(page);
  expect(admin.role).toBe("admin");
  const adminCookies = await page.context().cookies();
  const adminSessionCookie = adminCookies.find((c) => c.name === "takeOneSession");
  expect(adminSessionCookie?.value).toBeTruthy();

  const creatorUsername = `breeze_e2e_${Date.now().toString(36)}`;
  const creatorPassword = "BreezeE2E-Pass-98765!";
  await expect(await page.request.post("/api/auth/register", {
    data: { username: creatorUsername, password: creatorPassword },
  })).toBeOK();
  await expect(await page.request.post("/api/auth/login", {
    data: { username: creatorUsername, password: creatorPassword },
  })).toBeOK();

  // 1. 植入旧版 breezeTtsLocal 并将其个人配置设为尚未授权的本机 mock 地址
  const addLegacyBreeze = await page.request.post("/api/providers/media/add", {
    data: {
      source: JSON.stringify({
        id: "breezeTtsLocal",
        label: "本地 Breeze TTS 2 · RTX3060",
        protocol: "comfyui",
        baseUrl: "https://example.com",
        models: [
          { id: "breezeTtsDesign", label: "Breeze 声音设计", type: "audio" },
          { id: "breezeTtsClone", label: "Breeze 音色克隆", type: "audio" },
          { id: "breezeTtsDirection", label: "Breeze 声音导演", type: "audio" },
        ],
        comfyui: {
          workflows: {
            breezeTtsDesign: { graph: { "9": { class_type: "SaveAudioAdvanced", inputs: {} } }, outputNode: "9" },
          },
        },
      }),
    },
  });
  await expect(addLegacyBreeze).toBeOK();

  const settingsGet = await page.request.get("/api/settings/get");
  await expect(settingsGet).toBeOK();
  const currentSettings = ((await settingsGet.json()) as { data: Record<string, unknown> }).data;
  const mediaProviders = (currentSettings.mediaProviders ?? {}) as Record<string, Record<string, unknown>>;
  mediaProviders.breezeTtsLocal = {
    ...(mediaProviders.breezeTtsLocal ?? {}),
    enabled: true,
    config: { baseUrl: comfyUrl },
  };
  await expect(await page.request.put("/api/settings/save", {
    data: {
      settings: {
        ...currentSettings,
        providers: [{
          id: "local",
          label: "测试文本模型",
          protocol: "openai-completions",
          apiUrl: "http://127.0.0.1:1/v1",
          apiKey: "local-only",
          enabled: true,
          models: [{ id: "studio", label: "测试助手" }],
        }],
        mediaProviders,
      },
    },
  })).toBeOK();

  // 2. 打开设置 -> 媒体模型供应商：未授权时 breezeTtsLocal 显示迁移失败；授权后重试成功并保留 3 个旧画布别名
  await page.goto("/#/home");
  await page.reload();
  await page.getByRole("button", { name: "设置", exact: true }).click();
  await page.getByRole("button", { name: "媒体模型供应商", exact: true }).click();

  const breezeMigCard = page.locator(".migrationCard[data-legacy-provider-id='breezeTtsLocal']");
  await expect(breezeMigCard).toBeVisible({ timeout: 15000 });
  await expect(breezeMigCard.getByText("迁移失败")).toBeVisible();

  await expect(await request.post("/api/comfyui/authorized-endpoints", {
    headers: { Cookie: `takeOneSession=${adminSessionCookie!.value}` },
    data: { endpointUrl: comfyUrl, description: "E2E Breeze Mock ComfyUI" },
  })).toBeOK();

  await breezeMigCard.getByRole("button", { name: "重试迁移" }).click();
  await expect(breezeMigCard.getByText("已迁移")).toBeVisible({ timeout: 20000 });
  await expect(breezeMigCard.getByText(/breezeTtsLocal \/ breezeTtsDesign → breezeTtsDesign/)).toBeVisible();
  await expect(breezeMigCard.getByText(/breezeTtsLocal \/ breezeTtsClone → breezeTtsClone/)).toBeVisible();
  await expect(breezeMigCard.getByText(/breezeTtsLocal \/ breezeTtsDirection → breezeTtsDirection/)).toBeVisible();

  // 3. 在实例工作流弹窗与内置预设弹窗中核实 3 个 Breeze TTS 预设
  const migratedCard = page.locator(".instanceCard", { hasText: comfyUrl }).first();
  await expect(migratedCard).toBeVisible();
  await migratedCard.getByRole("button", { name: "管理工作流" }).click();

  const workflowsDialog = page.getByRole("dialog", { name: /ComfyUI 工作流/ });
  await expect(workflowsDialog).toBeVisible();
  await expect(workflowsDialog.locator(".workflowCard", { hasText: "breezeTtsDesign" })).toBeVisible();
  await expect(workflowsDialog.locator(".workflowCard", { hasText: "breezeTtsClone" })).toBeVisible();
  await expect(workflowsDialog.locator(".workflowCard", { hasText: "breezeTtsDirection" })).toBeVisible();

  await workflowsDialog.getByRole("button", { name: "安装内置预设" }).click();
  const presetDialog = page.getByRole("dialog", { name: /安装内置预设/ });
  await expect(presetDialog).toBeVisible();
  await expect(presetDialog.locator(".presetRow[data-preset-id='breezeTtsDesign']")).toBeVisible();
  await expect(presetDialog.locator(".presetRow[data-preset-id='breezeTtsClone']")).toBeVisible();
  await expect(presetDialog.locator(".presetRow[data-preset-id='breezeTtsDirection']")).toBeVisible();
  await presetDialog.getByRole("button", { name: "关闭", exact: true }).click();

  // 4. 创建项目，写入参考音频与包含旧版 ["breezeTtsLocal","breezeTtsDesign"] 和 ["breezeTtsLocal","breezeTtsDirection"] 节点的画布
  const createProjRes = await page.request.post("/api/workspaces/projects", {
    data: { name: "旧版Breeze音频画布验证" },
  });
  await expect(createProjRes).toBeOK();
  const project = ((await createProjRes.json()) as { data: { id: number; directory: string } }).data;

  await expect(await page.request.post("/api/workspaces/files/mkdir", {
    data: { directory: project.directory, path: "assets" },
  })).toBeOK();

  await expect(await page.request.put(
    `/api/workspaces/files/write?${new URLSearchParams({ directory: project.directory, path: "assets/ref-speaker.wav" })}`,
    { headers: { "Content-Type": "application/octet-stream" }, data: validWav },
  )).toBeOK();

  const legacyAudioCanvas = JSON.stringify({
    toonflowCanvas: true,
    nodes: [
      {
        id: "ref-audio-1",
        type: "audioNode",
        position: { x: 80, y: 200 },
        data: {
          label: "参考原声",
          outputs: {
            audio: { dataType: "AUDIO", value: { url: "assets/ref-speaker.wav", mimeType: "audio/wav" } },
          },
        },
      },
      {
        id: "legacy-breeze-design",
        type: "audioGenerationNode",
        position: { x: 520, y: 120 },
        data: {
          label: "旧版 Breeze 声音设计",
          model: JSON.stringify(["breezeTtsLocal", "breezeTtsDesign"]),
          voice: "一位沉稳的中年男性，中低音，语速平缓，语气可信。",
          language: "zh-CN",
          sampleRate: 24000,
          format: "wav",
          prompt: "欢迎收听 TakeOne 声音设计测试。",
          promptModel: [[{ type: "Write", text: "欢迎收听 TakeOne 声音设计测试。" }]],
          outputs: {},
        },
      },
      {
        id: "legacy-breeze-direction",
        type: "audioGenerationNode",
        position: { x: 520, y: 460 },
        data: {
          label: "旧版 Breeze 声音导演",
          model: JSON.stringify(["breezeTtsLocal", "breezeTtsDirection"]),
          voice: "用气声耳语的方式说话，音量很低，像在耳边轻声讲。",
          language: "zh-CN",
          sampleRate: 24000,
          format: "mp3",
          referenceAudioTranscript: "参考原声台词文本",
          prompt: "嘘，别说话，安静听。",
          promptModel: [[{ type: "Write", text: "嘘，别说话，安静听。" }]],
          outputs: {},
        },
      },
    ],
    edges: [
      {
        id: "e-ref-to-dir",
        source: "ref-audio-1",
        sourceHandle: "audio",
        target: "legacy-breeze-direction",
        targetHandle: "in",
      },
    ],
    viewport: { x: 0, y: 0, zoom: 0.9 },
  }, null, 2);

  await expect(await page.request.put(
    `/api/workspaces/files/write?${new URLSearchParams({ directory: project.directory, path: "画布1.json" })}`,
    { headers: { "Content-Type": "application/octet-stream" }, data: Buffer.from(legacyAudioCanvas, "utf8") },
  )).toBeOK();

  // 5. 打开旧画布 -> 选中声音设计节点 -> 无需重选模型直接生成，验证 BreezeTTS2VoiceDesign 图与音频产物渲染
  await page.goto("/#/home");
  await page.reload();
  await page.getByText("旧版Breeze音频画布验证").first().click();
  await expect(page.locator(".vue-flow__pane")).toBeVisible({ timeout: 15000 });

  const designNode = page.locator(".vue-flow__node-audioGenerationNode").first();
  await expect(designNode).toBeVisible({ timeout: 15000 });
  await designNode.click();

  await expect(page.getByText(/暂不可用/)).toHaveCount(0);
  await expect(page.locator(".promptCard .el-select.modelSelect")).toContainText("Breeze 声音设计");

  const promptsBeforeDesign = submittedPrompts.length;
  await page.getByRole("button", { name: "生成音频", exact: true }).click();
  await expect.poll(() => submittedPrompts.length, { timeout: 20000 }).toBeGreaterThan(promptsBeforeDesign);

  const designPrompt = submittedPrompts[submittedPrompts.length - 1]?.prompt;
  expect(designPrompt?.["1"]?.class_type).toBe("BreezeTTS2LoadModel");
  expect(designPrompt?.["1"]?.inputs?.model).toBe("int8 hybrid (recommended)");
  expect(designPrompt?.["2"]?.class_type).toBe("BreezeTTS2VoiceDesign");
  expect(designPrompt?.["2"]?.inputs?.instruction).toBe("一位沉稳的中年男性，中低音，语速平缓，语气可信。");
  expect(designPrompt?.["2"]?.inputs?.cfg_scale).toBe(4);
  expect(designPrompt?.["9"]?.class_type).toBe("SaveAudioAdvanced");
  expect(designPrompt?.["9"]?.inputs?.format).toBe("flac");

  await expect(designNode.locator(".audioPreview")).toBeVisible({ timeout: 20000 });

  // 6. 选中声音导演节点（连线了参考音频并带参考逐字稿）-> 生成，验证上传参考音频、跳过 Whisper 并提交 BreezeTTS2VoiceDirection
  const directionNode = page.locator(".vue-flow__node-audioGenerationNode").nth(1);
  await directionNode.click();
  await expect(page.locator(".promptCard .el-select.modelSelect")).toContainText("Breeze 声音导演");

  const uploadsBeforeDir = uploadCount;
  const promptsBeforeDir = submittedPrompts.length;
  await page.getByRole("button", { name: "生成音频", exact: true }).click();
  await expect.poll(() => submittedPrompts.length, { timeout: 20000 }).toBeGreaterThan(promptsBeforeDir);
  expect(uploadCount).toBeGreaterThan(uploadsBeforeDir);

  const dirPrompt = submittedPrompts[submittedPrompts.length - 1]?.prompt;
  expect(dirPrompt?.["2"]?.class_type).toBe("LoadAudio");
  expect(String(dirPrompt?.["2"]?.inputs?.audio ?? "")).toContain("e2e_breeze_ref_");
  expect(dirPrompt?.["3"]).toBeUndefined();
  expect(dirPrompt?.["4"]?.class_type).toBe("BreezeTTS2VoiceDirection");
  expect(dirPrompt?.["4"]?.inputs?.reference_text).toBe("参考原声台词文本");
  expect(dirPrompt?.["4"]?.inputs?.instruction).toBe("用气声耳语的方式说话，音量很低，像在耳边轻声讲。");
  expect(dirPrompt?.["4"]?.inputs?.stitch_reference).toBe("none");
  expect(dirPrompt?.["9"]?.inputs?.format).toBe("mp3");
  expect(dirPrompt?.["9"]?.inputs?.["format.quality"]).toBe("V0");

  await expect(directionNode.locator(".audioPreview")).toBeVisible({ timeout: 20000 });
});
