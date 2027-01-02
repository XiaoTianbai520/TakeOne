import fs from "node:fs";
import http from "node:http";
import path from "node:path";
import { fileURLToPath, pathToFileURL } from "node:url";
import { expect } from "@playwright/test";
import { capture as takeSnapshot, launchBrowser, pageOptions } from "./design-fidelity/capture.mjs";
import { verifyBaselines } from "./design-fidelity/gate.mjs";

const rootDir = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..");
const buildDir = path.join(rootDir, "build/web");
const outDir = path.join(rootDir, ".tmp/ui-smoke");
const MIME = {
  ".html": "text/html; charset=utf-8",
  ".js": "application/javascript; charset=utf-8",
  ".css": "text/css; charset=utf-8",
  ".svg": "image/svg+xml",
  ".png": "image/png",
  ".jpg": "image/jpeg",
  ".ico": "image/x-icon",
  ".json": "application/json; charset=utf-8",
  ".woff2": "font/woff2",
  ".wasm": "application/wasm",
};

export function startStaticServer() {
  return new Promise((resolve, reject) => {
    const server = http.createServer((req, res) => {
      const reqUrl = new URL(req.url || "/", "http://127.0.0.1");
      let filePath = path.join(buildDir, decodeURIComponent(reqUrl.pathname));
      if (!filePath.startsWith(buildDir + path.sep) || !fs.existsSync(filePath) || fs.statSync(filePath).isDirectory()) {
        filePath = path.join(buildDir, "index.html");
      }
      const ext = path.extname(filePath).toLowerCase();
      res.writeHead(200, { "Content-Type": MIME[ext] || "application/octet-stream" });
      fs.createReadStream(filePath).pipe(res);
    });
    server.on("error", reject);
    server.listen(0, "127.0.0.1", () => {
      const addr = server.address();
      resolve({ server, baseUrl: `http://127.0.0.1:${addr.port}` });
    });
  });
}

async function verifyVideoSwitch(page, snapshot) {
  const titles = ["直接导出成片", "历史重新添加成片"];
  const nodes = titles.map((label, index) => ({
    id: "film" + index, type: "videoNode", position: { x: 100 + 420 * index, y: 120 },
    width: 358, height: 200, data: { label, prompt: "", mentions: [], parameters:{}, origin: "composed", outputs: { video: { dataType: "VIDEO", value: {
      resultId: "film" + index, version: 1, url: "assets/canvas-media/film" + index, mimeType: "video/mp4", durationMs: 2000,
    } } } },
  }));
  snapshot.text = JSON.stringify({ toonflowCanvas: true, nodes, edges: [], viewport: { x: 0, y: 0, zoom: 1 } });
  await page.route(url => url.pathname.endsWith("/files/read") && url.searchParams.get("path")?.startsWith("assets/canvas-media/"),
    route => route.fulfill({ contentType: "video/mp4", body: Buffer.alloc(0) }));
  await page.reload();
  const prompt = title => page.getByRole("region", { name: title + " 视频提示词面板", exact: true })
    .getByRole("textbox", { name: "创作提示词", exact: true });
  for (const title of titles) {
    await page.getByRole("heading", { name: title, exact: true }).click();
    await expect(prompt(title)).toHaveValue("");
    await prompt(title).fill("续写 " + title);
    await expect(page.getByText("已保存", { exact: true })).toBeVisible();
  }
  await page.getByRole("heading", { name: titles[0], exact: true }).click();
  await expect(prompt(titles[0])).toHaveValue("续写 " + titles[0]);
  expect(JSON.parse(snapshot.text).nodes.map(n => n.data.prompt)).toEqual(titles.map(title => "续写 " + title));
}

async function verifyPromptBars(page, snapshot) {
  const types = [["image", "图片"], ["audio", "音频"], ["video", "视频"]];
  const nodes = types.map(([kind, label], i) => ({
    id: kind, type: kind + "Node", width: 304, height: 178, position: { x: 105 + i * 374, y: 115 },
    data: { mentions: [], parameters:{}, label: label + "示例", prompt: "站台" },
  }));
  snapshot.text = JSON.stringify({ toonflowCanvas: true, nodes, edges: [], viewport: { x: 0, y: 0, zoom: 1 } });
  await page.reload();
  const button = name => page.getByRole("button", { name, exact: true });
  let reference;
  for (const [, label] of types) {
    await page.getByRole("heading", { name: label + "示例", exact: true }).click();
    const bar = page.getByRole("region", { name: label + "示例 " + label + "提示词面板" });
    await expect(bar).toBeInViewport({ ratio: 1 });
    const box = await bar.boundingBox();
    const input = bar.getByRole("textbox", { name: "创作提示词" });
    const controls = [button("添加参考"), button("更多设置"), input, button("生成")];
    const layout = [box.width, box.height];
    for (const control of controls) {
      await expect(control).toBeInViewport({ ratio: 1 });
      const rect = await control.boundingBox();
      layout.push(rect.x - box.x, rect.y - box.y, rect.width, rect.height);
    }
    reference ??= layout;
    layout.forEach((value, i) => expect(Math.abs(value - reference[i])).toBeLessThanOrEqual(2));
    await input.fill(label + "测试");
    await input.press("Control+p");
    await expect(page.getByRole("dialog", { name: "快速定位画布节点" })).toHaveCount(0);
    await button("更多设置").click();
    await expect(bar.getByText("模型输入预览")).toBeVisible();
    await button("更多设置").click();
    await expect(bar.getByText("模型输入预览")).toHaveCount(0);
    await expect(input).toHaveValue(label + "测试");
    await expect(page.getByText("已保存", { exact: true })).toBeVisible();
    await expect.poll(() => JSON.parse(snapshot.text).nodes.find(node => node.data.label === label + "示例")?.data.prompt)
      .toBe(label + "测试");
  }
}

async function verifyEditorCursor(page, snapshot, file, projectId) {
  const textPath = "assets/story/content.md";
  const nodes = [{ id: "story", type: "textNode", position: { x: 120, y: 160 }, width:304, height:172, data: { label: "开场", prompt:"", mentions:[], parameters:{}, textPath } }];
  snapshot.text = JSON.stringify({ toonflowCanvas: true, nodes, edges: [], viewport: { x: 0, y: 0, zoom: 1 } });
  const canvas = { projectId, path: file.path, fileId: snapshot.fileId, revision: snapshot.revision };
  const source = { kind: "canvasText", canvas, nodeId: "story", fileId: "body", revision: "1" };
  let saved = "列车进站。";
  await page.route(url => url.pathname.endsWith("/files/read") && url.searchParams.get("path") === textPath,
    route => route.fulfill({ body: saved }));
  await page.route("**/api/workspaces/text/read", route => route.fulfill({ json: { code: 200, data: { source, text: saved } } }));
  await page.route("**/api/workspaces/text/save", route => {
    saved = route.request().postDataJSON().text;
    source.revision = String(Number(source.revision) + 1);
    return route.fulfill({ json: { code: 200, data: source } });
  });
  await page.reload();
  const body = page.getByRole("textbox", { name: "编辑文本内容" });
  // 覆盖首次打开和快速重开。直接定位到文末，在浏览器完成下一帧的聚焦处理后输入。
  for (let i = 0; i < 6; i++) {
    const expected = saved + "雨停了。";
    await page.getByRole("article").getByRole("button", { name: "编辑正文", exact: true }).click();
    if (i === 0) {
      await expect(body).toBeFocused();
      await page.keyboard.press("Control+End");
    } else {
      await body.press("Control+End");
    }
    await page.evaluate(() => new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve))));
    await page.keyboard.insertText("雨停了。");
    await expect(body).toHaveText(expected);
    await page.getByRole("button", { name: "关闭编辑器" }).click();
    await expect(body).toHaveCount(0);
    expect(saved).toBe(expected);
  }
}

async function verifyCreation(page) {
  const button = name => page.getByRole("button", { name, exact: true });
  await expect(page.getByRole("button", { name: /创作项目|目标项目/ })).toHaveCount(0);
  const [picker] = await Promise.all([page.waitForEvent("filechooser"), button("添加附件").click()]);
  await picker.setFiles({ name: "第一幕.md", mimeType: "text/markdown", buffer: Buffer.from("夜班列车") });
  await expect(page.getByText("仅本人与助手可读")).toBeVisible();
  await expect(button("分享 第一幕.md 到画布")).toHaveCount(0);
  const prompt = page.getByRole("textbox", { name: "创作描述" });
  await prompt.click();
  const box = page.locator(".home-composer-box");
  await expect(box).toHaveCSS("outline-style", "none");
  await page.keyboard.press("Tab");
  await page.keyboard.press("Shift+Tab");
  await expect(prompt).toBeFocused();
  await expect(box).toHaveCSS("outline-style", "solid");
  await expect(box).toHaveCSS("outline-width", "2px");
  const attempts = [];
  const url = "**/api/workspaces/projects";
  let release;
  const delayed = new Promise(resolve => { release = resolve; });
  await page.route(url, async route => {
    if (route.request().method() !== "POST") return route.fallback();
    attempts.push(route.request().postDataJSON());
    if (attempts.length === 1)
      return route.fulfill({ status: 503, json: { code: 503, message: "暂时不能新建项目" } });
    await delayed;
    await route.fulfill({ json: { code: 200, data: { id: 99, name: "未命名项目" } } });
  });
  await prompt.press("Control+Enter");
  await expect(page.getByRole("alert")).toContainText("暂时不能新建项目");
  expect(attempts).toEqual([{ name: "未命名项目" }]);
  await expect(prompt).toHaveValue("保留未提交的创作");
  await expect(button("开始创作")).toBeEnabled();
  await button("开始创作").click();
  await expect(button("正在创建…")).toBeDisabled();
  await prompt.press("Control+Enter");
  await button("素材库").click();
  await expect(page.getByRole("main", { name: "素材库", exact: true })).toBeVisible();
  release();
  await expect(page.getByRole("button", { name: "正在创建…", includeHidden: true })).toHaveCount(0);
  await button("首页").click();
  await expect(button("开始创作")).toBeEnabled();
  await expect(prompt).toHaveValue("保留未提交的创作");
  expect(attempts).toEqual([{ name: "未命名项目" }, { name: "未命名项目" }]);
  await button("移除附件 第一幕.md").click();
  await page.unroute(url);
}

function projectTargets(page, project) {
  const card = page.getByRole("article").filter({ hasText: project });
  return {
    空白项目: page.getByRole("button", { name: "空白项目", exact: true }),
    项目卡片: card,
    封面区域: card.locator(".project-cover"),
    项目名: card.getByText(project, { exact: true }),
    项目信息: card.locator(".project-meta"),
  };
}

export function homeTargets(page, project) {
  const button = name => page.getByRole("button", { name, exact: true });
  return {
    主导航: page.getByRole("navigation", { name: "主导航" }),
    欢迎标题: page.getByRole("heading", { level: 1 }),
    创作框: page.locator(".home-composer-box"),
    创作描述: page.getByLabel("创作描述"),
    开始创作: button("开始创作"),
    故事分镜: button("故事分镜"),
    角色设定: button("角色设定"),
    产品宣传片: button("产品宣传片"),
    最近项目: page.getByRole("heading", { name: "最近项目" }),
    查看全部: page.getByText("查看全部", { exact: true }),
    ...projectTargets(page, project),
  };
}

async function verifyTheme(browser, baseUrl, theme, width, height, captured) {
  const page = await browser.newPage(pageOptions(width, height, theme));
  const errors = [];
  page.on("pageerror", error => errors.push(error.message));
  page.setDefaultTimeout(6000);
  const user = { id: 1, username: "smoke", nickname: "林晓", role: "user", status: "active", helloCompleted: true };
  const project = { id: 42, name: "雨夜重逢", role: "owner", memberCount: 1, ownerUsername: user.username,
    ownerNickname: user.nickname, canvasCount: 1, cover: null, lastOpenedAt: "2026-06-12T10:00:00Z" };
  const canvas = JSON.stringify({ toonflowCanvas: true, nodes: [
    { id: "scene", type: "imageNode", position: { x: 365, y: 215 }, width:304, height:178, data: { mentions:[], parameters:{}, label: "车站外景", prompt: "雨夜，末班车驶离。" } },
  ], edges: [], viewport: { x: 0, y: 0, zoom: 1 } });
  const file = { name: "第一幕.json", path: "第一幕.json", id: "scene1", type: "file", kind: "canvas", revision: "1", sizeBytes: Buffer.byteLength(canvas) };
  const endpoints = {
    "/api/auth/me": user,
    "/api/settings/personalization/get": { content: "示例", revision: "1" },
    "/api/settings/get": { ui: { theme }, providers: [{ id: "studio", label: "工作室", enabled: true, models: [{ id: "gpt-4", label: "剧本模型" }] }] },
    "/api/workspaces/projects": [project, ...["海风", "灯塔日记", "末班车", "夏日剪辑"].map((name, i) => ({
      ...project, id: project.id + i + 1, name, lastOpenedAt: null,
    }))],
    "/api/workspaces/check": { projectId: project.id },
    "/api/workspaces/files/list": { entries: [file], empty: false },
    "/api/workspaces/files/read": { fileId: file.id, text: canvas, revision: file.revision, encoding: "utf-8" },
    "/api/agent/list": [],
    "/api/ai/media/models": [],
    "/api/asset-library/my-uploads": { items: [], page: 0, size: 36, total: 0 },
    "/api/ai/media/plans": [],
    "/api/asset-library/generation-history": {
      items: [{
        id: "smoke-composed-1",
        version: 1,
        projectId: project.id,
        projectName: project.name,
        creator: user.nickname,
        assistant: false,
        generatedAt: "2026-06-12T10:30:00Z",
        exportedAt: "2026-06-12T10:30:00Z",
        displayName: "第一幕 · 成片",
        mediaType: "video",
        mimeType: "video/mp4",
        durationMs: 60000,
        width: 1920,
        height: 1080,
        fps: 24,
        format: "mp4",
        hasThumbnail: false,
        origin: "composed",
      }],
      page: 0,
      size: 36,
      total: 1,
    },
    "/api/asset-library/generation-history/smoke-composed-1": {
      id: "smoke-composed-1",
      version: 1,
      projectId: project.id,
      projectName: project.name,
      creator: user.nickname,
      assistant: false,
      generatedAt: "2026-06-12T10:30:00Z",
      exportedAt: "2026-06-12T10:30:00Z",
      displayName: "第一幕 · 成片",
      mediaType: "video",
      mimeType: "video/mp4",
      durationMs: 60000,
      width: 1920,
      height: 1080,
      fps: 24,
      format: "mp4",
      sizeBytes: 1048576,
      hasThumbnail: false,
      origin: "composed",
      originalPrompt: null,
      modelLabel: null,
      parameters: {},
      mentions: null,
      references: [],
      canRestore: false,
      canDelete: true,
      canvasPath: file.path,
      canvasFileId: file.id,
      exportedNodeId: "scene",
      canLocateOnCanvas: true,
      canOpenEditor: false,
    },
    "/api/asset-library/saved": { items: [], page: 0, size: 36, total: 0 },
    "/api/asset-library/folders": { items: [] },
  };
  await page.route("**/api/**", async route => {
    const url = new URL(route.request().url());
    if (url.pathname === "/api/settings/personalization/save") {
      const { content, revision } = route.request().postDataJSON();
      return route.fulfill({ json: { code: 200, data: { content, revision: String(Number(revision) + 1) } } });
    }
    if (url.pathname === "/api/workspaces/files/write" && route.request().method() === "PUT") {
      const snapshot = endpoints["/api/workspaces/files/read"];
      const params = url.searchParams;
      if (params.get("projectId") !== String(project.id) || params.get("path") !== file.path ||
          params.get("expectedRevision") !== snapshot.revision || params.get("expectedFileId") !== snapshot.fileId) {
        errors.push("定位时写入的画布身份或版本不符");
        return route.abort();
      }
      snapshot.text = route.request().postData();
      snapshot.revision = file.revision = String(Number(file.revision) + 1);
      return route.fulfill({ json: { code: 200, data: { revision: snapshot.revision } } });
    }
    if (url.pathname.startsWith("/api/asset-library/assets/smoke-composed-1/")) {
      return route.fulfill({ status: 200, contentType: "video/mp4", body: Buffer.alloc(0) });
    }
    if (!Object.hasOwn(endpoints, url.pathname) || route.request().method() !== "GET") {
      errors.push(route.request().method() + " " + url.pathname);
      console.error("未覆盖接口", errors.at(-1));
      return route.abort();
    }
    if (url.pathname.endsWith("/read") && !url.searchParams.has("snapshot")) {
      return route.fulfill({ contentType: "application/octet-stream", body: endpoints[url.pathname].text });
    }
    await route.fulfill({ json: { code: 200, data: endpoints[url.pathname] } });
  });
  const button = name => page.getByRole("button", { name, exact: true });
  async function capture(name, targets) {
    await expect(page.locator("html")).toHaveAttribute("data-theme", theme);
    expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBeLessThanOrEqual(width);
    const id = name + "-" + theme + "-" + width;
    const measurements = await takeSnapshot(page, path.join(outDir, id), theme, targets);
    for (const [key, value] of Object.entries(measurements)) {
      if (!value) console.warn(id, "未采集到关键控件", key);
    }
    expect(errors).toEqual([]);
    captured.add(id);
  }
  try {
    await page.goto(baseUrl + "/#/home");
    const settings = button("设置");
    const account = button("账号菜单");
    const signOut = page.getByRole("menuitem", { name: "退出登录", exact: true });
    await expect(account).toBeInViewport({ ratio: 1 });
    await expect(button("退出登录")).toHaveCount(0);
    await expect(page.getByLabel("创作描述")).toBeInViewport({ratio: 1});
    await expect(settings).toHaveCSS("transition-duration", "0s");
    const model = button("选择文本模型").locator("img");
    await expect(model).toBeVisible();
    await expect.poll(() => model.evaluate(image => image.naturalWidth)).toBeGreaterThan(0);
    const recent = page.getByRole("link", { name: "打开项目 雨夜重逢" });
    await expect(recent).toContainText("1 个画布");
    await expect.poll(() => recent.getByTitle("默认封面").evaluate(img => img.naturalWidth)).toBeGreaterThan(0);
    await capture("home", homeTargets(page, project.name));
    const prompt = page.getByRole("textbox", { name: "创作描述" });
    await prompt.fill("保留未提交的创作");
    await page.getByRole("link", { name: "查看全部" }).click();
    const title = page.getByRole("heading", { name: "全部项目" });
    await expect(title).toBeVisible();
    await expect(prompt).toHaveCount(0);
    const filter = page.getByRole("textbox", { name: "搜索项目" });
    const cards = projectTargets(page, project.name);
    const owner = cards.项目卡片.getByText("所有者 · " + project.ownerNickname, { exact: true });
    await page.mouse.move(1, 1);
    await expect(recent).toContainText("1 个画布");
    await expect(owner).toHaveCSS("opacity", "0");
    const positions = await page.getByRole("article").evaluateAll(nodes => nodes.map(node => node.getBoundingClientRect().y));
    const start = await cards.空白项目.boundingBox();
    expect(positions).toHaveLength(5);
    expect(positions.filter(y => y === start.y).length + 1).toBe(width === 1280 ? 4 : 5);
    await capture("projects", { 标题: title, 搜索: filter, ...cards });
    await cards.项目卡片.hover();
    await expect(owner).toHaveCSS("opacity", "1");
    await page.mouse.move(1, 1);
    await cards.空白项目.focus();
    await page.keyboard.press("Tab");
    await expect(recent).toBeFocused();
    await expect(cards.项目卡片).toHaveCSS("outline-style", "solid");
    await expect(cards.项目卡片).toHaveCSS("outline-width", "2px");
    await expect(owner).toHaveCSS("opacity", "1");
    await filter.fill("  重逢 ");
    await expect(recent).toBeVisible();
    await filter.fill("不存在");
    await expect(recent).toHaveCount(0);
    await expect(page.getByText("未找到匹配的项目")).toBeVisible();
    await filter.press("Escape");
    await expect(filter).toHaveValue("");
    await expect(recent).toBeVisible();
    await button("首页").click();
    await expect(prompt).toHaveValue("保留未提交的创作");
    await button("故事分镜").click();
    await expect(prompt).toBeFocused();
    await expect(prompt).toHaveValue(/^保留未提交的创作\n.*海边黄昏重逢.*6 个连贯分镜/);
    await prompt.fill("保留未提交的创作");
    if (width === 1280) await verifyCreation(page);
    await button("素材库").click();
    const homeLibrary = page.getByRole("main", { name: "素材库", exact: true });
    await expect(homeLibrary).toBeVisible();
    await expect(button("素材库")).toHaveAttribute("aria-current", "page");
    await expect(page.getByRole("dialog")).toHaveCount(0);
    await expect(button("生成历史")).toHaveAttribute("aria-pressed", "true");
    await expect(homeLibrary.getByLabel("来源：合成")).toHaveCount(1);
    const search = homeLibrary.getByLabel("搜索素材名称");
    await capture("home-library", { 素材库: homeLibrary.getByRole("heading", { name: "素材库" }), 生成历史: button("生成历史"), 搜索: search });
    await button("查看 第一幕 · 成片").click();
    await expect(page.getByRole("dialog")).toHaveCount(1);
    await page.keyboard.press("Escape");
    await expect(page.getByRole("dialog")).toHaveCount(0);
    await expect(homeLibrary).toBeVisible();
    const request = page.waitForRequest(r => new URL(r.url()).searchParams.get("q") === "成片");
    await search.fill("成片");
    await request;
    await button("我上传的").click();
    await expect(homeLibrary.getByText("还没有上传记录")).toBeVisible();
    await account.click();
    await expect(signOut).toBeInViewport({ ratio: 1 });
    await page.getByRole("menuitem", { name: "我保存的", exact: true }).click();
    await expect(homeLibrary.getByText("还没有个人素材")).toBeVisible();
    await expect(page.getByRole("dialog")).toHaveCount(0);
    await button("首页").click();
    await expect(page.getByLabel("创作描述")).toHaveValue("保留未提交的创作");
    if (width === 1280) {
      await page.goBack();
      await expect(homeLibrary).toBeVisible();
      await expect(button("我保存的")).toHaveAttribute("aria-pressed", "true");
      await button("收起导航").click();
      await expect(button("素材库")).toHaveAttribute("aria-current", "page");
      await expect(search).toBeInViewport({ ratio: 1 });
      await expect(button("退出登录")).toHaveCount(0);
      await account.press("Enter");
      await expect(signOut).toBeInViewport({ ratio: 1 });
      await page.keyboard.press("Escape");
      await expect(account).toBeFocused();
      await button("展开导航").click();
      await page.goForward();
      await expect(page.getByLabel("创作描述")).toHaveValue("保留未提交的创作");
    }
    await settings.focus();
    await page.keyboard.press("Enter");
    const preferences = page.getByRole("dialog", { name: "设置", exact: true });
    const categories = preferences.getByRole("navigation", { name: "设置分类" });
    const themeGroup = preferences.getByRole("radiogroup", { name: "界面主题" });
    await expect(preferences).toBeInViewport({ ratio: 1 });
    expect(await preferences.boundingBox()).toEqual({ x: (width - 980) / 2, y: (height - 680) / 2, width: 980, height: 680 });
    await expect(themeGroup.getByRole("radio", { name: theme === "dark" ? "深色" : "浅色" })).toBeChecked();
    await expect(button("系统管理")).toHaveCount(0);
    await capture("settings", { 设置: preferences, 分类: categories, 外观: button("外观"), 主题: themeGroup, 关闭: button("关闭设置") });
    await button("界面偏好").click();
    await expect(preferences.getByRole("switch", { name: "高亮直接连线" })).toBeChecked();
    await expect(button("个性化")).toHaveCount(0);
    await expect(preferences.getByLabel("助手主动搜索范围")).toHaveCount(0);
    await button("个人记忆").click();
    const memory = preferences.getByLabel("个人记忆内容");
    const instructions = preferences.getByLabel("AGENTS.md 行为准则内容");
    await expect(memory).toHaveValue("示例");
    await memory.fill("按镜头编号整理");
    await instructions.fill("先确认人物关系");
    await button("外观").click();
    await expect(memory).toBeHidden();
    await button("个人记忆").click();
    await expect(memory).toHaveValue("按镜头编号整理");
    await expect(instructions).toHaveValue("先确认人物关系");
    await button("保存个人记忆").click();
    await expect(preferences.getByText("个人记忆已保存")).toBeVisible();
    await expect(memory).toBeFocused();
    const warning = page.waitForEvent("dialog");
    page.once("dialog", prompt => prompt.dismiss());
    await page.keyboard.press("Escape");
    expect((await warning).message()).toContain("未保存");
    await expect(memory).toHaveValue("按镜头编号整理");
    await instructions.fill("示例");
    await button("使用帮助").click();
    await expect(page.getByRole("heading", { level: 1, name: "TakeOne 使用手册" })).toBeVisible();
    await capture("help", { 手册标题: page.getByRole("heading", { level: 1, name: "TakeOne 使用手册" }) });
    await page.keyboard.press("Escape");
    await expect(settings).toBeFocused();
    await settings.click();
    await expect(themeGroup).toBeVisible();
    await button("关闭设置").click();
    await page.getByRole("link", { name: "打开项目 雨夜重逢" }).click();
    const viewport = page.locator(".react-flow__viewport");
    await expect(viewport.locator(".react-flow__node")).toHaveCount(1);
    await settings.click();
    await expect(themeGroup).toBeVisible();
    await expect(preferences).toBeInViewport({ ratio: 1 });
    await page.keyboard.press("Escape");
    await expect(settings).toBeFocused();
    await expect(button("快速打开")).toHaveCount(0);
    await button("更多操作").click();
    await expect(page.getByRole("menuitem", { name: "复制画布", exact: true })).toBeVisible();
    await expect(page.getByRole("menuitem", { name: "自动整理画布", exact: true })).toBeVisible();
    await expect(page.getByRole("menuitem", { name: /查看项目文件|查看空白画布|我保存的/ })).toHaveCount(0);
    await page.keyboard.press("Escape");
    await button("账号菜单").click();
    await page.getByRole("menuitem", { name: "我保存的", exact: true }).click();
    const savedLibrary = page.getByRole("dialog", { name: "素材库", exact: true });
    await expect(savedLibrary).toBeVisible();
    await expect(savedLibrary.getByRole("button", { name: "我保存的", exact: true })).toHaveAttribute("aria-pressed", "true");
    await page.keyboard.press("Escape");
    await expect(savedLibrary).toHaveCount(0);
    await capture("workspace", { 画布管理: button("画布管理"), 打开助手: button("打开助手"), 素材库: page.getByRole("complementary", { name: "节点工具" }).getByRole("button", { name: "素材库", exact: true }) });
    await expect(button("快速搜索")).toBeVisible();
    await page.keyboard.press("Control+p");
    const query = page.getByRole("textbox", { name: "搜索画布节点" });
    await query.fill("车站");
    await expect(page.getByRole("dialog", { name: "快速定位画布节点" })).toContainText("车站外景");
    await page.keyboard.press("Escape");
    await button("抓手平移").click();
    await expect(button("抓手平移")).toHaveAttribute("aria-pressed", "true");
    await button("选择工具").click();
    await button("小地图").click();
    await expect(page.locator(".react-flow__minimap")).toBeVisible();
    await button("小地图").click();
    await button("画布管理").click();
    await button("打开助手").click();
    const manager = page.getByRole("complementary", {name: "画布管理"});
    const assistant = page.getByRole("complementary", {name: "AI 对话"});
    await expect(assistant.getByRole("button", { name: "本次选材" })).toHaveCount(0);
    await expect(button("切换审批模式")).toHaveCount(0);
    for (const panel of [manager, assistant]) await expect(panel).toBeInViewport({ratio: 1});
    await expect(button("发送消息")).toBeVisible();
    await expect(button("发送消息")).toBeVisible();
    await expect(page.getByRole("region", { name: "自主任务" })).toHaveCount(0);
    await button("定位 车站外景").click();
    await expect(viewport.locator(".react-flow__node")).toBeInViewport({ratio: 1});
    await expect(page.getByText("已保存", {exact: true})).toBeVisible();
    const left = await manager.boundingBox(), right = await assistant.boundingBox();
    expect(left.x + left.width).toBeLessThan(right.x);
    expect(right.x + right.width).toBe(width);
    await capture("panels", { 画布管理: manager, 助手: assistant, 发送消息: button("发送消息") });
    const geometry = () => viewport.evaluate(el => [el.style.transform, el.clientWidth, el.clientHeight]);
    const before = await geometry();
    const trigger = page.getByRole("complementary", { name: "节点工具" }).getByRole("button", { name: "素材库", exact: true });
    await trigger.click();
    const library = page.getByRole("dialog", { name: "素材库", exact: true });
    await expect(library).toBeInViewport({ratio: 1});
    const box = await library.boundingBox();
    expect(Math.abs(box.x * 2 + box.width - width)).toBeLessThan(3);
    expect(Math.abs(box.y * 2 + box.height - height)).toBeLessThan(3);
    await expect(library.getByRole("button", { name: "生成历史", exact: true })).toHaveAttribute("aria-pressed", "true");
    await expect(library.getByLabel("来源：合成")).toHaveCount(1);
    await capture("library", { 素材库: library, 生成历史: library.getByRole("button", { name: "生成历史", exact: true }) });
    await library.getByRole("button", { name: "我上传的", exact: true }).click();
    await page.keyboard.press("Escape");
    await expect(library).toHaveCount(0);
    await trigger.click();
    await expect(library.getByRole("button", { name: "我上传的", exact: true })).toHaveAttribute("aria-pressed", "true");
    await page.keyboard.press("Escape");
    await expect(library).toHaveCount(0);
    await expect(trigger).toBeFocused();
    expect(await geometry()).toEqual(before);
    if (width === 1280) {
      const snapshot = endpoints["/api/workspaces/files/read"];
      await verifyVideoSwitch(page, snapshot);
      await verifyPromptBars(page, snapshot);
      await verifyEditorCursor(page, snapshot, file, project.id);
      snapshot.text = JSON.stringify({ toonflowCanvas: true, nodes: [], edges: [], viewport: {x:0, y:0, zoom:1} });
      await page.reload();
      for (const kind of ["文本", "图片", "音频", "视频", "文本"]) await button("添加" + kind + "节点").click();
      const nodes = page.locator(".react-flow__node");
      await expect(nodes).toHaveCount(5);
      await expect(page.getByText("已保存", { exact: true })).toBeVisible();
      expect(await nodes.evaluateAll(elements => {
        const boxes = elements.map(el => el.getBoundingClientRect());
        return boxes.every((a, i) => boxes.slice(i + 1).every(b =>
          a.right <= b.left || b.right <= a.left || a.bottom <= b.top || b.bottom <= a.top));
      })).toBe(true);
    }
    expect(errors).toEqual([]);
  } finally {
    await page.close();
  }
}

async function main() {
  if (!fs.existsSync(path.join(buildDir, "index.html"))) {
    console.error("找不到 build/web/index.html，请先运行 bun run build。");
    process.exit(1);
  }
  fs.mkdirSync(outDir, { recursive: true });
  const { server, baseUrl } = await startStaticServer();
  const browser = await launchBrowser();
  const captured = new Set();
  try {
    for (const theme of ["dark", "light"]) {
      for (const [width, height] of [[1280, 720], [1600, 960], [2560, 1440]])
        await verifyTheme(browser, baseUrl, theme, width, height, captured);
      console.log(`✓ [${theme}] 首页、全部项目、页内素材库、设置、帮助、画布、管理与助手、画布素材库居中、焦点与视角恢复、视频切换及正文光标断言通过`);
    }
    console.log(`\n视觉冒烟截图已输出至 ${path.relative(rootDir, outDir)}`);
    const results = verifyBaselines(path.join(rootDir, "docs/design/baselines"), outDir,
      path.join(rootDir, ".tmp/design-fidelity/approved"), captured);
    console.log("本次采集", captured.size, "个场景，", results.length ?
      "已定稿视觉基准通过 " + results.length + " 项" : "尚无已定稿视觉基准，未执行定稿比对");
  } finally {
    await browser.close();
    server.close();
  }
}

if (process.argv[1] && pathToFileURL(process.argv[1]).href === import.meta.url) main().catch((err) => {
  console.error(err);
  process.exit(1);
});
