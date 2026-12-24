import { createServer } from "node:http";
import { expect, test } from "@playwright/test";
import { installCreatorPresets } from "./comfyuiPresetFixture";

const validPng = Buffer.from([
  0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a,
  0x00, 0x00, 0x00, 0x0d, 0x49, 0x48, 0x44, 0x52,
  0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x01,
  0x08, 0x06, 0x00, 0x00, 0x00, 0x1f, 0x15, 0xc4, 0x89,
  0x00, 0x00, 0x00, 0x0a, 0x49, 0x44, 0x41, 0x54,
  0x78, 0x9c, 0x63, 0x00, 0x01, 0x00, 0x00, 0x05, 0x00, 0x01,
  0x0d, 0x0a, 0x2d, 0xb4, 0x00, 0x00, 0x00, 0x00,
  0x49, 0x45, 0x4e, 0x44, 0xae, 0x42, 0x60, 0x82,
]);

function buildValidMp4(timescale = 1000, durationTicks = 5170): Buffer {
  const ftyp = Buffer.from([
    0x00, 0x00, 0x00, 0x14, 0x66, 0x74, 0x79, 0x70, 0x69, 0x73, 0x6f, 0x6d,
    0x00, 0x00, 0x02, 0x00, 0x69, 0x73, 0x6f, 0x6d,
  ]);
  const mvhd = Buffer.alloc(108);
  mvhd.writeUInt32BE(108, 0);
  mvhd.write("mvhd", 4, "ascii");
  mvhd.writeUInt32BE(timescale, 20);
  mvhd.writeUInt32BE(durationTicks, 24);
  const moovHeader = Buffer.alloc(8);
  moovHeader.writeUInt32BE(8 + 108, 0);
  moovHeader.write("moov", 4, "ascii");
  return Buffer.concat([ftyp, moovHeader, mvhd]);
}

const validMp4 = buildValidMp4();

const h3ObjectInfoJson = JSON.stringify({
  UNETLoader: {
    input: {
      required: {
        unet_name: [[
          "minimax_h3_fl2va_pruned_int8_convrot.safetensors",
          "minimax_h3_ref2va_pruned_int8_convrot.safetensors",
        ]],
      },
    },
    output_node: false,
  },
  CLIPLoader: {
    input: {
      required: {
        clip_name: [[
          "qwen3vl_32b_minimax_h3_int8_convrot.safetensors",
          "qwen3vl_32b_minimax_h3_nvfp4_awq.safetensors",
        ]],
      },
    },
    output_node: false,
  },
  VAELoader: {
    input: {
      required: {
        vae_name: [[
          "minimax_h3_video_vae_fp16.safetensors",
          "minimax_h3_audio_vae_fp32.safetensors",
        ]],
      },
    },
    output_node: false,
  },
  LoraLoaderModelOnly: {
    input: {
      required: {
        lora_name: [[
          "minimax_h3_fl2v_turbo_8step_v1.0_comfyui_bf16.safetensors",
          "minimax_h3_fl2v_turbo_4step_v1.0_768p_comfyui_bf16.safetensors",
          "minimax_h3_ref2v_turbo_4step_v0.1_comfyui_bf16.safetensors",
        ]],
      },
    },
    output_node: false,
  },
  MiniMaxH3ImageToVideo: { input: { required: { clip: ["CLIP"], vae: ["VAE"], prompt: ["STRING", {}], width: ["INT", {}], height: ["INT", {}], length: ["INT", {}] } }, output_node: false },
  MiniMaxH3ReferenceToVideo: { input: { required: { clip: ["CLIP"], vae: ["VAE"], audio_vae: ["VAE"], prompt: ["STRING", {}], width: ["INT", {}], height: ["INT", {}], length: ["INT", {}] } }, output_node: false },
  MiniMaxH3SigmaShift: { input: { required: { model: ["MODEL"] } }, output_node: false },
  PathchSageAttentionKJ: { input: { required: { model: ["MODEL"] } }, output_node: false },
  MiniMaxChunkFeedForward: { input: { required: { model: ["MODEL"] } }, output_node: false },
  MiniMaxH3BlockCacheT8: { input: { required: { model: ["MODEL"] } }, output_node: false },
  BlockSparseAttention: { input: { required: { model: ["MODEL"] } }, output_node: false },
  BasicGuider: { input: { required: { model: ["MODEL"], conditioning: ["CONDITIONING"] } }, output_node: false },
  BasicScheduler: { input: { required: { model: ["MODEL"], steps: ["INT", {}] } }, output_node: false },
  RandomNoise: { input: { required: { noise_seed: ["INT", {}] } }, output_node: false },
  KSamplerSelect: { input: { required: { sampler_name: [["euler", "res_multistep"]] } }, output_node: false },
  SamplerCustomAdvanced: { input: { required: {} }, output_node: false },
  VAEDecode: { input: { required: {} }, output_node: false },
  VAEDecodeAudio: { input: { required: {} }, output_node: false },
  CreateVideo: { input: { required: { fps: ["INT", {}] } }, output_node: false },
  SaveVideo: { input: { required: { video: ["VIDEO"], filename_prefix: ["STRING", {}] } }, output_node: true },
  LoadImage: { input: { required: { image: ["STRING", {}] } }, output_node: false },
  VHS_LoadVideo: { input: { required: { video: ["STRING", {}] } }, output_node: false },
  LoadAudio: { input: { required: { audio: ["STRING", {}] } }, output_node: false },
});

let comfyUrl = "";
let promptSeq = 0;
let uploadSeq = 0;
const submittedPrompts: Array<{ prompt?: Record<string, { class_type?: string; inputs?: Record<string, unknown> }> }> = [];

const mockComfy = createServer((request, response) => {
  const url = request.url || "";
  if (url === "/system_stats") {
    response.writeHead(200, { "Content-Type": "application/json" });
    response.end(JSON.stringify({ system: { comfyui_version: "0.3.32" }, devices: [{ name: "RTX 3060" }] }));
    return;
  }
  if (url === "/object_info") {
    response.writeHead(200, { "Content-Type": "application/json" });
    response.end(h3ObjectInfoJson);
    return;
  }
  if (url === "/upload/image" && request.method === "POST") {
    const chunks: Buffer[] = [];
    request.on("data", (chunk) => chunks.push(Buffer.from(chunk)));
    request.on("end", () => {
      response.writeHead(200, { "Content-Type": "application/json" });
      response.end(JSON.stringify({ name: `e2e_h3_upload_${++uploadSeq}.png`, subfolder: "", type: "input" }));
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
      const promptId = `e2e-h3-${++promptSeq}`;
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
          "14": { images: [{ filename: `${promptId}.mp4`, subfolder: "", type: "output" }] },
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
    response.writeHead(200, { "Content-Type": "video/mp4" });
    response.end(validMp4);
    return;
  }
  response.writeHead(404).end();
});

test.beforeAll(async () => {
  await new Promise<void>((resolve) => mockComfy.listen(0, "127.0.0.1", resolve));
  const address = mockComfy.address();
  if (!address || typeof address === "string") throw new Error("模拟 H3 ComfyUI 启动失败");
  comfyUrl = `http://127.0.0.1:${address.port}`;
});

test.afterAll(() => {
  mockComfy.close();
});

test("ComfyUI MiniMax H3 五模式预设安装与视频画布生成", async ({ page }) => {
  const instanceId = await installCreatorPresets(page, comfyUrl, "minimaxH3", 5);
  const workflowsDialog = page.getByRole("dialog", { name: /ComfyUI 工作流/ });
  await expect(workflowsDialog).toBeVisible();
  for (const modelId of ["h3T2v", "h3I2v", "h3Fl2v", "h3L2v", "h3R2v"]) {
    await expect(workflowsDialog.locator(".workflowCard", { hasText: modelId })).toBeVisible();
  }

  await workflowsDialog.getByRole("button", { name: "安装内置预设" }).click();
  const presetDialog = page.getByRole("dialog", { name: /安装内置预设/ });
  await expect(presetDialog).toBeVisible();
  await expect(presetDialog.locator(".familyCard[data-preset-family='minimaxH3']")).toBeVisible();
  for (const presetId of ["h3T2v", "h3I2v", "h3Fl2v", "h3L2v", "h3R2v"]) {
    await expect(presetDialog.locator(`.presetRow[data-preset-id='${presetId}']`)).toBeVisible();
  }
  await presetDialog.getByRole("button", { name: "关闭", exact: true }).click();

  // 新建项目并写入包含[instanceId,"h3T2v"] 与 [instanceId,"h3L2v"] 的既有视频画布
  const createProjRes = await page.request.post("/api/workspaces/projects", {
    data: { name: "H3视频画布验证" },
  });
  await expect(createProjRes).toBeOK();
  const project = ((await createProjRes.json()) as { data: { id: number } }).data;

  await expect(await page.request.put(
    `/api/workspaces/files/write?${new URLSearchParams({ projectId: String(project.id), path: "tail-frame.png" })}`,
    {
      headers: { "Content-Type": "application/octet-stream" },
      data: validPng,
    },
  )).toBeOK();

  const canvasJson = JSON.stringify({
    toonflowCanvas: true,
    nodes: [
      {
        id: "h3-t2v-1",
        type: "videoGenerationNode",
        position: { x: 140, y: 80 },
        data: {
          label: "H3 文生视频节点",
          model: JSON.stringify([instanceId, "h3T2v"]),
          resolution: "480p",
          duration: 8,
          ratio: "16:9",
          mode: JSON.stringify("text"),
          generateAudio: true,
          prompt: "红色复古玩具车在木桌上缓缓前行",
          promptModel: [[{ type: "Write", text: "红色复古玩具车在木桌上缓缓前行" }]],
          outputs: {},
        },
      },
      {
        id: "ref-tail-img",
        type: "imageNode",
        position: { x: 460, y: 80 },
        data: {
          label: "尾帧素材",
          outputs: {
            image: { dataType: "IMAGE", value: { url: "tail-frame.png", mimeType: "image/png" } },
          },
        },
      },
      {
        id: "h3-l2v-1",
        type: "videoGenerationNode",
        position: { x: 780, y: 80 },
        data: {
          label: "H3 尾帧视频节点",
          model: JSON.stringify([instanceId, "h3L2v"]),
          resolution: "352p",
          duration: 5,
          ratio: "16:9",
          mode: JSON.stringify("startFrameOptional"),
          generateAudio: true,
          prompt: "镜头平稳推进并停在尾帧定格",
          promptModel: [[{ type: "Write", text: "镜头平稳推进并停在尾帧定格" }]],
          outputs: {},
        },
      },
    ],
    edges: [
      {
        id: "e-tail-to-l2v",
        source: "ref-tail-img",
        sourceHandle: "image",
        target: "h3-l2v-1",
        targetHandle: "in",
      },
    ],
    viewport: { x: 0, y: 0, zoom: 0.78 },
  }, null, 2);

  await expect(await page.request.put(
    `/api/workspaces/files/write?${new URLSearchParams({ projectId: String(project.id), path: "画布1.json" })}`,
    {
      headers: { "Content-Type": "application/octet-stream" },
      data: Buffer.from(canvasJson, "utf8"),
    },
  )).toBeOK();

  // 在浏览器打开画布 -> 选中H3 T2V 节点 -> 直接生成并核实精确工作流图
  await page.goto("/#/home");
  await page.reload();
  await page.getByText("H3视频画布验证").first().click();
  await expect(page.locator(".vue-flow__pane")).toBeVisible({ timeout: 15000 });

  const t2vNode = page.locator(".vue-flow__node-videoGenerationNode", { hasText: "H3 文生视频节点" }).first();
  await expect(t2vNode).toBeVisible({ timeout: 15000 });
  await t2vNode.click();

  await expect(page.getByText(/暂不可用/)).toHaveCount(0);
  await expect(t2vNode.locator(".promptCard .el-select.modelSelect")).toContainText("H3 文生视频");

  const promptsBeforeT2v = submittedPrompts.length;
  await t2vNode.getByRole("button", { name: "生成视频", exact: true }).click();
  await expect.poll(() => submittedPrompts.length, { timeout: 20000 }).toBeGreaterThan(promptsBeforeT2v);

  const submittedT2v = submittedPrompts[submittedPrompts.length - 1];
  expect(submittedT2v?.prompt?.["1"]?.inputs?.unet_name).toBe("minimax_h3_fl2va_pruned_int8_convrot.safetensors");
  expect(submittedT2v?.prompt?.["2"]?.inputs?.clip_name).toBe("qwen3vl_32b_minimax_h3_nvfp4_awq.safetensors");
  expect(submittedT2v?.prompt?.["5"]?.class_type).toBe("MiniMaxH3ImageToVideo");
  expect(submittedT2v?.prompt?.["5"]?.inputs?.width).toBe(864);
  expect(submittedT2v?.prompt?.["5"]?.inputs?.height).toBe(480);
  expect(submittedT2v?.prompt?.["5"]?.inputs?.length).toBe(192);
  expect(submittedT2v?.prompt?.["7"]?.inputs?.steps).toBe(8);
  expect(submittedT2v?.prompt?.["14"]?.class_type).toBe("SaveVideo");
  await expect(t2vNode.locator(".videoContent video")).toBeVisible({ timeout: 20000 });

  // 选中H3 L2V 节点（连着 1 张尾帧图片）-> 直接生成并验证尾帧精确放在节点 16 / last_frame
  await page.locator(".vue-flow__pane").click({ position: { x: 30, y: 120 } });
  const l2vNode = page.locator(".vue-flow__node-videoGenerationNode", { hasText: "H3 尾帧视频节点" }).first();
  await l2vNode.click();
  await expect(l2vNode.locator(".promptCard .el-select.modelSelect")).toContainText("H3 尾帧生视频");

  const promptsBeforeL2v = submittedPrompts.length;
  await l2vNode.getByRole("button", { name: "生成视频", exact: true }).click();
  await expect.poll(() => submittedPrompts.length, { timeout: 20000 }).toBeGreaterThan(promptsBeforeL2v);

  const submittedL2v = submittedPrompts[submittedPrompts.length - 1];
  expect(submittedL2v?.prompt?.["15"]).toBeUndefined();
  expect(submittedL2v?.prompt?.["5"]?.inputs?.first_frame).toBeUndefined();
  expect(submittedL2v?.prompt?.["16"]?.class_type).toBe("LoadImage");
  expect(submittedL2v?.prompt?.["5"]?.inputs?.last_frame).toEqual(["16", 0]);
  expect(submittedL2v?.prompt?.["5"]?.inputs?.length).toBe(124);
  await expect(l2vNode.locator(".videoContent video")).toBeVisible({ timeout: 20000 });
});
