import { createServer } from "node:http";
import { expect, test } from "./browserTest";
import { installCreatorPresets, openGenerator } from "./comfyuiPresetFixture";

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

const qwenObjectInfoJson = JSON.stringify({
  UNETLoader: {
    input: { required: { unet_name: [["qwen_image_2.1_int8_convrot.safetensors"]] } },
    output_node: false,
  },
  CLIPLoader: {
    input: { required: { clip_name: [["qwen3vl_8b_w4a8.safetensors"]] } },
    output_node: false,
  },
  VAELoader: {
    input: { required: { vae_name: [["qwen_image_2.1_vae_bf16.safetensors"]] } },
    output_node: false,
  },
  TextEncodeQwenImage21: {
    input: { required: { clip: ["CLIP"], prompt: ["STRING", {}], negative_prompt: ["STRING", {}], resolution: ["INT", {}] } },
    output_node: false,
  },
  EmptyLatentImage: {
    input: { required: { width: ["INT", {}], height: ["INT", {}], batch_size: ["INT", {}] } },
    output_node: false,
  },
  QwenImage21Cache: {
    input: { required: { model: ["MODEL"], device: [["auto", "cpu", "off"]], dtype: [["default"]] } },
    output_node: false,
  },
  KSampler: {
    input: { required: { model: ["MODEL"], positive: ["CONDITIONING"], negative: ["CONDITIONING"], latent_image: ["LATENT"], seed: ["INT", {}], steps: ["INT", {}] } },
    output_node: false,
  },
  VAEDecode: {
    input: { required: { samples: ["LATENT"], vae: ["VAE"] } },
    output_node: false,
  },
  SaveImage: {
    input: { required: { images: ["IMAGE"], filename_prefix: ["STRING", {}] } },
    output_node: true,
  },
  LoadImage: {
    input: { required: { image: ["STRING", {}] } },
    output_node: false,
  },
});

let comfyUrl = "";
let promptSeq = 0;
const submittedPrompts: Array<{ prompt?: Record<string, { class_type?: string; inputs?: Record<string, unknown> }> }> = [];

const mockComfy = createServer((request, response) => {
  const url = request.url || "";
  if (url === "/system_stats") {
    response.writeHead(200, { "Content-Type": "application/json" });
    response.end(JSON.stringify({ system: { comfyui_version: "0.3.32" }, devices: [{ name: "cuda:0" }] }));
    return;
  }
  if (url === "/object_info") {
    response.writeHead(200, { "Content-Type": "application/json" });
    response.end(qwenObjectInfoJson);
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
      const promptId = `e2e-qwen-${++promptSeq}`;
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
          "9": { images: [{ filename: `${promptId}.png`, subfolder: "", type: "output" }] },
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
    response.writeHead(200, { "Content-Type": "image/png" });
    response.end(validPng);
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

test("ComfyUI Qwen 两种工作流预设安装与画布生成", async ({ page }) => {
  const instanceId = await installCreatorPresets(page, comfyUrl, "qwenImage21", 2);
  const createProjRes = await page.request.post("/api/workspaces/projects", {
    data: { name: "Qwen画布验证" },
  });
  await expect(createProjRes).toBeOK();
  const project = ((await createProjRes.json()) as { data: { id: number } }).data;

  const canvasJson = JSON.stringify({
    toonflowCanvas: true,
    nodes: [
      {
        id: "qwen-node-1",
        type: "imageNode", width:304, height:178,
        position: { x: 240, y: 180 },
        data: {
          label: "Qwen 生图节点",
          providerId:instanceId, modelId:"qwenImage21Text", mentions:[],
          parameters:{
          size: "1K",
          ratio: "21:9",
          negativePrompt: "  模糊、重复  ",
          },
          prompt: "一辆红色复古玩具汽车停在浅色木桌上",
        },
      },
    ],
    edges: [],
    viewport: { x: 0, y: 0, zoom: 1 },
  }, null, 2);

  const writeCanvasRes = await page.request.put(
    `/api/workspaces/files/write?${new URLSearchParams({ projectId: String(project.id), path: "画布1.json", exclusive:"true" })}`,
    {
      headers: { "Content-Type": "application/octet-stream" },
      data: Buffer.from(canvasJson, "utf8"),
    },
  );
  await expect(writeCanvasRes).toBeOK();

  // 在浏览器中打开该既有画布 -> 选中节点 -> 无需重新选择模型即可识别并直接点击「生成图片」
  await page.goto("/#/workspace?projectId=" + project.id);
  const first = await openGenerator(page, "Qwen 生图节点", "Qwen 2.1 文生图");

  await first.getByRole("button",{name:"更多设置"}).click();
  await expect(first.getByLabel("反向提示词")).toHaveValue("  模糊、重复  ");
  const promptsBefore = submittedPrompts.length;
  await first.getByRole("button", { name: "生成", exact: true }).click();

  // 验证模拟 ComfyUI 收到精确的 Qwen 节点图（1K + 21:9 => 1568x672）并且节点渲染生成的 PNG 图片
  await expect.poll(() => submittedPrompts.length, { timeout: 20000 }).toBeGreaterThan(promptsBefore);
  const submitted = submittedPrompts[submittedPrompts.length - 1];
  expect(submitted?.prompt?.["1"]?.inputs?.unet_name).toBe("qwen_image_2.1_int8_convrot.safetensors");
  expect(submitted?.prompt?.["2"]?.inputs?.clip_name).toBe("qwen3vl_8b_w4a8.safetensors");
  expect(submitted?.prompt?.["3"]?.inputs?.vae_name).toBe("qwen_image_2.1_vae_bf16.safetensors");
  expect(submitted?.prompt?.["4"]?.inputs?.negative_prompt).toBe("  模糊、重复  ");
  expect(submitted?.prompt?.["4"]?.inputs?.resolution).toBe(1024);
  expect(submitted?.prompt?.["5"]?.inputs?.width).toBe(1568);
  expect(submitted?.prompt?.["5"]?.inputs?.height).toBe(672);
  expect(submitted?.prompt?.["9"]?.class_type).toBe("SaveImage");

  await expect(page.getByRole("img", { name: "Qwen 生图节点" })).toBeVisible({ timeout: 20000 });
});
