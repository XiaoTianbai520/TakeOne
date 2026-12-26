import { createServer } from "node:http";
import { expect, test, type Page } from "@playwright/test";
import { loginOrBootstrapAdmin } from "../e2eAdmin";
import { configuredMember } from "./account";

let submissions = 0;
const server = createServer((req, res) => {
  if (req.url === "/prompt") submissions++;
  if (req.url === "/object_info") {
    res.writeHead(200, { "Content-Type": "application/json" });
    res.end(JSON.stringify({
      LoadImage: { input: { required: { image: [["sample.png"]] } } },
      GenerateImage: { input: { required: { image: ["IMAGE"], steps: ["INT"] } } },
      SaveImage: { input: { required: { images: ["IMAGE"] } }, output_node: true },
    }));
    return;
  }
  if (req.url !== "/system_stats") return res.writeHead(404).end();
  res.writeHead(200, { "Content-Type": "application/json" });
  res.end(JSON.stringify({ system: { comfyui_version: "0.3.30" }, devices: [{ name: "Test GPU" }] }));
});
let endpoint: string;
test.beforeAll(async () => {
  await new Promise<void>(resolve => server.listen(0, "127.0.0.1", resolve));
  const address = server.address();
  if (!address || typeof address === "string") throw new Error("模拟实例启动失败");
  endpoint = "http://127.0.0.1:" + address.port;
});
test.afterAll(() => { server.close(); });

const button = (page: Page, name: string) => page.getByRole("button", { name, exact: true });
async function openSettings(page: Page) {
  await page.goto("/#/home");
  await button(page, "设置").click();
  await button(page, "ComfyUI").click({ timeout: 5000 });
}

test("React_Comfy 管理员连接测试实例并在重开后查看状态", async ({ page }) => {
  await loginOrBootstrapAdmin(page);
  await openSettings(page);
  await button(page, "添加实例").click();
  await page.getByRole("button", { name: /实例范围/ }).click();
  await page.getByRole("option", { name: "公共实例" }).click();
  await page.getByRole("button", { name: /实例授权/ }).click();
  await page.getByRole("option", { name: "全部创作者" }).click();
  await page.getByLabel("实例名称").fill("测试算力");
  await page.getByLabel("实例地址").fill(endpoint);
  await button(page, "保存实例").click();
  const instance = page.getByRole("article", { name: "测试算力", exact: true });
  await instance.getByRole("button", { name: "测试连接" }).click();
  await expect(instance.getByText("已连通", { exact: true })).toBeVisible();
  await instance.getByRole("button", { name: "我的任务" }).click();
  await expect(instance.getByText("暂无近期任务")).toBeVisible();
  await page.reload();
  await openSettings(page);
  await expect(page.getByText("测试算力", { exact: true })).toBeVisible();
  await expect(instance.getByText("已连通", { exact: true })).toBeVisible();
});

async function choose(page: Page, field: string, name: string) {
  await page.getByRole("button", { name: new RegExp(field) }).click();
  await page.getByRole("option", { name, exact: true }).click();
}

test("React_Comfy 按授权显示工作流，校验动态参数及参考绑定并发布后重开", async ({ page }) => {
  const member = await configuredMember(page, "comfy_editor");
  await page.context().clearCookies();
  await loginOrBootstrapAdmin(page);
  const create = await page.request.post("/api/comfyui/instances", { data: {
    scope: "public", name: "专用实例", endpointUrl: endpoint, accessPolicy: "selected_creators", grantedUserIds: [member.id],
  } });
  await expect(create).toBeOK();
  const id = (await create.json()).data.id;
  await page.context().clearCookies();
  await expect(await page.request.post("/api/auth/login", { data: { username: member.username, password: member.password } })).toBeOK();
  const card = page.getByRole("article", { name: "专用实例" });
  await openSettings(page);
  await expect(button(page, "授权内网地址")).toHaveCount(0);
  await expect(card.getByRole("button", { name: "编辑实例" })).toHaveCount(0);
  await card.getByRole("button", { name: "管理工作流" }).click();
  await button(page, "导入 ComfyUI API JSON").click();
  await page.getByLabel("工作流名称").fill("参考图重绘");
  await page.getByLabel("媒体模型 ID").fill("refRedraw");
  await page.getByLabel("ComfyUI API JSON", { exact: true }).fill(JSON.stringify({
    1: { class_type: "LoadImage", inputs: { image: "" } },
    2: { class_type: "GenerateImage", inputs: { image: ["1", 0], steps: 20 } },
    3: { class_type: "SaveImage", inputs: { images: ["2", 0] } },
  }));
  await button(page, "添加参数").click();
  await page.getByLabel("参数名", { exact: true }).fill("steps");
  await choose(page, "参数类型", "整数");
  await page.getByText("必填参数", { exact: true }).click();
  await page.getByText("参考图片", { exact: true }).click();
  await page.getByText("参考图片必填", { exact: true }).click();
  for (const [index, node, input, source] of [
    ["1", "#1 LoadImage", "image", "ref.images[0]"],
    ["2", "#2 GenerateImage", "steps", "custom.steps"],
  ] as const) {
    await button(page, "添加绑定").click();
    await choose(page, "目标节点 " + index, node);
    await choose(page, "节点输入 " + index, input);
    await page.getByLabel("输入来源 " + index).fill(source);
  }
  await page.getByLabel("输入来源 2").fill("custom.oldSteps");
  await button(page, "保存并验证").click();
  await expect(page.getByText(/引用了未声明的自定义参数.*oldSteps/)).toBeVisible();
  await expect(button(page, "发布版本")).toBeDisabled();
  await page.getByLabel("输入来源 2").fill("custom.steps");
  await button(page, "保存并验证").click();
  await expect(page.getByText("验证通过", { exact: true })).toBeVisible();
  await button(page, "发布版本").click();
  await expect(page.getByText("已发布 v1", { exact: true })).toBeVisible();
  await page.reload();
  await openSettings(page);
  await card.getByRole("button", { name: "管理工作流" }).click();
  await expect(page.getByText("已发布 v1", { exact: true })).toBeVisible();
  await button(page, "编辑草稿").click();
  await expect(page.getByLabel("参数名", { exact: true })).toHaveValue("steps");
  await expect(page.getByRole("switch", { name: "参考图片必填" })).toBeChecked();
  await expect(page.getByLabel("输入来源 1")).toHaveValue("ref.images[0]");
  await expect(page.getByLabel("输入来源 2")).toHaveValue("custom.steps");

  await page.getByLabel("默认值", { exact: true }).fill("1.5");
  await expect(button(page, "发布版本")).toBeDisabled();
  await button(page, "保存并验证").click();
  await expect(page.getByRole("alert")).toHaveText("steps 的默认值须为整数");

  const models = (await (await page.request.get("/api/ai/media/models")).json()).data;
  const model = models.find((item: { modelId: string }) => item.modelId === "refRedraw");
  expect(model).toMatchObject({ workflowVersionNumber: 1, customParameters: [{ name: "steps", type: "integer", required: true }] });
  for (const [other, images, message] of [[{}, ["ref.png"], "缺少必填自定义参数"], [{ steps: "20" }, ["ref.png"], "必须为整数"],
    [{ steps: 20 }, [], "参考"]] as const) {
    const result = await page.request.post("/api/comfyui/workflows/" + model.workflowId + "/dry-run", {
      data: { useDraft: false, prompt: "雨夜", other, images },
    });
    expect(result.status()).toBe(400);
    expect((await result.json()).message).toContain(message);
  }
  expect(submissions).toBe(0);
  await page.context().clearCookies();
  await configuredMember(page, "comfy_denied");
  await page.reload();
  await openSettings(page);
  await expect(button(page, "添加实例")).toBeVisible();
  await expect(card).toHaveCount(0);
  expect((await page.request.get("/api/comfyui/instances/" + id + "/workflows")).status()).toBe(403);
  expect((await page.request.post("/api/comfyui/workflows/" + model.workflowId + "/validate", { data: {} })).status()).toBe(403);
});
