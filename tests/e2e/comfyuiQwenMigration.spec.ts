import { createServer } from "node:http";
import { expect, test } from "@playwright/test";
import { loginOrBootstrapAdmin } from "./e2eAdmin";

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

test("ComfyUI Qwen 预设与旧供应商迁移：失败重试、再次迁移幂等、内置预设安装与打开旧画布直接生成", async ({ page, request }) => {
  // 先确保管理员已就绪（用独立页面登录一次以触发首次 bootstrap，再切回独立创作者账号，避免污染共享 admin 的画布模型目录）
  const admin = await loginOrBootstrapAdmin(page);
  expect(admin.role).toBe("admin");
  const adminCookies = await page.context().cookies();
  const adminSessionCookie = adminCookies.find((c) => c.name === "takeOneSession");
  expect(adminSessionCookie?.value).toBeTruthy();

  // 注册独立的创作者账号并在浏览器中登录，验证普通创作者完整的迁移、预设安装与旧画布生成流程
  const creatorUsername = `qwen_e2e_${Date.now().toString(36)}`;
  const creatorPassword = "QwenE2E-Pass-98765!";
  const regRes = await page.request.post("/api/auth/register", {
    data: { username: creatorUsername, password: creatorPassword },
  });
  await expect(regRes).toBeOK();

  const loginRes = await page.request.post("/api/auth/login", {
    data: { username: creatorUsername, password: creatorPassword },
  });
  await expect(loginRes).toBeOK();

  // 1. 植入旧版 qwenImage21Local（指向尚未授权的本机地址以覆盖错误配置与重试）、未适配 h3Local3060 与云供应商 apiMart
  const addLegacyQwen = await page.request.post("/api/providers/media/add", {
    data: {
      source: JSON.stringify({
        id: "qwenImage21Local",
        label: "本地 Qwen-Image-2.1 · RTX3060",
        protocol: "comfyui",
        baseUrl: "https://example.com",
        models: [
          { id: "qwenImage21Text", label: "Qwen 2.1 文生图", type: "image" },
          { id: "qwenImage21Edit", label: "Qwen 2.1 图生图", type: "image" },
        ],
        comfyui: {
          workflows: {
            qwenImage21Text: {
              graph: { "9": { class_type: "SaveImage", inputs: {} } },
              outputNode: "9",
            },
          },
        },
      }),
    },
  });
  await expect(addLegacyQwen).toBeOK();

  const addLegacyH3 = await page.request.post("/api/providers/media/add", {
    data: {
      source: JSON.stringify({
        id: "h3Local3060",
        label: "本地 MiniMax H3",
        protocol: "comfyui",
        baseUrl: "https://example.com",
        models: [{ id: "h3T2v", label: "H3 文生视频", type: "video" }],
        comfyui: {
          workflows: {
            h3T2v: {
              graph: { "14": { class_type: "SaveVideo", inputs: {} } },
              outputNode: "14",
            },
          },
        },
      }),
    },
  });
  await expect(addLegacyH3).toBeOK();

  const addCloudApiMart = await page.request.post("/api/providers/media/add", {
    data: {
      source: JSON.stringify({
        id: "apiMart",
        label: "APIMart 云端",
        baseUrl: "https://api.apimart.ai/v1",
        auth: { type: "bearer", apiKeyField: "apiKey" },
        endpoints: {
          image: { method: "POST", path: "/images/generations", body: { prompt: "{{prompt}}" }, resultUrlPath: "data.0.url" },
        },
        models: [{ id: "apimart-img", label: "APIMart Image", type: "image" }],
      }),
    },
  });
  await expect(addCloudApiMart).toBeOK();

  // 将旧 qwenImage21Local 的个人连接配置设为尚未授权的本机 mock ComfyUI 地址
  const settingsGet = await page.request.get("/api/settings/get");
  await expect(settingsGet).toBeOK();
  const currentSettings = ((await settingsGet.json()) as { data: Record<string, unknown> }).data;
  const mediaProviders = (currentSettings.mediaProviders ?? {}) as Record<string, Record<string, unknown>>;
  mediaProviders.qwenImage21Local = {
    ...(mediaProviders.qwenImage21Local ?? {}),
    enabled: true,
    config: { baseUrl: comfyUrl },
  };
  const saveSettingsRes = await page.request.put("/api/settings/save", {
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
  });
  await expect(saveSettingsRes).toBeOK();

  // 2. 打开设置 -> 媒体模型供应商，自动迁移检测到未授权地址并明确报错（保留原始配置），h3Local3060 标记待后续适配，apiMart 保留
  await page.goto("/#/home");
  await page.reload();
  await page.getByRole("button", { name: "设置", exact: true }).click();
  await page.getByRole("button", { name: "媒体模型供应商", exact: true }).click();

  const qwenMigCard = page.locator(".migrationCard[data-legacy-provider-id='qwenImage21Local']");
  await expect(qwenMigCard).toBeVisible({ timeout: 15000 });
  await expect(qwenMigCard.getByText("迁移失败")).toBeVisible();
  const httpProviders = page.getByRole("region", { name: "HTTP 与声明式媒体供应商" });
  const legacyQwen = httpProviders.getByText("本地 Qwen-Image-2.1 · RTX3060", { exact: true });
  await expect(legacyQwen).toBeVisible();

  const h3MigCard = page.locator(".migrationCard[data-legacy-provider-id='h3Local3060']");
  await expect(h3MigCard).toBeVisible();
  await expect(h3MigCard.getByText("迁移失败")).toBeVisible();

  const apiMartMigCard = page.locator(".migrationCard[data-legacy-provider-id='apiMart']");
  await expect(apiMartMigCard).toBeVisible();
  await expect(apiMartMigCard.getByText("已保留")).toBeVisible();

  // 3. Qwen 重试成功后移除旧卡片，其他失败项及云供应商不受影响。
  const authEndpointRes = await request.post("/api/comfyui/authorized-endpoints", {
    headers: { Cookie: `takeOneSession=${adminSessionCookie!.value}` },
    data: { endpointUrl: comfyUrl, description: "E2E Qwen Mock ComfyUI" },
  });
  await expect(authEndpointRes).toBeOK();

  await qwenMigCard.getByRole("button", { name: "重试迁移" }).click();
  await expect(qwenMigCard).toHaveCount(0, { timeout: 20000 });
  await expect(legacyQwen).toHaveCount(0);
  await expect(h3MigCard.getByRole("button", { name: "重试迁移" })).toBeVisible();
  await expect(httpProviders.getByText("APIMart 云端", { exact: true })).toBeVisible();

  // 4. 重新检查只处理仍显示的供应商，不再触发 Qwen 迁移。
  const migratedCard = page.locator(".instanceCard", { hasText: comfyUrl }).first();
  await expect(migratedCard).toBeVisible();
  const instanceCards = page.locator(".instanceCard");
  const instanceCountBefore = await instanceCards.count();
  const recheck = page.waitForResponse("**/api/comfyui/migrations/auto");
  await page.getByRole("button", { name: "重新检查迁移" }).click();
  const recheckResponse = await recheck;
  expect(recheckResponse.ok()).toBe(true);
  const { legacyProviderIds } = recheckResponse.request().postDataJSON();
  expect(legacyProviderIds).toContain("h3Local3060");
  expect(legacyProviderIds).not.toContain("qwenImage21Local");
  await expect(page.getByText("已完成旧供应商迁移检查")).toBeVisible();
  await expect(qwenMigCard).toHaveCount(0);
  await expect(instanceCards).toHaveCount(instanceCountBefore);

  // 5. 打开迁移后的 ComfyUI 实例详情 -> 打开「安装内置预设」核实 Qwen 预设入口
  await expect(migratedCard).toBeVisible();
  await migratedCard.getByRole("button", { name: "管理工作流" }).click();

  const workflowsDialog = page.getByRole("dialog", { name: /ComfyUI 工作流/ });
  await expect(workflowsDialog).toBeVisible();
  await expect(workflowsDialog.locator(".workflowCard", { hasText: "qwenImage21Text" })).toBeVisible();
  await expect(workflowsDialog.locator(".workflowCard", { hasText: "qwenImage21Edit" })).toBeVisible();

  await workflowsDialog.getByRole("button", { name: "安装内置预设" }).click();
  const presetDialog = page.getByRole("dialog", { name: /安装内置预设/ });
  await expect(presetDialog).toBeVisible();
  await expect(presetDialog.locator(".presetRow[data-preset-id='qwenImage21Text']")).toBeVisible();
  await expect(presetDialog.locator(".presetRow[data-preset-id='qwenImage21Edit']")).toBeVisible();
  await presetDialog.getByRole("button", { name: "关闭", exact: true }).click();

  // 6. 新建项目并写入包含旧版 ["qwenImage21Local","qwenImage21Text"] 引用的既有画布文件
  const createProjRes = await page.request.post("/api/workspaces/projects", {
    data: { name: "旧版Qwen画布兼容验证" },
  });
  await expect(createProjRes).toBeOK();
  const project = ((await createProjRes.json()) as { data: { id: number; directory: string } }).data;

  const legacyCanvasJson = JSON.stringify({
    toonflowCanvas: true,
    nodes: [
      {
        id: "legacy-qwen-node-1",
        type: "imageGenerationNode",
        position: { x: 240, y: 180 },
        data: {
          label: "旧版 Qwen 生图节点",
          model: JSON.stringify(["qwenImage21Local", "qwenImage21Text"]),
          size: "1K",
          ratio: "21:9",
          prompt: "一辆红色复古玩具汽车停在浅色木桌上",
          promptModel: [[{ type: "Write", text: "一辆红色复古玩具汽车停在浅色木桌上" }]],
          outputs: {},
        },
      },
    ],
    edges: [],
    viewport: { x: 0, y: 0, zoom: 1 },
  }, null, 2);

  const writeCanvasRes = await page.request.put(
    `/api/workspaces/files/write?${new URLSearchParams({ directory: project.directory, path: "画布1.json" })}`,
    {
      headers: { "Content-Type": "application/octet-stream" },
      data: Buffer.from(legacyCanvasJson, "utf8"),
    },
  );
  await expect(writeCanvasRes).toBeOK();

  // 7. 在浏览器中打开该既有旧画布 -> 选中节点 -> 无需重新选择模型即可识别并直接点击「生成图片」
  await page.goto("/#/home");
  await page.reload();
  await page.getByText("旧版Qwen画布兼容验证").first().click();
  await expect(page.locator(".vue-flow__pane")).toBeVisible({ timeout: 15000 });

  const legacyNode = page.locator(".vue-flow__node-imageGenerationNode").first();
  await expect(legacyNode).toBeVisible({ timeout: 15000 });
  await legacyNode.click();

  // 下拉框已自动解析并显示迁移后的 Qwen 2.1 文生图，而非「暂不可用」
  await expect(page.getByText(/暂不可用/)).toHaveCount(0);
  await expect(legacyNode.locator(".promptCard .el-select.modelSelect")).toContainText("Qwen 2.1 文生图");

  const promptsBefore = submittedPrompts.length;
  await legacyNode.getByRole("button", { name: "生成图片", exact: true }).click();

  // 8. 验证模拟 ComfyUI 收到精确的 Qwen 节点图（1K + 21:9 => 1568x672）并且节点渲染生成的 PNG 图片
  await expect.poll(() => submittedPrompts.length, { timeout: 20000 }).toBeGreaterThan(promptsBefore);
  const submitted = submittedPrompts[submittedPrompts.length - 1];
  expect(submitted?.prompt?.["1"]?.inputs?.unet_name).toBe("qwen_image_2.1_int8_convrot.safetensors");
  expect(submitted?.prompt?.["2"]?.inputs?.clip_name).toBe("qwen3vl_8b_w4a8.safetensors");
  expect(submitted?.prompt?.["3"]?.inputs?.vae_name).toBe("qwen_image_2.1_vae_bf16.safetensors");
  expect(submitted?.prompt?.["4"]?.inputs?.resolution).toBe(1024);
  expect(submitted?.prompt?.["5"]?.inputs?.width).toBe(1568);
  expect(submitted?.prompt?.["5"]?.inputs?.height).toBe(672);
  expect(submitted?.prompt?.["9"]?.class_type).toBe("SaveImage");

  await expect(legacyNode.locator(".imageContent img")).toBeVisible({ timeout: 20000 });
});
