import fs from "node:fs";
import http from "node:http";
import path from "node:path";
import { fileURLToPath } from "node:url";
import { chromium } from "@playwright/test";
import {
  assertCondition,
  verifyAgentMotion,
  verifyProjectLayoutMotion,
  verifySidebarMotion,
  verifyViewSwitchMotion,
} from "./uiSmokeMotion.mjs";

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
      if (!filePath.startsWith(buildDir) || !fs.existsSync(filePath) || fs.statSync(filePath).isDirectory()) {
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

function createMockCanvas() {
  return JSON.stringify({
    toonflowCanvas: true,
    version: 1,
    viewport: { x: 180, y: 120, zoom: 1 },
    nodes: [
      {
        id: "node-video-1",
        type: "videoGenerationNode",
        position: { x: 240, y: 80 },
        data: {
          label: "视频生成",
          model: JSON.stringify(["local-comfy", "h3-t2v"]),
          prompt: "雨夜旧码头，电影感冷蓝柔光，湿润地面倒影",
          promptModel: [[{ type: "Write", text: "雨夜旧码头，电影感冷蓝柔光，湿润地面倒影" }]],
          ratio: "9:16",
          resolution: "352p",
          duration: 5,
          mode: JSON.stringify("text"),
          generateAudio: true,
        },
      },
      {
        id: "node-image-1",
        type: "imageGenerationNode",
        position: { x: -80, y: 80 },
        data: {
          label: "图片生成",
          model: JSON.stringify(["local-comfy", "qwen-t2i"]),
          prompt: "",
          promptModel: [],
          ratio: "16:9",
          size: "1K",
        },
      },
    ],
    edges: [],
  });
}

function createMockState(theme) {
  const project = {
    id: 1,
    name: "冒烟演示项目",
    directory: "/mock/projects/smoke-demo",
    role: "owner",
    ownerId: 1,
    ownerUserId: 1,
    ownerUsername: "smoke",
    ownerNickname: "TakeOne 创作者",
    ownerName: "SmokeUser",
    memberCount: 1,
    updatedAt: "2026-12-20T12:00:00Z",
    createdAt: "2026-12-20T10:00:00Z",
  };
  const canvasJson = createMockCanvas();
  const sampleMd = "# 第一集分镜脚本\n\n雨夜码头，霓虹倒影在湿润石板路上缓缓拉近。\n";

  return {
    theme,
    user: {
      id: 1,
      username: "smoke",
      nickname: "TakeOne 创作者",
      role: "admin",
      status: "active",
      helloCompleted: true,
      createdAt: "2026-12-01T00:00:00Z",
    },
    project,
    settings: {
      ui: { theme, primaryColor: "#0a84ff", fontScale: 100, radius: 10 },
      general: {},
      personalization: { memoryEnabled: true },
    },
    files: {
      "main.json": canvasJson,
      "script.md": sampleMd,
    },
    mediaModels: [
      {
        providerId: "local-comfy",
        providerLabel: "本地 ComfyUI",
        modelId: "h3-t2v",
        label: "H3 文生视频",
        type: "video",
        mode: ["text"],
        durationResolutionMap: [{ duration: [5, 10], resolution: ["352p", "720p"] }],
        supportedRatios: ["9:16", "16:9", "1:1"],
        audio: "optional",
        supportsPrice: false,
      },
      {
        providerId: "local-comfy",
        providerLabel: "本地 ComfyUI",
        modelId: "qwen-t2i",
        label: "Qwen 文生图",
        type: "image",
        imageSizes: ["1K", "2K"],
        imageRatios: ["16:9", "9:16", "1:1"],
        supportsPrice: false,
      },
    ],
  };
}

async function attachApiMocks(page, state) {
  await page.route("**/api/**", async (route) => {
    const req = route.request();
    const url = new URL(req.url());
    const p = url.pathname;
    const ok = (data) => route.fulfill({ status: 200, contentType: "application/json", body: JSON.stringify({ code: 200, data }) });

    if (p === "/api/auth/me") return ok(state.user);
    if (p === "/api/auth/bootstrap") return ok({ hasUsers: true, allowRegistration: false });
    if (p === "/api/settings/get") return ok(state.settings);
    if (p === "/api/settings/save") return ok(state.settings);
    if (p === "/api/workspaces/projects") {
      const now = Date.now();
      return ok([
        { ...state.project, lastOpenedAt: now },
        { ...state.project, id: 2, name: "历史项目二", directory: "smoke-project-2", lastOpenedAt: now - 1000 },
        { ...state.project, id: 3, name: "历史项目三", directory: "smoke-project-3", ownerUserId: 2, ownerUsername: "collaborator", ownerNickname: "协作者", lastOpenedAt: now - 2000 },
        { ...state.project, id: 4, name: "历史项目四", directory: "smoke-project-4", ownerUserId: 2, ownerUsername: "collaborator", ownerNickname: "协作者", lastOpenedAt: now - 3000 },
        { ...state.project, id: 5, name: "历史项目五", directory: "smoke-project-5", ownerUserId: 3, ownerUsername: "reviewer", ownerNickname: "评审者", lastOpenedAt: now - 4000 },
      ]);
    }
    if (p === "/api/workspaces/check") return ok({ directory: state.project.directory, projectId: state.project.id, role: "owner" });
    if (p === "/api/workspaces/files/list") {
      const sub = url.searchParams.get("path") || "";
      const entries = sub
        ? []
        : [
            { name: "main.json", path: "main.json", type: "file" },
            { name: "script.md", path: "script.md", type: "file" },
          ];
      return ok({ directory: state.project.directory, empty: entries.length === 0, entries });
    }
    if (p === "/api/workspaces/files/read") {
      const file = url.searchParams.get("path") || "";
      const content = state.files[file];
      if (content !== undefined) {
        if (url.searchParams.get("snapshot") === "true") {
          return ok({ text: content, revision: "smoke-rev-1", encoding: "utf-8" });
        }
        return route.fulfill({
          status: 200,
          contentType: file.endsWith(".json") ? "application/json; charset=utf-8" : "text/plain; charset=utf-8",
          headers: { ETag: '"smoke-rev-1"', "X-Toonflow-Revision": "smoke-rev-1" },
          body: content,
        });
      }
      return route.fulfill({ status: 404, contentType: "application/json", body: JSON.stringify({ code: 404, message: "not found" }) });
    }
    if (p === "/api/workspaces/files/stat") return ok({ exists: true, type: "file", size: 256, revision: "smoke-rev-1" });
    if (p === "/api/workspaces/files/write" || p === "/api/workspaces/files/mkdir") return ok({ revision: "smoke-rev-1" });
    if (p.includes("/api/ai/media") && p.includes("model")) return ok(state.mediaModels);
    if (p === "/api/ai/models" || p === "/api/ai/language/models") return ok([]);
    if (p.startsWith("/api/agent") || p.startsWith("/api/conversations")) return ok([]);
    if (p.startsWith("/api/assets")) return ok({ items: [], total: 0 });
    if (p.startsWith("/api/skills") || p.startsWith("/api/plugins")) return ok([]);
    if (p.startsWith("/api/admin/settings")) return ok({ allowRegistration: false });
    if (p.startsWith("/api/admin/users")) return ok({ items: [state.user], total: 1 });
    return ok([]);
  });
}

async function verifyTheme(browser, baseUrl, theme) {
  const context = await browser.newContext({ viewport: { width: 1440, height: 900 } });
  const page = await context.newPage();
  const state = createMockState(theme);
  const pageErrors = [];
  page.on("pageerror", (err) => pageErrors.push(err.message));

  await attachApiMocks(page, state);

  // 1. Verify /home
  await page.goto(`${baseUrl}/#/home`, { waitUntil: "networkidle" });
  await page.waitForSelector(".home .homeSidebar", { timeout: 10000 });
  await page.waitForTimeout(350);
  const homeOverflow = await page.evaluate(() => document.documentElement.scrollWidth - window.innerWidth);
  assertCondition(homeOverflow <= 2, `[${theme}] /home 出现横向溢出 (${homeOverflow}px)`);
  const recentCardCount = await page.locator(".recentGrid .projectCard").count();
  assertCondition(recentCardCount === 3, `[${theme}] /home 最近项目应仅显示 3 个，实际为 ${recentCardCount}`);
  await page.screenshot({ path: path.join(outDir, `home-${theme}.png`) });

  // 1a. Home motion checks: sidebar, view switch, project grid/list/filter & segmented control
  await verifySidebarMotion(page, theme);
  await verifyViewSwitchMotion(page, theme);
  await verifyProjectLayoutMotion(page, theme);

  // 2. Enter /workspace via project card click
  const projectCard = page.getByText("冒烟演示项目").first();
  await projectCard.click();
  await page.waitForSelector(".vue-flow__pane", { timeout: 15000 });
  await page.waitForTimeout(500);

  // 2a. Topbar switcher centered
  const topbarBox = await page.locator(".workspaceTopbar").boundingBox();
  const switcherBox = await page.locator(".panelSwitcherSlot").boundingBox();
  assertCondition(topbarBox && switcherBox, `[${theme}] 找不到工作台顶栏或切换胶囊`);
  const topbarCenter = topbarBox.x + topbarBox.width / 2;
  const switcherCenter = switcherBox.x + switcherBox.width / 2;
  const centerDelta = Math.abs(topbarCenter - switcherCenter);
  assertCondition(centerDelta <= 4, `[${theme}] 顶栏「画布/文档」未居中，偏差 ${centerDelta.toFixed(1)}px`);

  // 2b. Zero-gap desktop shell geometry
  const railBox = await page.locator('nav[aria-label="工作区导航"], [role="navigation"][aria-label="工作区导航"]').boundingBox();
  const paneBox = await page.locator(".vue-flow__pane").boundingBox();
  const agentBox = await page.locator('aside[aria-label="AI 对话"]').boundingBox();
  assertCondition(railBox && paneBox && agentBox, `[${theme}] 找不到工作台三栏区域`);
  const leftGap = Math.abs(paneBox.x - (railBox.x + railBox.width));
  const rightGap = Math.abs(agentBox.x - (paneBox.x + paneBox.width));
  assertCondition(leftGap <= 2, `[${theme}] 左导航栏与画布存在缝隙 (${leftGap.toFixed(1)}px)`);
  assertCondition(rightGap <= 2, `[${theme}] 画布与右侧 Agent 存在缝隙 (${rightGap.toFixed(1)}px)`);

  // 2c. Select video generation node & verify promptCard layout
  const videoNode = page.locator(".vue-flow__node-videoGenerationNode").first();
  await videoNode.click();
  await page.waitForSelector(".promptCard .modelPickerTrigger", { timeout: 8000 });
  await page.waitForTimeout(300);

  const modelTrigger = page.locator(".promptCard .modelPickerTrigger");
  const hasPopup = await modelTrigger.getAttribute("aria-haspopup");
  assertCondition(hasPopup === "listbox", `[${theme}] modelPickerTrigger 缺少 aria-haspopup="listbox"`);
  await modelTrigger.click();
  await page.waitForSelector(".modelPickerPopover .modelList", { timeout: 5000 });
  const listEl = page.locator(".modelPickerPopover .modelList");
  await listEl.focus().catch(() => {});
  await page.locator(".modelPickerPopover button.modelItem").first().focus();
  await page.keyboard.press("Escape");
  await page.waitForTimeout(150);

  const modelSelectText = await page.locator(".promptCard .el-select.modelSelect").innerText();
  assertCondition(modelSelectText.includes("H3 文生视频"), `[${theme}] 模型选择器未显示预期模型，实际为 "${modelSelectText}"`);

  const cardBox = await page.locator(".promptCard").boundingBox();
  const modelBox = await page.locator(".promptCard .modelPickerTrigger").boundingBox();
  const settingsBox = await page.locator(".promptCard .settingsButton").boundingBox();
  const sendBox = await page.locator(".promptCard .sendButton").boundingBox();
  assertCondition(cardBox && modelBox && settingsBox && sendBox, `[${theme}] 找不到 promptCard 底部控件`);

  const buttonGap = settingsBox.x - (modelBox.x + modelBox.width);
  assertCondition(
    buttonGap >= 4 && buttonGap <= 24,
    `[${theme}] 模型按钮与分辨率按钮未紧凑靠左贴合，间距为 ${buttonGap.toFixed(1)}px`
  );
  const verticalDelta = Math.abs(modelBox.y + modelBox.height / 2 - (settingsBox.y + settingsBox.height / 2));
  assertCondition(verticalDelta <= 4, `[${theme}] 模型按钮与分辨率按钮未垂直对齐，偏差 ${verticalDelta.toFixed(1)}px`);
  assertCondition(
    sendBox.x + sendBox.width <= cardBox.x + cardBox.width + 1,
    `[${theme}] 开始生成按钮溢出 promptCard 右边界`
  );

  await page.screenshot({ path: path.join(outDir, `workspace-canvas-${theme}.png`) });

  // 2d. Agent dock/float/close/reopen & keyboard resize sync
  await verifyAgentMotion(page, theme);

  // 3. Switch to Document panel & Settings dialog on dark flagship theme
  if (theme === "dark") {
    await page.locator(".panelSwitcherSlot").getByText("文档", { exact: true }).click();
    await page.waitForSelector(".fileTree", { timeout: 8000 });
    await page.waitForTimeout(350);
    await page.screenshot({ path: path.join(outDir, "workspace-doc-dark.png") });

    await page.locator('nav[aria-label="工作区导航"]').getByRole("button", { name: "技能与模型" }).click();
    await page.waitForSelector(".el-dialog.settingsDialog", { timeout: 8000 });
    await page.waitForTimeout(350);
    await page.screenshot({ path: path.join(outDir, "settings-dark.png") });
  }

  assertCondition(pageErrors.length === 0, `[${theme}] 页面抛出未捕获异常: ${pageErrors.join("; ")}`);
  await context.close();
}

async function launchBrowser() {
  for (const options of [{ headless: true }, { headless: true, channel: "msedge" }, { headless: true, channel: "chrome" }]) {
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
      await verifyTheme(browser, baseUrl, theme);
      console.log(`✓ [${theme}] 首页、工作台顶栏居中、三栏贴边与视频节点底部按钮几何断言通过`);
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
