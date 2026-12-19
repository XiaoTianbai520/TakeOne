import { randomUUID } from "node:crypto";
import { createServer } from "node:http";
import { expect, test, type Page } from "@playwright/test";
import { loginOrBootstrapAdmin } from "./e2eAdmin";

const publicToken = "e2e-public-secret-998877";
const personalToken = "e2e-personal-secret-445566";
let comfyUrl: string;
let unauthorizedPort: number;

const mockComfy = createServer((request, response) => {
  if (request.url === "/system_stats") {
    const auth = request.headers.authorization;
    if (auth === `Bearer ${publicToken}` || auth === `Bearer ${personalToken}`) {
      const body = JSON.stringify({
        system: { comfyui_version: "0.3.30", os: "posix" },
        devices: [{ name: "cuda:0 RTX 4090" }],
      });
      response.writeHead(200, { "Content-Type": "application/json" });
      response.end(body);
      return;
    }
    response.writeHead(401).end();
    return;
  }
  response.writeHead(404).end();
});

test.beforeAll(async () => {
  await new Promise<void>((resolve) => mockComfy.listen(0, "127.0.0.1", resolve));
  const address = mockComfy.address();
  if (!address || typeof address === "string") throw new Error("模拟 ComfyUI 启动失败");
  comfyUrl = `http://127.0.0.1:${address.port}`;
  unauthorizedPort = address.port === 65535 ? 65534 : address.port + 1;
});

test.afterAll(() => {
  mockComfy.close();
});

async function registerUser(page: Page, prefix: string) {
  const account = { username: `${prefix}_${randomUUID().slice(0, 10)}`, password: `Comfy!${randomUUID()}` };
  const registered = await page.request.post("/api/auth/register", { data: account });
  await expect(registered).toBeOK();
  const saved = await page.request.put("/api/settings/save", {
    data: {
      settings: {
        providers: [{
          id: "local",
          label: "测试文本模型",
          protocol: "openai-completions",
          apiUrl: "http://127.0.0.1:1/v1",
          apiKey: "local-only",
          enabled: true,
          models: [{ id: "studio", label: "测试助手" }],
        }],
      },
    },
  });
  await expect(saved).toBeOK();
  const me = await page.request.get("/api/auth/me");
  await expect(me).toBeOK();
  const payload = await me.json();
  return { ...account, role: payload.data.role as string };
}

async function openMediaSettings(page: Page) {
  await page.goto("/#/home");
  await page.reload();
  await page.getByRole("button", { name: "设置", exact: true }).click();
  await page.getByRole("button", { name: "媒体模型供应商", exact: true }).click();
  await expect(page.getByRole("heading", { name: "ComfyUI 服务实例" })).toBeVisible();
}

test("ComfyUI 实例管理：管理员添加公共实例，创作者查看、添加个人实例并验证连接", async ({ page }) => {
  const admin = await loginOrBootstrapAdmin(page);
  expect(admin.role).toBe("admin");

  await openMediaSettings(page);
  await expect(page.getByRole("button", { name: "添加公共实例" })).toBeVisible();
  await expect(page.getByRole("button", { name: "授权内网地址" })).toBeVisible();

  // 1. 管理员添加公共 ComfyUI 实例并验证连接
  await page.getByRole("button", { name: "添加公共实例" }).click();
  const publicDialog = page.getByRole("dialog", { name: "添加公共 ComfyUI 实例" });
  await expect(publicDialog).toBeVisible();
  await publicDialog.getByRole("textbox", { name: "实例名称" }).fill("工作室公共 ComfyUI");
  await publicDialog.getByRole("textbox", { name: "服务地址" }).fill(comfyUrl);
  await publicDialog.locator(".el-select").first().click();
  await page.getByRole("option", { name: "Bearer 令牌" }).click();
  await publicDialog.getByRole("textbox", { name: "Bearer 令牌" }).fill(publicToken);
  await publicDialog.getByRole("button", { name: "添加实例" }).click();
  await expect(publicDialog).toBeHidden();

  const publicCard = page.locator(".instanceCard", { hasText: "工作室公共 ComfyUI" });
  await expect(publicCard).toBeVisible();
  await publicCard.getByRole("button", { name: "检测连接" }).click();
  await expect(publicCard.getByText("已连通", { exact: true })).toBeVisible();
  await expect(publicCard.getByText(/ComfyUI 0\.3\.30/)).toBeVisible();
  await expect(page.locator("body")).not.toContainText(publicToken);

  // 公共实例不会自动加入全局内网白名单；管理员需显式在授权内网地址中登记后，创作者才能创建指向该内网地址的个人实例
  const authListBefore = await page.request.get("/api/comfyui/authorized-endpoints");
  await expect(authListBefore).toBeOK();
  expect(await authListBefore.text()).not.toContain(comfyUrl);

  await expect(await page.request.post("/api/comfyui/authorized-endpoints", {
    data: { endpointUrl: comfyUrl, description: "E2E 显式授权个人实例内网地址" },
  })).toBeOK();

  // 2. 切换为普通创作者，验证公共实例只读展示、个人实例连接测试与配置保留
  await page.context().clearCookies();
  const creator = await registerUser(page, "e2e_creator");
  expect(creator.role).toBe("user");

  await openMediaSettings(page);
  await expect(page.getByRole("button", { name: "添加公共实例" })).toHaveCount(0);
  await expect(page.getByRole("button", { name: "授权内网地址" })).toHaveCount(0);

  const creatorPublicCard = page.locator(".instanceCard", { hasText: "工作室公共 ComfyUI" });
  await expect(creatorPublicCard).toBeVisible();
  await expect(creatorPublicCard.getByRole("button", { name: "编辑" })).toHaveCount(0);
  await expect(creatorPublicCard.getByRole("button", { name: "删除" })).toHaveCount(0);
  await creatorPublicCard.getByRole("button", { name: "检测连接" }).click();
  await expect(creatorPublicCard.getByText("已连通", { exact: true })).toBeVisible();

  // 3. 创作者在添加个人实例弹窗中先测试未授权内网端口（失败且保留表单），再保存并触发认证失败验证配置保留
  await page.getByRole("button", { name: "添加个人实例" }).click();
  const personalDialog = page.getByRole("dialog", { name: "添加个人 ComfyUI 实例" });
  await expect(personalDialog).toBeVisible();
  await personalDialog.getByRole("textbox", { name: "实例名称" }).fill("我的个人 ComfyUI");
  await personalDialog.getByRole("textbox", { name: "服务地址" }).fill(`http://127.0.0.1:${unauthorizedPort}`);
  await personalDialog.getByRole("button", { name: "测试连接" }).click();
  await expect(personalDialog.getByRole("alert")).toContainText("地址未授权");
  await expect(personalDialog.getByRole("textbox", { name: "实例名称" })).toHaveValue("我的个人 ComfyUI");

  // 改填已授权的精确地址，但故意填错令牌以验证认证失败后保留已保存配置
  await personalDialog.getByRole("textbox", { name: "服务地址" }).fill(comfyUrl);
  await personalDialog.locator(".el-select").first().click();
  await page.getByRole("option", { name: "Bearer 令牌" }).click();
  await personalDialog.getByRole("textbox", { name: "Bearer 令牌" }).fill("wrong-e2e-token-000");
  await personalDialog.getByRole("button", { name: "添加实例" }).click();
  await expect(personalDialog).toBeHidden();

  const personalCard = page.locator(".instanceCard", { hasText: "我的个人 ComfyUI" });
  await expect(personalCard).toBeVisible();
  await personalCard.getByRole("button", { name: "检测连接" }).click();
  await expect(personalCard.getByText("认证失败", { exact: true })).toBeVisible();
  await expect(page.locator("body")).not.toContainText("wrong-e2e-token-000");

  // 刷新页面后配置依然完整保留
  await page.reload();
  await page.getByRole("button", { name: "设置", exact: true }).click();
  await page.getByRole("button", { name: "媒体模型供应商", exact: true }).click();
  await expect(page.locator(".instanceCard", { hasText: "工作室公共 ComfyUI" })).toBeVisible();
  await expect(page.locator(".instanceCard", { hasText: "我的个人 ComfyUI" })).toBeVisible();
});
