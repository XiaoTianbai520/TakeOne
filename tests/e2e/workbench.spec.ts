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
  const firstCard = page.locator(".projectCard").filter({ has: page.getByRole("button", { name: "打开项目 初稿" }) });
  await firstCard.hover();
  await page.getByRole("button", { name: "重命名项目 初稿" }).click();
  const dialog = page.getByRole("dialog");
  await dialog.getByRole("textbox").fill("第二稿");
  await dialog.getByRole("button", { name: "保存" }).click();
  const open = page.getByRole("button", { name: "打开项目 第二稿" });
  await open.click();
  await expect(page.locator(".crumbs .projectName")).toHaveText("第二稿");
  await page.goto("/#/home");
  const renamedCard = page.locator(".projectCard").filter({ has: open });
  await renamedCard.hover();
  const remove = page.getByRole("button", { name: "删除项目 第二稿" });
  await remove.click();
  await dialog.getByRole("button", { name: "取消" }).click();
  await expect(open).toBeVisible();
  await renamedCard.hover();
  await remove.click();
  await dialog.getByRole("button", { name: "确认删除" }).click();
  await expect(open).toHaveCount(0);
  await page.reload();
  await expect(page.getByText(/点击“新建项目”/)).toBeVisible();
});

test("画布精简导航及添加节点菜单，仍能导入图片素材", async ({ page }) => {
  await createProject(page, "素材分镜");
  await expect(page.getByRole("navigation", { name: "工作区导航" }).getByRole("button", { name: "画布", exact: true })).toHaveCount(0);
  await expect(page.getByText("项目画布", { exact: true })).toHaveCount(0);
  await expect(page.getByRole("button", { name: "展开资源面板" })).toHaveCount(0);
  const addNode = page.getByRole("button", { name: "添加节点", exact: true });
  await expect(addNode).toHaveCount(1);
  await expect(addNode).toBeEnabled();
  const canvasPicker = page.getByRole("button", { name: "切换画布" });
  await canvasPicker.click();
  await expect(page.getByRole("button", { name: "新增画布" })).toBeVisible();
  await canvasPicker.click();
  await page.locator(".vue-flow__pane").dblclick({ position: { x: 160, y: 180 } });
  for (const label of ["文本", "图片生成", "视频生成", "音频生成", "上传"]) {
    await expect(page.getByRole("menuitem", { name: label, exact: true })).toBeVisible();
  }
  for (const label of ["图片", "视频", "音频"]) {
    await expect(page.getByRole("menuitem", { name: label, exact: true })).toHaveCount(0);
  }
  const [chooser] = await Promise.all([
    page.waitForEvent("filechooser"),
    page.getByRole("menuitem", { name: "上传", exact: true }).click(),
  ]);
  const [canvas] = await Promise.all([
    waitForWrite(page, "画布1.json", body => body.includes('"imageNode"') && body.includes('"image/png"')),
    chooser.setFiles({
      name: "reference.png",
      mimeType: "image/png",
      buffer: Buffer.from("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aXe0AAAAASUVORK5CYII=", "base64"),
    }),
  ]);
  expect(JSON.parse(canvas).nodes[0].type).toBe("imageNode");
  await page.reload();
  await expect(page.getByRole("img", { name: "节点图片" })).toBeVisible();
});

test("工作台布局紧邻导航栏且素材库悬浮于画布上", async ({ page }) => {
  await createProject(page, "工作台布局");
  const navigation = page.getByRole("navigation", { name: "工作区导航" });
  const pane = page.locator(".vue-flow__pane");
  const agent = page.getByRole("complementary", { name: "AI 对话" });
  const assetsButton = navigation.getByRole("button", { name: "素材库", exact: true });
  const library = page.getByRole("region", { name: "素材库", exact: true });
  const canvasPicker = page.getByRole("button", { name: "切换画布" });

  for (const width of [1280, 1920]) {
    await test.step(`${width}px 桌面布局`, async () => {
      await page.setViewportSize({ width, height: 960 });
      await expect.poll(async () => {
        const [navigationBounds, canvasBounds, agentBounds] = await Promise.all([
          navigation.boundingBox(), pane.boundingBox(), agent.boundingBox(),
        ]);
        if (!navigationBounds || !canvasBounds || !agentBounds) return false;
        const leftGap = canvasBounds.x - (navigationBounds.x + navigationBounds.width);
        const rightGap = agentBounds.x - (canvasBounds.x + canvasBounds.width);
        return Math.abs(leftGap) <= 2 && Math.abs(rightGap) <= 2
          && Math.abs(canvasBounds.y - agentBounds.y) <= 2
          && Math.abs(canvasBounds.height - agentBounds.height) <= 2;
      }, { message: "画布填满导航栏和停靠助手之间的空间" }).toBe(true);

      const canvasBounds = await pane.boundingBox();
      await assetsButton.click();
      await expect(library).toBeVisible();
      const [libraryBounds, pickerBounds] = await Promise.all([library.boundingBox(), canvasPicker.boundingBox()]);
      if (!canvasBounds || !libraryBounds || !pickerBounds) throw new Error("工作台布局元素尚未显示");
      expect(libraryBounds.x - canvasBounds.x).toBeGreaterThanOrEqual(0);
      expect(libraryBounds.x - canvasBounds.x).toBeLessThanOrEqual(24);
      expect(libraryBounds.y).toBeGreaterThanOrEqual(pickerBounds.y + pickerBounds.height);
      expect(libraryBounds.y - pickerBounds.y - pickerBounds.height).toBeLessThanOrEqual(24);
      expect(libraryBounds.x + libraryBounds.width).toBeLessThanOrEqual(canvasBounds.x + canvasBounds.width);
      expect(await pane.boundingBox()).toEqual(canvasBounds);
      await library.getByRole("button", { name: "关闭素材库" }).click();
      await expect(library).toHaveCount(0);
    });
  }
});

test("从左侧导航打开唯一的悬浮素材库，保存并拖入素材", async ({ page }) => {
  await createProject(page, "素材复用");
  const assetsButton = page.getByRole("button", { name: "素材库", exact: true });
  const library = page.getByRole("region", { name: "素材库", exact: true });
  await expect(assetsButton).toHaveCount(1);
  await expect(library).toHaveCount(0);
  await assetsButton.click();
  await expect(library).toBeVisible();
  await expect(assetsButton).toHaveAttribute("aria-expanded", "true");
  await library.getByRole("button", { name: "关闭素材库" }).click();
  await expect(library).toHaveCount(0);
  await expect(assetsButton).toHaveAttribute("aria-expanded", "false");

  await expect(page.getByRole("button", { name: "添加节点", exact: true })).toBeEnabled();
  await page.locator(".vue-flow__pane").dblclick({ position: { x: 400, y: 220 } });
  const [chooser] = await Promise.all([
    page.waitForEvent("filechooser"),
    page.getByRole("menuitem", { name: "上传", exact: true }).click(),
  ]);
  await chooser.setFiles({
    name: "reference.png",
    mimeType: "image/png",
    buffer: Buffer.from("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aXe0AAAAASUVORK5CYII=", "base64"),
  });
  await page.getByRole("img", { name: "节点图片" }).click();
  await page.getByRole("button", { name: "添加到素材库" }).click();
  const saveDialog = page.getByRole("dialog", { name: "保存到素材库" });
  await expect(saveDialog).toBeVisible();
  await saveDialog.getByRole("textbox", { name: "素材名称" }).fill("收藏.png");
  await saveDialog.getByRole("button", { name: "保存", exact: true }).click();
  await expect(saveDialog).toBeHidden();
  await assetsButton.click();
  const savedAsset = library.getByText("收藏.png", { exact: true });
  await expect(savedAsset).toBeVisible();
  await savedAsset.dragTo(page.locator(".vue-flow__pane"), { targetPosition: { x: 520, y: 550 } });
  await expect(page.getByRole("img", { name: "节点图片" })).toHaveCount(2);
  await assetsButton.click();
  await expect(library).toHaveCount(0);
});

test("画布自动保存文本节点，重新打开能恢复正文", async ({ page }) => {
  await createProject(page, "分镜");
  await page.getByRole("button", { name: "添加节点", exact: true }).click();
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
