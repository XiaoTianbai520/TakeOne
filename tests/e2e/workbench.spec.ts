import { randomUUID } from "node:crypto";
import { createServer } from "node:http";
import { expect, test, type Page } from "@playwright/test";
import { loginOrBootstrapAdmin } from "./e2eAdmin";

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
  // 共享 BrowserIT 进程的首个注册用户会成为系统管理员；先确保管理员已就绪，再切换为独立随机创作者账号。
  await loginOrBootstrapAdmin(page);
  await page.context().clearCookies();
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
  // 顶栏左侧唯一入口是项目名：owner / manager 直接在顶栏改名。
  await expect(page.locator(".projectNameSlot .projectNameInput")).toHaveValue(name);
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
  await expect(page.locator(".projectNameSlot .projectNameInput")).toHaveValue("第二稿");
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
  await expect(page.getByRole("button", { name: "添加节点", exact: true })).toHaveCount(1);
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

test("工作台单入口壳层：全出血六悬浮岛与内嵌 Agent", async ({ page }) => {
  await createProject(page, "工作台布局");
  const pane = page.locator(".vue-flow__pane");
  const transformPane = page.locator(".vue-flow__transformationpane");
  const quickEntry = page.locator('.islandLeftRail button[aria-label="快速打开"]');
  const assetsButton = page.locator(".islandLeftRail .assetsButton");
  const library = page.locator("#workspaceAssets");
  const agentPanel = page.locator("#agentPanel");
  const agentButton = page.locator("button.agentButton");
  const switcher = page.locator(".islandTopCenter");

  // V4 全出血壳层：左中竖岛单入口、Agent 默认停靠展开、素材库按需挂载
  await expect(page.getByRole("navigation", { name: "工作区导航" })).toHaveCount(1);
  await expect(page.getByRole("button", { name: "素材库", exact: true })).toHaveCount(1);
  await expect(page.getByRole("button", { name: "TakeOne Agent" })).toHaveCount(1);
  await expect(quickEntry).toHaveCount(1);
  await expect(library).toHaveCount(0);
  await expect(agentPanel).toBeVisible();

  // 等待 /home 离场路由过渡结束，避免交叉淡入期间读到旧页横向宽度。
  await expect(page.locator(".homePage")).toHaveCount(0);

  for (const width of [1280, 1920, 2560]) {
    await test.step(`${width}px 桌面布局`, async () => {
      await page.setViewportSize({ width, height: 960 });
      await expect.poll(
        () => page.evaluate(() => document.documentElement.scrollWidth - window.innerWidth),
      ).toBeLessThanOrEqual(2);
      const [topLeft, topCenter, topRight] = await Promise.all([
        page.locator(".islandTopLeft").boundingBox(),
        switcher.boundingBox(),
        page.locator(".islandTopRight").boundingBox(),
      ]);
      if (!topLeft || !topCenter || !topRight) throw new Error("顶部三岛尚未显示");
      expect(Math.abs(topLeft.height - 44)).toBeLessThanOrEqual(2);
      expect(Math.abs(topCenter.height - 44)).toBeLessThanOrEqual(2);
      expect(Math.abs(topRight.height - 44)).toBeLessThanOrEqual(2);
      expect(topLeft.x + topLeft.width).toBeLessThanOrEqual(topCenter.x + 1);
      expect(topCenter.x + topCenter.width).toBeLessThanOrEqual(topRight.x + 1);
    });
  }
  await page.setViewportSize({ width: 1440, height: 900 });
  await expect.poll(async () => (await pane.boundingBox())?.width).toBeGreaterThan(1300);

  // 准备一个画布节点与一个普通文件，验证快速打开首次点击即可同时检索节点与文件
  await pane.dblclick({ position: { x: 160, y: 180 } });
  const [write] = await Promise.all([
    waitForWriteRequest(page, "画布1.json", body => body.includes('"textNode"')),
    page.getByRole("menuitem", { name: "文本", exact: true }).click(),
  ]);
  const projectId = write.url.searchParams.get("projectId");
  expect(write.url.searchParams.has("directory")).toBe(false);
  expect(projectId).toBeTruthy();
  const created = await page.request.put("/api/workspaces/files/write", {
    params: { projectId: projectId!, path: "notes.md" },
    headers: { "Content-Type": "application/octet-stream", "x-takeone-workspace": "1" },
    data: "港口备忘录：第一幕起雾。",
  });
  expect(created.status()).toBe(200);

  const paneBefore = await pane.boundingBox();
  const transformBefore = await transformPane.evaluate(element => element.getAttribute("style"));

  // 素材库为左侧可调宽紧凑抽屉：不改变画布宽高与缩放，不因点击画布外部误关
  await assetsButton.click();
  await expect(library).toBeVisible();
  await expect(assetsButton).toHaveAttribute("aria-expanded", "true");
  expect(await pane.boundingBox()).toEqual(paneBefore);
  expect(await transformPane.evaluate(element => element.getAttribute("style"))).toBe(transformBefore);
  await expect.poll(async () => {
    const box = await library.boundingBox();
    return !!box && Math.abs(box.x - 74) <= 6 && Math.abs(box.y - 68) <= 6;
  }, { message: "素材库抽屉位于左中竖岛右侧" }).toBe(true);
  await pane.click({ position: { x: 760, y: 420 } });
  await expect(library).toBeVisible();
  await expect(agentPanel).toBeVisible();

  // 快速打开：首次点击就能检索到节点和文件
  await quickEntry.click();
  const quickDialog = page.locator(".quickOpen");
  await expect(quickDialog).toBeVisible();
  const results = quickDialog.locator(".resultItem");
  await expect(quickDialog.locator(".status")).toHaveText(/已找到 [1-9]\d* 个文件与节点/);
  await expect(results.filter({ hasText: "文本" }).first()).toBeVisible();
  await expect(results.filter({ hasText: "notes.md" }).first()).toBeVisible();
  await quickDialog.getByRole("textbox", { name: "快速打开文件" }).fill("notes");
  await expect(results).toHaveCount(1);
  await expect(results.first()).toContainText("notes.md");
  // Esc 分层退出：第一次只关闭快速打开对话框，素材库抽屉保持打开
  await page.keyboard.press("Escape");
  await expect(quickDialog).toBeHidden();
  await expect(library).toBeVisible();
  // 第二次 Esc 关闭素材库并恢复焦点到入口
  await page.keyboard.press("Escape");
  await expect(library).toHaveCount(0);
  await expect(assetsButton).toBeFocused();

  // 选中文档文件结果：切到文档模式并直接看到左侧停靠文件树
  await quickEntry.click();
  await expect(quickDialog).toBeVisible();
  await quickDialog.getByRole("textbox", { name: "快速打开文件" }).fill("notes");
  await expect(results).toHaveCount(1);
  await results.first().click();
  await expect(quickDialog).toBeHidden();
  const documentTab = page.locator(".panelSwitcher").getByRole("tab", { name: "文档", exact: true });
  const canvasTab = page.locator(".panelSwitcher").getByRole("tab", { name: "画布", exact: true });
  await expect(documentTab).toHaveAttribute("aria-selected", "true");
  const documentPanel = page.locator(".documentPanel");
  await expect(documentPanel).toBeVisible();
  await expect(documentPanel.locator(".fileTree")).toBeVisible();

  // 文档模式可独立打开素材库，收起抽屉后文档保持打开
  await assetsButton.click();
  await expect(library).toBeVisible();
  await expect(documentPanel).toBeVisible();
  await assetsButton.click();
  await expect(library).toHaveCount(0);
  await expect(documentPanel).toBeVisible();
  await expect(canvasTab).toBeVisible();
  await canvasTab.click();
  await expect(documentTab).toHaveAttribute("aria-selected", "false");
  await expect(pane).toBeVisible();

  // Agent 停靠↔悬浮双态：悬浮态不因点击画布外部误关，Esc 收起并恢复焦点
  await agentPanel.getByRole("button", { name: "切换为悬浮" }).click();
  await expect(agentPanel).toBeVisible();
  await pane.click({ position: { x: 420, y: 420 } });
  await expect(agentPanel).toBeVisible();
  await page.keyboard.press("Escape");
  await expect(agentPanel).toBeHidden();
  await expect(agentButton).toHaveAttribute("aria-expanded", "false");
  await expect(agentButton).toBeFocused();
  await agentButton.click();
  await expect(agentPanel).toBeVisible();
});

test("素材库浮窗保存成品并从浮窗拖回画布", async ({ page }) => {
  await createProject(page, "素材复用");
  const assetsButton = page.locator(".islandLeftRail .assetsButton");
  const library = page.locator("#workspaceAssets");
  const pane = page.locator(".vue-flow__pane");
  await expect(assetsButton).toHaveCount(1);
  await expect(library).toHaveCount(0);
  await assetsButton.click();
  await expect(library).toBeVisible();
  await expect(assetsButton).toHaveAttribute("aria-expanded", "true");
  // #17：工作台唯一入口支持在个人/当前项目间切换，并始终显示当前归属。
  const scopeTabs = library.getByRole("tablist", { name: "素材库作用域" });
  const personalTab = scopeTabs.getByRole("tab", { name: /个人素材库/ });
  const projectTab = scopeTabs.getByRole("tab", { name: /项目素材库/ });
  const ownership = library.locator('[data-testid="asset-scope-ownership"]');
  await expect(scopeTabs).toBeVisible();
  await expect(projectTab).toHaveAttribute("aria-selected", "true");
  await expect(ownership).toContainText("当前归属：项目素材库「素材复用」");
  await personalTab.click();
  await expect(ownership).toContainText("当前归属：个人素材库（仅自己可见）");
  await expect(personalTab).toHaveAttribute("aria-selected", "true");
  await projectTab.click();
  await expect(ownership).toContainText("当前归属：项目素材库「素材复用」");
  await assetsButton.click();
  await expect(library).toHaveCount(0);
  await expect(assetsButton).toHaveAttribute("aria-expanded", "false");

  // 壳层重构后空画布入口为中央提示与双击菜单；后续仍通过同一公开入口完成上传。
  await expect(page.getByText("双击画布 自由生成节点", { exact: true })).toBeVisible();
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
  // 保存动作按需打开素材库浮窗
  await expect(library).toBeVisible();
  const saveDialog = page.getByRole("dialog", { name: "保存到素材库" });
  await expect(saveDialog).toBeVisible();
  await saveDialog.getByRole("textbox", { name: "素材名称" }).fill("收藏.png");
  await expect(saveDialog.getByTestId("asset-save-target-hint")).toContainText("当前归属：项目素材库「素材复用」");
  await saveDialog.getByRole("button", { name: "保存", exact: true }).click();
  await expect(saveDialog).toBeHidden();
  const savedAsset = library.getByText("收藏.png", { exact: true });
  await expect(savedAsset).toBeVisible();
  // 项目素材只在当前项目空间可见；切到个人空间不得混入项目查询结果。
  await personalTab.click();
  await expect(ownership).toContainText("当前归属：个人素材库（仅自己可见）");
  await expect(library.getByText("收藏.png", { exact: true })).toHaveCount(0);
  await projectTab.click();
  await expect(ownership).toContainText("当前归属：项目素材库「素材复用」");
  await expect(savedAsset).toBeVisible();
  // 浮窗覆盖画布节点：先收起再选中节点，随后「添加到素材库」会按需重新打开浮窗。
  await assetsButton.click();
  await expect(library).toHaveCount(0);
  // 另存一份到个人素材库，验证个人素材不会出现在项目空间。
  await page.getByRole("img", { name: "节点图片" }).first().click();
  await page.getByRole("button", { name: "添加到素材库" }).click();
  await expect(saveDialog).toBeVisible();
  // Element Plus 将原生 radio 视觉隐藏，点击可见标签更贴近真实用户操作。
  await saveDialog.getByText("个人素材库（仅自己可见）", { exact: true }).click();
  await expect(saveDialog.getByRole("radio", { name: "个人素材库（仅自己可见）" })).toBeChecked();
  await saveDialog.getByRole("textbox", { name: "素材名称" }).fill("私有.png");
  await expect(saveDialog.getByTestId("asset-save-target-hint")).toContainText("当前归属：个人素材库（仅自己可见）");
  await saveDialog.getByRole("button", { name: "保存", exact: true }).click();
  await expect(saveDialog).toBeHidden();
  await expect(ownership).toContainText("当前归属：个人素材库（仅自己可见）");
  await expect(library.getByText("私有.png", { exact: true })).toBeVisible();
  await expect(library.getByText("收藏.png", { exact: true })).toHaveCount(0);
  // #26 个人素材复制到项目：明确展示目标项目、共享范围与内容；取消不留记录，确认后得到独立项目副本。
  const copyDialog = page.locator('[data-testid="asset-copy-dialog"]');
  const copyTarget = page.locator('[data-testid="asset-copy-target"]');
  const copyConfirm = page.locator('[data-testid="asset-copy-confirm"]');
  const copySummary = page.locator('[data-testid="asset-copy-summary"]');
  const shareScope = page.locator('[data-testid="asset-copy-share-scope"]');
  const operationNotice = library.locator('[data-testid="asset-copy-update-notice"]');
  const privateCard = library.locator(".assetCard").filter({ hasText: "私有.png" });
  const pickCopyTarget = async () => {
    await expect(copyDialog).toBeVisible();
    await expect(copyDialog.getByText("仅列出你有写入权限的项目")).toBeVisible();
    await copyTarget.click();
    await page.locator(".el-select-dropdown__item:visible", { hasText: "素材复用" }).first().click();
  };
  await privateCard.hover();
  await privateCard.locator('[data-testid="asset-copy-trigger"]').click();
  await expect(copyDialog).toBeVisible();
  await expect(copyConfirm).toBeDisabled();
  await expect(copySummary).toHaveCount(0);
  await pickCopyTarget();
  await expect(copySummary).toBeVisible();
  await expect(copySummary).toContainText("内容：私有.png");
  await expect(copySummary).toContainText("v1");
  await expect(copySummary).toContainText("独立素材 ID");
  await expect(shareScope).toContainText("目标项目「素材复用」");
  await expect(shareScope).toContainText("全体成员可读");
  await expect(shareScope).toContainText("不会共享你的个人原件或私有上下文");
  await expect(copyConfirm).toBeEnabled();
  await page.locator('[data-testid="asset-copy-cancel"]').click();
  await expect(copyDialog).toBeHidden();
  await projectTab.click();
  await expect(ownership).toContainText("当前归属：项目素材库「素材复用」");
  await expect(library.locator(".assetCard").filter({ hasText: "私有.png" })).toHaveCount(0);
  await expect(operationNotice).toHaveCount(0);
  await personalTab.click();
  await expect(ownership).toContainText("当前归属：个人素材库（仅自己可见）");
  await expect(privateCard).toBeVisible();
  await privateCard.hover();
  await privateCard.locator('[data-testid="asset-copy-trigger"]').click();
  await pickCopyTarget();
  await expect(copySummary).toBeVisible();
  await expect(copyConfirm).toBeEnabled();
  await copyConfirm.click();
  await expect(copyDialog).toBeHidden();
  await expect(operationNotice).toBeVisible();
  await expect(operationNotice).toContainText("已复制到项目「素材复用」");
  await expect(operationNotice).toContainText("素材 ID");
  await expect(privateCard).toHaveCount(1);
  await projectTab.click();
  await expect(ownership).toContainText("当前归属：项目素材库「素材复用」");
  await expect(savedAsset).toBeVisible();
  const projectCopyCard = library
    .locator(".assetCard")
    .filter({ hasText: "私有.png" })
    .filter({ has: page.locator('[data-testid="asset-copy-provenance"]') });
  const projectCopyProvenance = projectCopyCard.locator('[data-testid="asset-copy-provenance"]');
  await expect(projectCopyCard).toHaveCount(1);
  await expect(projectCopyProvenance).toContainText("副本 · 来源 个人素材库 v1");
  // #26 主动更新：原件升版不自动同步；取消不改动副本，确认后保留项目素材 ID 并显示当前同步结果。
  const personalListRes = await page.request.get("/api/asset-library/assets?scope=personal&view=recent&size=100");
  expect(personalListRes.status()).toBe(200);
  const personalPayload = (await personalListRes.json()) as {
    data?: { items?: Array<{ id: string; name: string; version: number }> };
  };
  const privateOriginal = (personalPayload.data?.items ?? []).find(item => item.name === "私有.png");
  if (!privateOriginal) throw new Error("个人素材库未找到原件 私有.png");
  const renameRes = await page.request.patch(`/api/asset-library/assets/${privateOriginal.id}`, {
    data: { expectedVersion: privateOriginal.version, name: "私有-新版.png" },
  });
  expect(renameRes.status()).toBe(200);
  await expect(projectCopyProvenance).toContainText("副本 · 来源 个人素材库 v1");
  const updateDialog = page.locator('[data-testid="asset-update-dialog"]');
  const updateStatus = page.locator('[data-testid="asset-update-status"]');
  const updateConfirm = page.locator('[data-testid="asset-update-confirm"]');
  await projectCopyCard.hover();
  await projectCopyCard.locator('[data-testid="asset-update-source-trigger"]').click();
  await expect(updateDialog).toBeVisible();
  await expect(updateStatus).toContainText("原件已有新版本 v2");
  await expect(updateStatus).toContainText("上次同步自原件 v1");
  await expect(updateConfirm).toBeEnabled();
  await page.locator('[data-testid="asset-update-cancel"]').click();
  await expect(updateDialog).toBeHidden();
  await expect(projectCopyProvenance).toContainText("副本 · 来源 个人素材库 v1");
  await expect(projectCopyCard).toHaveCount(1);
  await projectCopyCard.hover();
  await projectCopyCard.locator('[data-testid="asset-update-source-trigger"]').click();
  await expect(updateDialog).toBeVisible();
  await expect(updateStatus).toContainText("原件已有新版本 v2");
  await expect(updateConfirm).toBeEnabled();
  await updateConfirm.click();
  await expect(updateDialog).toBeHidden();
  await expect(operationNotice).toBeVisible();
  await expect(operationNotice).toContainText("已从原件更新「私有.png」");
  await expect(operationNotice).toContainText("副本 v2");
  await expect(operationNotice).toContainText("当前同步自原件 v2");
  await expect(operationNotice).toContainText(/素材 ID .*保持不变/);
  await expect(projectCopyProvenance).toContainText("副本 · 来源 个人素材库 v2");
  await expect(projectCopyCard).toHaveCount(1);
  await expect(savedAsset).toBeVisible();
  await expect(library.getByText("私有-新版.png", { exact: true })).toHaveCount(0);
  const paneBefore = await pane.boundingBox();
  const transformPane = page.locator(".vue-flow__transformationpane");
  const transformBefore = await transformPane.evaluate(element => element.getAttribute("style"));
  // 素材库抽屉覆盖画布左侧，停靠 Agent 占右侧，拖放点选在两者之间的中央开放画布区域。
  await savedAsset.dragTo(pane, { targetPosition: { x: 860, y: 480 } });
  await expect(page.getByRole("img", { name: "节点图片" })).toHaveCount(2);
  expect(await pane.boundingBox()).toEqual(paneBefore);
  expect(await transformPane.evaluate(element => element.getAttribute("style"))).toBe(transformBefore);
  await expect(library).toBeVisible();
  await assetsButton.click();
  await expect(library).toHaveCount(0);
});

test("素材库批量导入、文件夹移动与标签在重开后保留", async ({ page }) => {
  await createProject(page, "批量导入");
  const assetsButton = page.locator(".islandLeftRail .assetsButton");
  const library = page.locator("#workspaceAssets");
  await assetsButton.click();
  await expect(library).toBeVisible();
  await expect(library.locator('[data-testid="asset-scope-ownership"]')).toContainText("当前归属：项目素材库「批量导入」");

  // 1. 确认前列出文件与目标空间；开始导入后逐项显示结果，完成不残留待处理内容。
  await library.locator('[data-testid="asset-upload-trigger"]').click();
  const importDialog = page.getByRole("dialog", { name: "导入素材" });
  await expect(importDialog).toBeVisible();
  await expect(importDialog.getByTestId("asset-import-target")).toContainText("项目素材库「批量导入」");
  await expect(importDialog.getByTestId("asset-import-start")).toBeDisabled();
  const [chooser] = await Promise.all([
    page.waitForEvent("filechooser"),
    importDialog.locator('[data-testid="asset-pick-files"]').click(),
  ]);
  await chooser.setFiles([
    {
      name: "设定稿.png",
      mimeType: "image/png",
      buffer: Buffer.from("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aXe0AAAAASUVORK5CYII=", "base64"),
    },
    { name: "notes.txt", mimeType: "text/plain", buffer: Buffer.from("镜头备注") },
  ]);
  await expect(importDialog.locator('[data-testid="asset-import-entry"]')).toHaveCount(2);
  await expect(importDialog.getByTestId("asset-import-start")).toBeEnabled();
  await importDialog.getByTestId("asset-import-start").click();
  await expect(importDialog.locator('[data-testid="asset-import-entry"].status-done')).toHaveCount(2, { timeout: 30000 });
  await expect(importDialog.getByTestId("asset-import-summary")).toContainText("已导入 2 / 2");
  await importDialog.getByRole("button", { name: "完成", exact: true }).click();
  await expect(importDialog).toBeHidden();
  await expect(library.getByText("设定稿.png", { exact: true })).toBeVisible();
  await expect(library.getByText("notes.txt", { exact: true })).toBeVisible();

  // 2. 展开完整管理大窗，新建文件夹后把素材移动进去（同空间内整理，素材 ID 不变）。
  await library.getByTestId("asset-expand-full").click();
  const fullModal = page.getByRole("dialog", { name: "完整素材库管理" });
  await expect(fullModal).toBeVisible();
  await fullModal.getByRole("button", { name: "新建文件夹", exact: true }).click();
  const nameBox = page.locator(".el-message-box");
  await expect(nameBox).toBeVisible();
  await nameBox.locator("input").fill("分镜");
  await nameBox.getByRole("button", { name: "创建", exact: true }).click();
  await expect(fullModal.locator("button.folderItemTree", { hasText: "分镜" })).toBeVisible();
  await fullModal.getByRole("button", { name: "全部素材", exact: true }).click();
  const card = fullModal.locator("article.assetCard", { hasText: "设定稿.png" });
  await card.hover();
  await card.getByRole("button", { name: "移动素材 设定稿.png" }).click();
  const moveDialog = page.getByTestId("asset-move-dialog");
  await expect(moveDialog).toBeVisible();
  await moveDialog.getByTestId("asset-move-select").selectOption({ label: "分镜" });
  await moveDialog.getByTestId("asset-move-confirm").click();
  await expect(moveDialog).toBeHidden();
  await expect(fullModal.locator("button.folderItemTree", { hasText: "分镜" })).toContainText("1");

  // 3. 在预览侧栏编辑标签。
  await card.click();
  const previewDialog = page.getByRole("dialog", { name: "素材预览" });
  await expect(previewDialog).toBeVisible();
  await previewDialog.getByRole("textbox", { name: "添加标签" }).fill("角色");
  await previewDialog.getByRole("textbox", { name: "添加标签" }).press("Enter");
  await expect(previewDialog.getByRole("button", { name: "移除标签 角色" })).toBeVisible();
  await previewDialog.getByRole("button", { name: "关闭预览" }).click();
  await expect(previewDialog).toBeHidden();

  // 4. 重开工作台与完整素材库管理：层级、素材所在文件夹与标签均保留。
  await page.reload();
  await expect(assetsButton).toBeVisible({ timeout: 15000 });
  await assetsButton.click();
  await expect(library).toBeVisible();
  await library.getByTestId("asset-expand-full").click();
  await expect(fullModal).toBeVisible();
  await expect(fullModal.getByRole("group", { name: "按标签筛选" }).getByRole("button", { name: /#角色/ })).toBeVisible();
  const folderRow = fullModal.locator("button.folderItemTree", { hasText: "分镜" });
  await expect(folderRow).toBeVisible();
  await folderRow.click();
  await expect(fullModal.getByText("设定稿.png", { exact: true })).toBeVisible();
  await expect(fullModal.getByText("notes.txt", { exact: true })).toHaveCount(0);

  // 5. 重开后两类素材仍可读：文本预览内容完整，PNG 预览可真实加载像素。
  await fullModal.getByRole("button", { name: "全部素材", exact: true }).click();
  await fullModal.locator("article.assetCard", { hasText: "notes.txt" }).getByText("notes.txt", { exact: true }).click();
  const reopenedPreview = page.getByRole("dialog", { name: "素材预览" });
  await expect(reopenedPreview).toBeVisible();
  await expect(reopenedPreview.locator("pre.previewText")).toContainText("镜头备注");
  await reopenedPreview.getByRole("button", { name: "关闭预览" }).click();
  await expect(reopenedPreview).toBeHidden();
  await fullModal.locator("article.assetCard", { hasText: "设定稿.png" }).getByText("设定稿.png", { exact: true }).click();
  await expect(reopenedPreview).toBeVisible();
  const reopenedImage = reopenedPreview.locator("img.previewImage");
  await expect(reopenedImage).toBeVisible();
  await expect
    .poll(() =>
      reopenedImage.evaluate(node => {
        const image = node as HTMLImageElement;
        return image.complete && image.naturalWidth > 0;
      }),
    )
    .toBe(true);
  await reopenedPreview.getByRole("button", { name: "关闭预览" }).click();
  await expect(reopenedPreview).toBeHidden();
});

test("画布自动保存文本节点，重新打开能恢复正文", async ({ page }) => {
  await createProject(page, "分镜");
  const canvasPicker = page.getByRole("button", { name: "切换画布" });
  await expect(canvasPicker).toBeEnabled({ timeout: 15000 });
  await expect(canvasPicker).toContainText("画布1", { timeout: 15000 });
  await page.locator(".vue-flow__pane").dblclick({ position: { x: 160, y: 180 } });
  const textMenuItem = page.getByRole("menuitem", { name: "文本", exact: true });
  await expect(textMenuItem).toBeVisible();
  // 节点初始化可能先保存一版空画布，需等到正文文件与画布建立关联。
  const [canvas] = await Promise.all([
    waitForWrite(page, "画布1.json", body => body.includes('"textPath"')),
    textMenuItem.click(),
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

test("画布超过文本快照上限时仍能编辑、保存并重开", async ({ page }) => {
  test.setTimeout(90000);
  await register(page);
  const project = await page.request.post("/api/workspaces/projects", { data: { name: "长篇分镜" } });
  await expect(project).toBeOK();
  const projectId = (await project.json()).data.id;
  const path = "长篇.json";
  const textPath = "assets/opening/content.md";
  const text = "第一幕，清晨。";
  const prompt = "幕".repeat(7 * 1024 * 1024);
  const node = { id: "opening", type: "textNode", position: { x: 125, y: 80 }, data: { label: "开场", textPath, prompt } };
  const canvas = { toonflowCanvas: true, nodes: [node], edges: [], viewport: { x: 0, y: 0, zoom: 1 } };
  const put = async (target: string, data: string) => {
    const response = await page.request.put("/api/workspaces/files/write", {
      params: { projectId, path: target, exclusive: true }, headers: { "Content-Type": "application/octet-stream" }, data: Buffer.from(data),
    });
    await expect(response).toBeOK();
    return (await response.json()).data;
  };
  await put(textPath, text);
  const original = await put(path, JSON.stringify(canvas));
  const firstSave = page.waitForResponse(response => {
    const url = new URL(response.url());
    return url.searchParams.get("path") === path && url.searchParams.get("expectedRevision") === original.sha256;
  });
  await page.goto("/");
  await page.getByRole("button", { name: "打开项目 长篇分镜" }).click();
  await expect(page.getByLabel("文本内容", { exact: true })).toHaveText(text);
  await page.getByRole("button", { name: "添加节点", exact: true }).click();
  await page.getByRole("menuitem", { name: "文本", exact: true }).click();
  expect((await firstSave).status()).toBe(200);
  await page.goto("/#/home");
  const open = page.getByRole("button", { name: "打开项目 长篇分镜" });
  await expect(open).toBeVisible();
  const response = await page.request.get("/api/workspaces/files/read", { params: { projectId, path } });
  await expect(response).toBeOK();
  const updated = await response.json();
  expect(updated.nodes).toHaveLength(2);
  const opening = updated.nodes.find((item: { id: string }) => item.id === "opening");
  expect(opening.data.prompt === prompt).toBe(true);
  expect(opening.position).toEqual(node.position);
  expect(opening.data.textPath).toBe(textPath);
  await open.click();
  await expect(page.getByLabel("文本内容", { exact: true })).toHaveText(text);
});

test("画布并发编辑时两名成员使用同一版本，后保存者看到冲突且先保存的版本可重开", async ({ page, browser, baseURL }) => {
  const path = "画布1.json";
  const [created] = await Promise.all([
    waitForWriteRequest(page, path, body => body.includes('"toonflowCanvas"')),
    createProject(page, "共同分镜"),
  ]);
  const projectId = created.url.searchParams.get("projectId")!;
  const editor = await browser.newPage({ baseURL });
  try {
    const { username } = await register(editor);
    await expect(await page.request.post(`/api/workspaces/projects/${projectId}/members`, {
      data: { username, role: "editor" },
    })).toBeOK();
    await editor.goto("/");
    await editor.getByRole("button", { name: "打开项目 共同分镜" }).click();
    for (const user of [page, editor]) {
      await expect(user.getByRole("button", { name: "切换画布" })).toContainText("画布1");
    }
    await editor.getByRole("button", { name: "添加节点", exact: true }).click();
    const [first] = await Promise.all([
      waitForWriteRequest(editor, path, body => body.includes('"textPath"')),
      editor.getByRole("menuitem", { name: "文本", exact: true }).click(),
    ]);
    const script = "第一幕，先保存的剧本。";
    await editor.locator(".textContent").hover();
    await editor.getByRole("button", { name: "编辑", exact: true }).click();
    await Promise.all([
      waitForWrite(editor, JSON.parse(first.body).nodes[0].data.textPath, body => body.trim() === script),
      editor.getByRole("textbox", { name: "编辑文本内容" }).fill(script),
    ]);
    // 离开项目会冲刷首位成员仍在排队的画布自动保存，之后记录真正的基准版本。
    await editor.goto("/#/home");
    await expect(editor.getByRole("button", { name: "打开项目 共同分镜" })).toBeVisible();
    const snapshot = async () => {
      const response = await page.request.get("/api/workspaces/files/read", { params: { projectId, path, snapshot: true } });
      await expect(response).toBeOK();
      return (await response.json()).data;
    };
    const saved = await snapshot();
    expect(JSON.parse(saved.text)).toEqual(JSON.parse(first.body));

    await page.getByRole("button", { name: "添加节点", exact: true }).click();
    const [conflict] = await Promise.all([
      page.waitForResponse(response => new URL(response.url()).searchParams.get("path") === path && response.request().method() === "PUT"),
      page.getByRole("menuitem", { name: "图片生成", exact: true }).click(),
    ]);
    expect(conflict.status()).toBe(409);
    expect(new URL(conflict.url()).searchParams.get("expectedRevision")).toBe(first.url.searchParams.get("expectedRevision"));
    const banner = page.getByRole("alert").filter({ hasText: "文件已在其他位置被修改" });
    await expect(banner).toContainText(path);
    expect(await snapshot()).toMatchObject({ revision: saved.revision, text: saved.text });
    await banner.getByRole("button", { name: "载入最新版本" }).click();
    await page.getByRole("dialog").getByRole("button", { name: "载入最新版本" }).click();
    await expect(banner).toBeHidden();
    await expect(page.getByLabel("文本内容", { exact: true })).toHaveText(script);
  } finally {
    await editor.close();
  }
});

async function waitForWrite(page: Page, path: string, matches: (body: string) => boolean) {
  return (await waitForWriteRequest(page, path, matches)).body;
}

async function waitForWriteRequest(page: Page, path: string, matches: (body: string) => boolean) {
  const response = await page.waitForResponse(response => {
    const url = new URL(response.url());
    return url.pathname === "/api/workspaces/files/write" && url.searchParams.get("path") === path &&
      response.request().method() === "PUT" && matches(response.request().postData() ?? "");
  });
  expect(response.status()).toBe(200);
  return { body: response.request().postData()!, url: new URL(response.url()) };
}

test("助手显示流式回复，刷新后恢复历史对话", async ({ page }) => {
  await createProject(page, "助手");
  const agentButton = page.locator("button.agentButton");
  const agentPanel = page.locator("#agentPanel");
  // V4 壳层下 Agent 默认停靠展开，无需手动点击开启。
  await expect(agentPanel).toBeVisible();
  await expect(agentButton).toHaveAttribute("aria-expanded", "true");
  const messageBox = agentPanel.getByRole("textbox", { name: "消息", exact: true });
  await expect(messageBox).toHaveAttribute("contenteditable", "true", { timeout: 15000 });
  await messageBox.fill(prompt);
  await agentPanel.getByRole("button", { name: "发送消息" }).click();
  const messages = agentPanel.getByRole("region", { name: "对话消息" });
  await expect(messages).toContainText(prompt);
  await expect(messages).toContainText(reply);
  await expect(agentPanel.getByRole("button", { name: "发送消息" })).toBeVisible();
  await page.reload();
  await expect(agentPanel).toBeVisible({ timeout: 15000 });
  await expect(messages).toContainText(prompt);
  await expect(messages).toContainText(reply);
});
