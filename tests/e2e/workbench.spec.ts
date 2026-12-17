import { randomUUID } from "node:crypto";
import { createServer } from "node:http";
import { expect, test, type Page } from "@playwright/test";

const prompt = "请用一句话描述黄昏的码头";
const reply = "落日把渔船的影子拉到岸边。";
let modelUrl: string;
const model = createServer(async (request, response) => {
  let body = "";
  request.setEncoding("utf8");
  for await (const chunk of request) body += chunk;
  if (!request.url?.endsWith("/chat/completions") || !body.includes(prompt)) {
    response.writeHead(400).end();
    return;
  }
  response.writeHead(200, { "Content-Type": "text/event-stream" });
  for (const content of [reply.slice(0, 5), reply.slice(5), ""]) {
    const event = {
      id: "chatcmpl-local", object: "chat.completion.chunk", created: Math.floor(Date.now() / 1000),
      model: "studio", choices: [{ index: 0, delta: { role: "assistant", content }, finish_reason: content ? null : "stop" }],
    };
    response.write(`data: ${JSON.stringify(event)}\n\n`);
  }
  response.end("data: [DONE]\n\n");
});

test.beforeAll(async () => {
  await new Promise<void>(resolve => model.listen(0, "127.0.0.1", resolve));
  const address = model.address();
  if (!address || typeof address === "string") throw new Error("模拟模型启动失败");
  modelUrl = `http://127.0.0.1:${address.port}/v1`;
});

test.afterAll(() => { model.close(); });

async function register(page: Page) {
  const account = { username: "e2e_" + randomUUID().slice(0, 12), password: "Studio!" + randomUUID() };
  const registered = await page.request.post("/api/auth/register", { data: account });
  await expect(registered).toBeOK();
  const saved = await page.request.put("/api/settings/save", {
    data: { settings: { providers: [{
      id: "local", label: "测试模型", protocol: "openai-completions", apiUrl: modelUrl,
      apiKey: "local-only", enabled: true, models: [{ id: "studio", label: "测试助手" }],
    }] } },
  });
  await expect(saved).toBeOK();
  return account;
}

async function createProject(page: Page, name: string) {
  await register(page);
  await page.goto("/");
  await page.getByRole("button", { name: "新建项目", exact: true }).click();
  const dialog = page.getByRole("dialog");
  await dialog.getByRole("textbox").fill(name);
  await dialog.getByRole("button", { name: "创建" }).click();
  await expect(page).toHaveURL(/#\/workspace/);
  await expect(page.locator(".crumbs .projectName")).toHaveText(name);
}

test("登录拒绝错误密码，成功后刷新保留会话", async ({ page }) => {
  const account = await register(page);
  await page.context().clearCookies();
  await page.goto("/#/home");
  await expect(page).toHaveURL(/#\/login/);
  await page.locator("#loginUsername").fill(account.username);
  const password = page.locator("#loginPassword");
  const login = page.getByRole("button", { name: "登录", exact: true });
  await password.fill("Wrong!123456");
  await login.click();
  await expect(page.getByRole("alert")).toContainText("用户名或密码");
  await password.fill(account.password);
  await login.click();
  await expect(page).toHaveURL(/#\/home/);
  await page.reload();
  await expect(page.getByRole("button", { name: "新建项目", exact: true })).toBeVisible();
});

test("项目创建、改名、重新打开和确认删除", async ({ page }) => {
  await createProject(page, "初稿");
  await page.goto("/#/home");
  await page.getByRole("button", { name: "重命名项目 初稿" }).click();
  const dialog = page.getByRole("dialog");
  await dialog.getByRole("textbox").fill("第二稿");
  await dialog.getByRole("button", { name: "保存" }).click();
  const open = page.getByRole("button", { name: "打开项目 第二稿" });
  await open.click();
  await expect(page.locator(".crumbs .projectName")).toHaveText("第二稿");
  await page.goto("/#/home");
  const remove = page.getByRole("button", { name: "删除项目 第二稿" });
  await remove.click();
  await dialog.getByRole("button", { name: "取消" }).click();
  await expect(open).toBeVisible();
  await remove.click();
  await dialog.getByRole("button", { name: "确认删除" }).click();
  await expect(open).toHaveCount(0);
  await page.reload();
  await expect(page.getByText(/点击“新建项目”/)).toBeVisible();
});

test("画布自动保存文本节点，重新打开能恢复正文", async ({ page }) => {
  await createProject(page, "分镜");
  await page.getByRole("button", { name: "添加节点", exact: true }).first().click();
  // 节点初始化可能先保存一版空画布，需等到正文文件与画布建立关联。
  const [canvas] = await Promise.all([
    waitForWrite(page, "画布1.json", body => body.includes('"textPath"')),
    page.getByRole("menuitem", { name: "文本", exact: true }).click(),
  ]);
  const [node] = JSON.parse(canvas).nodes;
  expect(node.type).toBe("textNode");
  expect(node.data.textPath).toBe(`assets/${node.id}/content.md`);
  await page.locator(".textContent").hover();
  await page.getByRole("button", { name: "编辑", exact: true }).click();
  const text = "第一幕，港口起雾。";
  await Promise.all([
    waitForWrite(page, node.data.textPath, body => body.trim() === text),
    page.getByRole("textbox", { name: "编辑文本内容" }).fill(text),
  ]);
  await page.reload();
  await expect(page.getByLabel("文本内容", { exact: true })).toHaveText(text);
});

async function waitForWrite(page: Page, path: string, matches: (body: string) => boolean) {
  const response = await page.waitForResponse(response => {
    const url = new URL(response.url());
    return url.pathname === "/api/workspaces/files/write" && url.searchParams.get("path") === path &&
      response.request().method() === "PUT" && matches(response.request().postData() ?? "");
  });
  expect(response.status()).toBe(200);
  return response.request().postData()!;
}

test("助手显示流式回复，刷新后恢复历史对话", async ({ page }) => {
  await createProject(page, "助手");
  await page.getByRole("textbox", { name: "消息", exact: true }).fill(prompt);
  await page.getByRole("button", { name: "发送消息" }).click();
  const messages = page.getByRole("region", { name: "对话消息" });
  await expect(messages).toContainText(prompt);
  await expect(messages).toContainText(reply);
  await expect(page.getByRole("button", { name: "发送消息" })).toBeVisible();
  await page.reload();
  await expect(messages).toContainText(prompt);
  await expect(messages).toContainText(reply);
});
