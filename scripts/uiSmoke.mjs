import fs from "node:fs";
import http from "node:http";
import path from "node:path";
import { fileURLToPath } from "node:url";
import { chromium, expect } from "@playwright/test";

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

function startStaticServer() {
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
    data: { label, origin: "composed", outputs: { video: { dataType: "VIDEO", value: {
      url: "assets/canvas-media/film" + index, mimeType: "video/mp4", durationMs: 2000,
    } } } },
  }));
  snapshot.text = JSON.stringify({ toonflowCanvas: true, nodes, edges: [], viewport: { x: 0, y: 0, zoom: 1 } });
  await page.route(url => url.pathname.endsWith("/files/read") && url.searchParams.get("path")?.startsWith("assets/canvas-media/"),
    route => route.fulfill({ contentType: "video/mp4", body: Buffer.alloc(0) }));
  await page.reload();
  const prompt = title => page.getByRole("region", { name: title + " 视频提示词面板", exact: true })
    .getByRole("textbox", { name: "视频提示词", exact: true });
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

async function verifyEditorCursor(page, snapshot, file, projectId) {
  const textPath = "assets/story/content.md";
  const nodes = [{ id: "story", type: "textNode", position: { x: 120, y: 160 }, data: { label: "开场", textPath } }];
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
    await page.getByRole("button", { name: "编辑正文", exact: true }).click();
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

async function verifyTheme(browser, baseUrl, theme, width) {
  const height = width === 1280 ? 720 : 960;
  const page = await browser.newPage({viewport: {width, height}, reducedMotion: "reduce"});
  const errors = [];
  page.on("pageerror", error => errors.push(error.message));
  page.setDefaultTimeout(6000);
  const user = { id: 1, username: "smoke", nickname: "林晓", role: "user", status: "active", helloCompleted: true };
  const project = { id: 42, name: "雨夜重逢", role: "owner", memberCount: 1, ownerUsername: user.username,
    ownerNickname: user.nickname, lastOpenedAt: "2026-06-12T10:00:00Z" };
  const canvas = JSON.stringify({ toonflowCanvas: true, nodes: [
    { id: "scene", type: "imageGenerationNode", position: { x: 365, y: 215 }, data: { label: "车站外景", prompt: "雨夜，末班车驶离。" } },
  ], edges: [], viewport: { x: 0, y: 0, zoom: 1 } });
  const file = { name: "第一幕.json", path: "第一幕.json", id: "scene1", type: "file", kind: "canvas", revision: "1", sizeBytes: Buffer.byteLength(canvas) };
  const endpoints = {
    "/api/auth/me": user,
    "/api/settings/get": { ui: { theme }, providers: [{ id: "studio", label: "工作室", enabled: true, models: [{ id: "gpt-4", label: "剧本模型" }] }] },
    "/api/workspaces/projects": [project],
    "/api/workspaces/check": { projectId: project.id },
    "/api/workspaces/files/list": { entries: [file], empty: false },
    "/api/workspaces/files/read": { fileId: file.id, text: canvas, revision: file.revision, encoding: "utf-8" },
    "/api/agent/list": [],
    "/api/ai/media/models": [],
    "/api/asset-library/my-uploads": { items: [], page: 0, size: 36, total: 0 },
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
    "/api/asset-library/subjects": { items: [], page: 0, size: 36, total: 0 },
  };
  await page.route("**/api/**", async route => {
    const url = new URL(route.request().url());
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
  async function capture(name) {
    await expect(page.locator("html")).toHaveAttribute("data-theme", theme);
    expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBeLessThanOrEqual(width);
    await page.screenshot({ path: path.join(outDir, name + "-" + theme + "-" + width + ".png") });
    expect(errors).toEqual([]);
  }
  try {
    await page.goto(baseUrl + "/#/home");
    const settings = button("设置");
    await expect(page.getByLabel("创作描述")).toBeInViewport({ratio: 1});
    await expect(settings).toHaveCSS("transition-duration", "0s");
    const model = button("选择文本模型").locator("img");
    await expect(model).toBeVisible();
    await expect.poll(() => model.evaluate(image => image.naturalWidth)).toBeGreaterThan(0);
    await capture("home");
    await settings.focus();
    await page.keyboard.press("Enter");
    await button("使用帮助").click();
    await expect(page.getByRole("heading", { level: 1, name: "TakeOne 使用手册" })).toBeVisible();
    await capture("help");
    await page.keyboard.press("Escape");
    await expect(settings).toBeFocused();
    await page.getByRole("link", { name: "打开项目 雨夜重逢" }).click();
    const viewport = page.locator(".react-flow__viewport");
    await expect(viewport.locator(".react-flow__node")).toHaveCount(1);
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
    await capture("workspace");
    await button("画布管理").click();
    await button("打开助手").click();
    const manager = page.getByRole("complementary", {name: "画布管理"});
    const assistant = page.getByRole("complementary", {name: "AI 对话"});
    for (const panel of [manager, assistant]) await expect(panel).toBeInViewport({ratio: 1});
    await expect(button("发送消息")).toBeVisible();
    await expect(button("切换审批模式")).toContainText("需审批");
    await expect(page.getByRole("region", { name: "自主任务" })).toHaveCount(0);
    await button("定位 车站外景").click();
    await expect(viewport.locator(".react-flow__node")).toBeInViewport({ratio: 1});
    await expect(page.getByText("已保存", {exact: true})).toBeVisible();
    const left = await manager.boundingBox(), right = await assistant.boundingBox();
    expect(left.x + left.width).toBeLessThan(right.x);
    expect(right.x + right.width).toBe(width);
    await capture("panels");
    const geometry = () => viewport.evaluate(el => [el.style.transform, el.clientWidth, el.clientHeight]);
    const before = await geometry();
    const trigger = button("素材库");
    await trigger.click();
    const library = page.getByRole("dialog", { name: "素材库", exact: true });
    await expect(library).toBeInViewport({ratio: 1});
    const box = await library.boundingBox();
    expect(Math.abs(box.x * 2 + box.width - width)).toBeLessThan(3);
    expect(Math.abs(box.y * 2 + box.height - height)).toBeLessThan(3);
    await library.getByRole("button", { name: "生成历史", exact: true }).click();
    await expect(library.getByLabel("来源：合成")).toHaveCount(1);
    await capture("library");
    await page.keyboard.press("Escape");
    await expect(library).toHaveCount(0);
    await expect(trigger).toBeFocused();
    expect(await geometry()).toEqual(before);
    if (width === 1280) {
      const snapshot = endpoints["/api/workspaces/files/read"];
      await verifyVideoSwitch(page, snapshot);
      await verifyEditorCursor(page, snapshot, file, project.id);
    }
    expect(errors).toEqual([]);
  } finally {
    await page.close();
  }
}

async function launchBrowser() {
  const args = ["--disable-gpu"];
  for (const options of [{ headless: true, args }, { headless: true, channel: "msedge", args }, { headless: true, channel: "chrome", args }]) {
    try {
      return await chromium.launch(options);
    } catch {
      // Try next installed browser channel
    }
  }
  throw new Error("未找到可用的 Chromium / Edge / Chrome 浏览器，请运行 npx playwright install chromium。");
}

async function main() {
  if (!fs.existsSync(path.join(buildDir, "index.html"))) {
    console.error("找不到 build/web/index.html，请先运行 bun run build。");
    process.exit(1);
  }
  fs.mkdirSync(outDir, { recursive: true });
  const { server, baseUrl } = await startStaticServer();
  const browser = await launchBrowser();
  try {
    for (const theme of ["dark", "light"]) {
      for (const width of [1280, 1600, 2560]) await verifyTheme(browser, baseUrl, theme, width);
      console.log(`✓ [${theme}] 首页、帮助、画布、管理与助手、素材库居中、焦点与视角恢复、视频切换及正文光标断言通过`);
    }
    console.log(`\n视觉冒烟截图已输出至 ${path.relative(rootDir, outDir)}`);
  } finally {
    await browser.close();
    server.close();
  }
}

main().catch((err) => {
  console.error(err);
  process.exit(1);
});
