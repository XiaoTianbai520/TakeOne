import fs from "node:fs";
import http from "node:http";
import path from "node:path";
import { fileURLToPath } from "node:url";
import { chromium } from "@playwright/test";
import {
  assertCondition,
  verifyProjectLayoutMotion,
  verifySidebarMotion,
  verifyViewSwitchMotion,
} from "./uiSmokeMotion.mjs";

const rootDir = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..");
const buildDir = path.join(rootDir, "build/web");
const outDir = path.join(rootDir, ".tmp/ui-smoke");
// #26 项目副本与主动更新：冒烟环境内置一份个人原件（v5）与一份已同步到原件 v2 的项目副本。
const SMOKE_PERSONAL_ASSET_ID = "10000000-0000-4000-8000-000000000001";
const SMOKE_PROJECT_COPY_ID = "10000000-0000-4000-8000-000000000002";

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
    assetLibraryAssets: [
      {
        id: SMOKE_PERSONAL_ASSET_ID,
        scope: "personal",
        ownerUserId: 1,
        projectId: null,
        origin: "upload",
        mediaType: "image",
        name: "雨夜码头主视觉.png",
        mimeType: "image/png",
        sizeBytes: 2048,
        width: 1024,
        height: 1024,
        durationMs: null,
        folderId: null,
        tags: [],
        favorite: false,
        curated: true,
        version: 5,
        createdAt: "2026-12-20T09:00:00Z",
        updatedAt: "2026-12-21T08:00:00Z",
        sha256: "a".repeat(64),
        hasThumbnail: false,
        hasPreview: false,
        sourceAssetId: null,
        sourceVersion: null,
        sourceProjectId: null,
        sourceScope: null,
        sharedByUserId: null,
        sharedByName: null,
        sharedAt: null,
        status: "ready",
        generationTaskId: null,
        generationMeta: null,
        hasWorkflow: false,
        capabilities: { canEdit: true, canDelete: true, canCurate: true, canCopyToProject: true, canUpdateFromSource: false },
      },
      {
        id: SMOKE_PROJECT_COPY_ID,
        scope: "project",
        ownerUserId: null,
        projectId: 1,
        origin: "copied",
        mediaType: "image",
        name: "雨夜码头主视觉.png",
        mimeType: "image/png",
        sizeBytes: 1024,
        width: 512,
        height: 512,
        durationMs: null,
        folderId: null,
        tags: [],
        favorite: false,
        curated: true,
        version: 1,
        createdAt: "2026-12-20T10:05:00Z",
        updatedAt: "2026-12-20T10:05:00Z",
        sha256: "b".repeat(64),
        hasThumbnail: false,
        hasPreview: false,
        sourceAssetId: SMOKE_PERSONAL_ASSET_ID,
        sourceVersion: 2,
        sourceProjectId: null,
        sourceScope: "personal",
        sharedByUserId: 1,
        sharedByName: "TakeOne 创作者",
        sharedAt: "2026-12-20T10:05:00Z",
        status: "ready",
        generationTaskId: null,
        generationMeta: null,
        hasWorkflow: false,
        capabilities: { canEdit: true, canDelete: true, canCurate: true, canCopyToProject: false, canUpdateFromSource: true },
      },
    ],
    assetCopyCalls: [],
    assetUpdateCalls: [],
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
    // 共享素材库（#15/#17/#26）：列表按作用域返回内置素材，文件夹树/标签返回空集合。
    if (p === "/api/asset-library/assets") {
      const scope = url.searchParams.get("scope") === "personal" ? "personal" : "project";
      const projectId = Number(url.searchParams.get("projectId") ?? state.project.id);
      const scoped = state.assetLibraryAssets.filter((asset) =>
        scope === "personal" ? asset.scope === "personal" : asset.scope === "project" && asset.projectId === projectId,
      );
      const view = url.searchParams.get("view");
      const items = scoped.filter((asset) => view === "library" ? asset.curated
        : view === "artifacts" ? asset.origin === "generated"
        : view === "favorites" ? asset.favorite : true);
      return ok({ items, total: items.length, nextCursor: null, page: null, size: 24 });
    }
    if (p === "/api/asset-library/folders/tree" || p === "/api/asset-library/folders" || p === "/api/asset-library/tags") {
      return ok({ items: [] });
    }
    const readJsonBody = () => {
      try {
        return JSON.parse(req.postData() || "{}") ?? {};
      } catch {
        return {};
      }
    };
    const copyMatch = p.match(/^\/api\/asset-library\/assets\/([^/]+)\/copy$/);
    if (copyMatch) {
      const body = readJsonBody();
      const sourceId = decodeURIComponent(copyMatch[1]);
      const source = state.assetLibraryAssets.find((asset) => asset.id === sourceId);
      if (!source) {
        return route.fulfill({ status: 404, contentType: "application/json", body: JSON.stringify({ code: 404, message: "素材不存在" }) });
      }
      state.assetCopyCalls.push({
        sourceId,
        targetProjectId: body.targetProjectId,
        idempotencyKey: body.idempotencyKey,
      });
      const copyId = `20000000-0000-4000-8000-00000000000${state.assetCopyCalls.length}`;
      return ok({
        ...source,
        id: copyId,
        scope: "project",
        ownerUserId: null,
        projectId: body.targetProjectId,
        origin: "copied",
        curated: true,
        version: 1,
        createdAt: "2026-12-21T12:00:00Z",
        updatedAt: "2026-12-21T12:00:00Z",
        sourceAssetId: source.id,
        sourceVersion: source.version,
        sourceProjectId: null,
        sourceScope: source.scope,
        sharedByUserId: 1,
        sharedByName: "TakeOne 创作者",
        sharedAt: "2026-12-21T12:00:00Z",
        capabilities: { canEdit: true, canDelete: true, canCurate: true, canCopyToProject: false, canUpdateFromSource: true },
      });
    }
    const updateMatch = p.match(/^\/api\/asset-library\/assets\/([^/]+)\/update-from-source$/);
    if (updateMatch) {
      const body = readJsonBody();
      const copyId = decodeURIComponent(updateMatch[1]);
      const index = state.assetLibraryAssets.findIndex((asset) => asset.id === copyId);
      const copy = index >= 0 ? state.assetLibraryAssets[index] : null;
      const source = copy ? state.assetLibraryAssets.find((asset) => asset.id === copy.sourceAssetId) : null;
      state.assetUpdateCalls.push({
        copyId,
        expectedVersion: body.expectedVersion,
        sourceVersion: body.sourceVersion,
        idempotencyKey: body.idempotencyKey,
      });
      if (!copy || !source) {
        return route.fulfill({ status: 404, contentType: "application/json", body: JSON.stringify({ code: 404, message: "副本或原件不存在" }) });
      }
      const updated = {
        ...copy,
        version: copy.version + 1,
        sourceVersion: source.version,
        sizeBytes: source.sizeBytes,
        sha256: source.sha256,
        mimeType: source.mimeType,
        updatedAt: "2026-12-21T12:30:00Z",
      };
      state.assetLibraryAssets[index] = updated;
      return ok(updated);
    }
    const assetMatch = p.match(/^\/api\/asset-library\/assets\/([^/]+)$/);
    if (assetMatch) {
      const assetId = decodeURIComponent(assetMatch[1]);
      const asset = state.assetLibraryAssets.find((item) => item.id === assetId);
      if (!asset) {
        return route.fulfill({ status: 404, contentType: "application/json", body: JSON.stringify({ code: 404, message: "素材不存在" }) });
      }
      return ok(asset);
    }
    if (p.startsWith("/api/asset-library/")) return ok({});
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

  // 2a. Single-canvas shell: topbar only project name + canvas/document switcher
  const topbarBox = await page.locator(".workspaceTopbar").boundingBox();
  const switcherBox = await page.locator(".panelSwitcherSlot").boundingBox();
  const nameSlotBox = await page.locator(".projectNameSlot").boundingBox();
  assertCondition(topbarBox && switcherBox && nameSlotBox, `[${theme}] 找不到工作台顶栏、项目名或切换胶囊`);
  const topbarCenter = topbarBox.x + topbarBox.width / 2;
  const switcherCenter = switcherBox.x + switcherBox.width / 2;
  const centerDelta = Math.abs(topbarCenter - switcherCenter);
  assertCondition(centerDelta <= 4, `[${theme}] 顶栏「画布/文档」未居中，偏差 ${centerDelta.toFixed(1)}px`);
  assertCondition(nameSlotBox.x - topbarBox.x <= 40, `[${theme}] 顶栏左侧项目名未贴近左边缘`);
  assertCondition(nameSlotBox.x + nameSlotBox.width <= switcherBox.x, `[${theme}] 顶栏左侧项目名越过了画布/文档切换`);
  assertCondition(await page.getByRole("navigation", { name: "工作区导航" }).count() === 0, `[${theme}] 仍存在常驻左侧导航栏`);
  const agentPanelHidden = page.locator("#agentPanel");
  assertCondition(await agentPanelHidden.count() === 0 || !(await agentPanelHidden.isVisible()), `[${theme}] 助手浮窗未默认收起`);
  assertCondition(await page.getByRole("region", { name: "素材库", exact: true }).count() === 0, `[${theme}] 素材库未按需挂载`);

  // 2b. Shell geometry across desktop widths: full-width canvas, single dock entries, no horizontal overflow
  const pane = page.locator(".vue-flow__pane");
  const stage = page.locator(".workspaceStage");
  const quickEntry = page.locator(".quickOpenEntry");
  const assetsBtn = page.locator(".workspaceDock .assetsButton");
  for (const width of [1280, 1920, 2560]) {
    await page.setViewportSize({ width, height: 960 });
    await page.waitForTimeout(180);
    const stageBox = await stage.boundingBox();
    const paneBox = await pane.boundingBox();
    assertCondition(stageBox && paneBox, `[${theme}] ${width}px 找不到舞台或画布`);
    const paneFill = Math.abs(paneBox.x - stageBox.x) <= 2 && Math.abs(paneBox.width - stageBox.width) <= 2;
    assertCondition(paneFill, `[${theme}] ${width}px 画布未铺满舞台（存在常驻侧栏或缝隙）`);
    const quickBox = await quickEntry.boundingBox();
    const assetsBox = await assetsBtn.boundingBox();
    const switcherBoxWide = await page.locator(".panelSwitcherSlot").boundingBox();
    assertCondition(quickBox && assetsBox && switcherBoxWide, `[${theme}] ${width}px 找不到底部入口或切换胶囊`);
    const quickCenter = Math.abs(quickBox.x + quickBox.width / 2 - (paneBox.x + paneBox.width / 2));
    assertCondition(quickCenter <= 4, `[${theme}] ${width}px 快速打开入口未居中（偏差 ${quickCenter.toFixed(1)}px）`);
    const quickBottomGap = Math.abs(quickBox.y + quickBox.height - (paneBox.y + paneBox.height));
    assertCondition(quickBottomGap <= 40, `[${theme}] ${width}px 快速打开入口未贴底（距离 ${quickBottomGap.toFixed(1)}px）`);
    assertCondition(assetsBox.x - paneBox.x <= 32 && assetsBox.x >= paneBox.x, `[${theme}] ${width}px 素材库入口不在画布左下`);
    const assetsBottomGap = Math.abs(assetsBox.y + assetsBox.height - (paneBox.y + paneBox.height));
    assertCondition(assetsBottomGap <= 40, `[${theme}] ${width}px 素材库入口未贴底（距离 ${assetsBottomGap.toFixed(1)}px）`);
    const switcherCenterWide = Math.abs(switcherBoxWide.x + switcherBoxWide.width / 2 - width / 2);
    assertCondition(switcherCenterWide <= 4, `[${theme}] ${width}px 顶栏切换未居中`);
    const overflow = await page.evaluate(() => document.documentElement.scrollWidth - window.innerWidth);
    assertCondition(overflow <= 2, `[${theme}] ${width}px 出现横向溢出 (${overflow}px)`);
  }
  await page.setViewportSize({ width: 1440, height: 900 });
  await page.waitForTimeout(250);
  assertCondition(await page.getByRole("button", { name: "素材库", exact: true }).count() === 1, `[${theme}] 素材库入口应唯一`);
  assertCondition(await quickEntry.count() === 1, `[${theme}] 快速打开入口应唯一`);

  // 2c. Floating asset library: opens over canvas, draggable, Esc closes it, canvas untouched
  const paneBefore = await pane.boundingBox();
  const transformBefore = await page.locator(".vue-flow__transformationpane").evaluate((el) => el.getAttribute("style"));
  await assetsBtn.click();
  const assetPanel = page.locator("#workspaceAssets");
  await assetPanel.waitFor({ state: "visible", timeout: 8000 });
  await page.waitForTimeout(250);
  assertCondition((await assetsBtn.getAttribute("aria-expanded")) === "true", `[${theme}] 素材库入口 aria-expanded 未同步`);
  const paneAfterOpen = await pane.boundingBox();
  const transformAfterOpen = await page.locator(".vue-flow__transformationpane").evaluate((el) => el.getAttribute("style"));
  assertCondition(JSON.stringify(paneAfterOpen) === JSON.stringify(paneBefore), `[${theme}] 打开素材库改变了画布宽度/位置`);
  assertCondition(transformAfterOpen === transformBefore, `[${theme}] 打开素材库改变了画布缩放/平移`);
  await page.waitForFunction(
    (paneX) => {
      const panel = document.querySelector("#workspaceAssets");
      if (!panel) return false;
      const delta = panel.getBoundingClientRect().x - paneX;
      return delta >= 0 && delta <= 24;
    },
    paneBefore.x,
    { timeout: 3000 }
  );
  const assetBoxBefore = await assetPanel.boundingBox();
  assertCondition(assetBoxBefore && Math.abs(assetBoxBefore.x - paneBefore.x) <= 24 && assetBoxBefore.x >= paneBefore.x, `[${theme}] 素材库浮窗未悬浮在画布左上`);
  // #17: 唯一入口打开的素材库支持个人/当前项目切换，并始终显示当前归属。
  const scopeTabs = assetPanel.getByRole("tablist", { name: "素材库作用域" });
  assertCondition(await scopeTabs.isVisible(), `[${theme}] 工作台素材库缺少作用域切换`);
  const ownership = assetPanel.locator('[data-testid="asset-scope-ownership"]');
  await ownership.waitFor({ state: "visible", timeout: 4000 });
  const projectOwnership = (await ownership.innerText()).trim();
  assertCondition(
    projectOwnership.includes("当前归属") && projectOwnership.includes("项目素材库") && projectOwnership.includes("冒烟演示项目"),
    `[${theme}] 项目作用域归属文案缺失项目名称，实际为 "${projectOwnership}"`
  );
  const personalTab = scopeTabs.getByRole("tab", { name: /个人素材库/ });
  const projectTab = scopeTabs.getByRole("tab", { name: /项目素材库/ });
  assertCondition((await projectTab.getAttribute("aria-selected")) === "true", `[${theme}] 进入工作台后项目素材库应默认选中`);
  await personalTab.click();
  await page.waitForTimeout(200);
  const personalOwnership = (await ownership.innerText()).trim();
  assertCondition(
    personalOwnership.includes("个人素材库") && personalOwnership.includes("仅自己可见") && !personalOwnership.includes("冒烟演示项目"),
    `[${theme}] 切换到个人作用域后归属文案未更新，实际为 "${personalOwnership}"`
  );
  assertCondition((await personalTab.getAttribute("aria-selected")) === "true", `[${theme}] 个人作用域 tab 未选中`);
  await assetsBtn.click();
  await assetPanel.waitFor({ state: "detached", timeout: 5000 });
  assertCondition((await assetsBtn.getAttribute("aria-expanded")) === "false", `[${theme}] 收起时入口状态未复位`);
  await assetsBtn.click();
  await assetPanel.waitFor({ state: "visible", timeout: 5000 });
  assertCondition((await personalTab.getAttribute("aria-selected")) === "true", `[${theme}] 重开素材库未保持上次作用域`);
  await projectTab.click();
  await page.waitForTimeout(200);
  const projectOwnershipAgain = (await ownership.innerText()).trim();
  assertCondition(
    projectOwnershipAgain === projectOwnership,
    `[${theme}] 切回项目作用域后归属文案未恢复，实际为 "${projectOwnershipAgain}"`
  );
  // #22: 批量导入以模态窗口浮在素材库之上：确认前列出目标空间与文件夹，未选文件时禁止开始；Esc 只关闭导入窗口，素材库保持打开。
  await assetPanel.locator('[data-testid="asset-upload-trigger"]').click();
  const importDialog = page.getByRole("dialog", { name: "导入素材" });
  await importDialog.waitFor({ state: "visible", timeout: 5000 });
  const importTargetText = (await importDialog.locator('[data-testid="asset-import-target"]').innerText()).replace(/\s+/g, " ").trim();
  assertCondition(
    importTargetText.includes("项目素材库") && importTargetText.includes("冒烟演示项目") && importTargetText.includes("根目录"),
    `[${theme}] 导入窗口未展示目标空间与文件夹，实际为 "${importTargetText}"`
  );
  assertCondition(
    await importDialog.locator('[data-testid="asset-import-start"]').isDisabled(),
    `[${theme}] 未选择文件时开始导入应禁用`
  );
  await page.keyboard.press("Escape");
  await importDialog.waitFor({ state: "hidden", timeout: 4000 });
  assertCondition(await assetPanel.isVisible(), `[${theme}] 关闭导入窗口时误关了素材库浮窗`);
  assertCondition((await assetsBtn.getAttribute("aria-expanded")) === "true", `[${theme}] 关闭导入窗口后素材库入口状态被误改`);
  // #26 项目副本与主动更新：项目副本卡片显示来源；更新弹窗取消不发请求，确认后才更新且保留素材 ID。
  const projectCopyCard = assetPanel
    .locator(".assetCard")
    .filter({ hasText: "雨夜码头主视觉.png" })
    .filter({ has: page.locator('[data-testid="asset-copy-provenance"]') });
  await projectCopyCard.waitFor({ state: "visible", timeout: 8000 });
  const updateProvenance = projectCopyCard.locator('[data-testid="asset-copy-provenance"]');
  const provenanceBefore = (await updateProvenance.innerText()).trim();
  for (const text of ["个人素材库", "v2", "TakeOne 创作者"]) {
    assertCondition(provenanceBefore.includes(text), `[${theme}] 项目副本来源未展示 "${text}"，实际为 "${provenanceBefore}"`);
  }
  const updateDialog = page.locator('[data-testid="asset-update-dialog"]');
  const updateStatus = page.locator('[data-testid="asset-update-status"]');
  const updateConfirm = page.locator('[data-testid="asset-update-confirm"]');
  await projectCopyCard.hover();
  await projectCopyCard.locator('[data-testid="asset-update-source-trigger"]').click();
  await updateDialog.waitFor({ state: "visible", timeout: 6000 });
  await updateStatus.waitFor({ state: "visible", timeout: 6000 });
  await page.waitForFunction(
    ({ selector, expected }) => (document.querySelector(selector)?.textContent ?? "").includes(expected),
    { selector: '[data-testid="asset-update-status"]', expected: "原件已有新版本 v5" },
    { timeout: 6000 }
  );
  const updateStatusText = (await updateStatus.innerText()).trim();
  assertCondition(updateStatusText.includes("原件已有新版本 v5"), `[${theme}] 更新弹窗未提示原件新版本，实际为 "${updateStatusText}"`);
  assertCondition(updateStatusText.includes("上次同步自原件 v2"), `[${theme}] 更新弹窗未展示当前同步版本，实际为 "${updateStatusText}"`);
  assertCondition(await updateConfirm.isEnabled(), `[${theme}] 可更新副本的确认按钮不可用`);
  await page.locator('[data-testid="asset-update-cancel"]').click();
  await updateDialog.waitFor({ state: "hidden", timeout: 5000 });
  assertCondition(state.assetUpdateCalls.length === 0, `[${theme}] 取消更新仍发出了写请求`);
  assertCondition(
    (await updateProvenance.innerText()).trim() === provenanceBefore,
    `[${theme}] 取消更新后副本来源展示发生变化`
  );
  await projectCopyCard.hover();
  await projectCopyCard.locator('[data-testid="asset-update-source-trigger"]').click();
  await updateDialog.waitFor({ state: "visible", timeout: 6000 });
  await updateStatus.waitFor({ state: "visible", timeout: 6000 });
  await page.waitForFunction(
    ({ selector, expected }) => (document.querySelector(selector)?.textContent ?? "").includes(expected),
    { selector: '[data-testid="asset-update-status"]', expected: "原件已有新版本 v5" },
    { timeout: 6000 }
  );
  assertCondition(await updateConfirm.isEnabled(), `[${theme}] 重新打开更新弹窗后确认按钮不可用`);
  await updateConfirm.click();
  await updateDialog.waitFor({ state: "hidden", timeout: 6000 });
  assertCondition(state.assetUpdateCalls.length === 1, `[${theme}] 更新确认后写请求次数应为 1，实际为 ${state.assetUpdateCalls.length}`);
  const updateCall = state.assetUpdateCalls[0];
  assertCondition(
    JSON.stringify(updateCall && {
      copyId: updateCall.copyId,
      expectedVersion: updateCall.expectedVersion,
      sourceVersion: updateCall.sourceVersion,
      hasKey: typeof updateCall.idempotencyKey === "string" && updateCall.idempotencyKey.length > 0,
    }) ===
      JSON.stringify({
        copyId: SMOKE_PROJECT_COPY_ID,
        expectedVersion: 1,
        sourceVersion: 5,
        hasKey: true,
      }),
    `[${theme}] 更新请求体不符合预期：${JSON.stringify(updateCall)}`
  );
  const updateNotice = assetPanel.locator('[data-testid="asset-copy-update-notice"]');
  await updateNotice.waitFor({ state: "visible", timeout: 6000 });
  const updateNoticeText = (await updateNotice.innerText()).trim();
  for (const text of ["已从原件更新", "副本 v2", "当前同步自原件 v5", SMOKE_PROJECT_COPY_ID]) {
    assertCondition(updateNoticeText.includes(text), `[${theme}] 更新结果提示缺少 "${text}"，实际为 "${updateNoticeText}"`);
  }
  const provenanceAfter = (await updateProvenance.innerText()).trim();
  assertCondition(
    provenanceAfter.includes("v5") && provenanceAfter !== provenanceBefore,
    `[${theme}] 更新后来源展示未刷新为 v5，实际为 "${provenanceAfter}"`
  );
  // 取消复制不留记录；确认复制后展示目标项目/共享范围/内容，并携带幂等键。
  await personalTab.click();
  const personalCard = assetPanel
    .locator(".assetCard")
    .filter({ hasText: "雨夜码头主视觉.png" })
    .filter({ has: page.locator('[data-testid="asset-copy-trigger"]') });
  await personalCard.waitFor({ state: "visible", timeout: 8000 });
  await personalCard.hover();
  await personalCard.locator('[data-testid="asset-copy-trigger"]').click();
  const copyDialog = page.locator('[data-testid="asset-copy-dialog"]');
  const copyTarget = page.locator('[data-testid="asset-copy-target"]');
  const copyConfirm = page.locator('[data-testid="asset-copy-confirm"]');
  await copyDialog.waitFor({ state: "visible", timeout: 6000 });
  await copyTarget.waitFor({ state: "visible", timeout: 6000 });
  const copySummary = page.locator('[data-testid="asset-copy-summary"]');
  await copyDialog.getByText("仅列出你有写入权限的项目").waitFor({ state: "visible", timeout: 6000 });
  assertCondition(!(await copyConfirm.isEnabled()), `[${theme}] 未选择目标项目时复制确认按钮应禁用`);
  assertCondition((await copySummary.count()) === 0, `[${theme}] 未选择目标项目时不应展示复制确认摘要`);
  await copyTarget.click();
  const copyOption = page.locator(".el-select-dropdown__item:visible", { hasText: "历史项目二" }).first();
  await copyOption.waitFor({ state: "visible", timeout: 6000 });
  await copyOption.click();
  await copySummary.waitFor({ state: "visible", timeout: 6000 });
  const summaryText = (await copySummary.innerText()).trim();
  for (const text of ["内容：雨夜码头主视觉.png", "v5", "独立素材 ID"]) {
    assertCondition(summaryText.includes(text), `[${theme}] 复制确认摘要缺少 "${text}"，实际为 "${summaryText}"`);
  }
  const shareText = (await page.locator('[data-testid="asset-copy-share-scope"]').innerText()).trim();
  for (const text of ["目标项目「历史项目二」", "全体成员可读", "不会共享你的个人原件或私有上下文"]) {
    assertCondition(shareText.includes(text), `[${theme}] 复制共享范围说明缺少 "${text}"，实际为 "${shareText}"`);
  }
  assertCondition(await copyConfirm.isEnabled(), `[${theme}] 选择目标项目后复制确认按钮应可用`);
  await page.locator('[data-testid="asset-copy-cancel"]').click();
  await copyDialog.waitFor({ state: "hidden", timeout: 5000 });
  assertCondition(state.assetCopyCalls.length === 0, `[${theme}] 取消复制仍发出了写请求`);
  assertCondition((await updateNotice.count()) === 0, `[${theme}] 取消复制后不应出现操作结果提示`);
  await personalCard.hover();
  await personalCard.locator('[data-testid="asset-copy-trigger"]').click();
  await copyDialog.waitFor({ state: "visible", timeout: 6000 });
  await copyTarget.waitFor({ state: "visible", timeout: 6000 });
  await copyDialog.getByText("仅列出你有写入权限的项目").waitFor({ state: "visible", timeout: 6000 });
  await copyTarget.click();
  await copyOption.waitFor({ state: "visible", timeout: 6000 });
  await copyOption.click();
  await copySummary.waitFor({ state: "visible", timeout: 6000 });
  assertCondition(await copyConfirm.isEnabled(), `[${theme}] 重新选择目标项目后复制确认按钮应可用`);
  await copyConfirm.click();
  await copyDialog.waitFor({ state: "hidden", timeout: 6000 });
  assertCondition(state.assetCopyCalls.length === 1, `[${theme}] 复制确认后写请求次数应为 1，实际为 ${state.assetCopyCalls.length}`);
  const copyCall = state.assetCopyCalls[0];
  assertCondition(
    JSON.stringify(copyCall && {
      sourceId: copyCall.sourceId,
      targetProjectId: copyCall.targetProjectId,
      hasKey: typeof copyCall.idempotencyKey === "string" && copyCall.idempotencyKey.length > 0,
    }) ===
      JSON.stringify({
        sourceId: SMOKE_PERSONAL_ASSET_ID,
        targetProjectId: 2,
        hasKey: true,
      }),
    `[${theme}] 复制请求体不符合预期：${JSON.stringify(copyCall)}`
  );
  await updateNotice.waitFor({ state: "visible", timeout: 6000 });
  const copyNoticeText = (await updateNotice.innerText()).trim();
  for (const text of ["已复制到项目「历史项目二」", "素材 ID", "20000000-0000-4000-8000-000000000001"]) {
    assertCondition(copyNoticeText.includes(text), `[${theme}] 复制结果提示缺少 "${text}"，实际为 "${copyNoticeText}"`);
  }
  await projectTab.click();
  await page.waitForTimeout(200);
  const chromeBox = await assetPanel.locator(".floatingChrome").boundingBox();
  assertCondition(chromeBox, `[${theme}] 素材库浮窗缺少拖动标题栏`);
  await page.mouse.move(chromeBox.x + chromeBox.width / 2, chromeBox.y + chromeBox.height / 2);
  await page.mouse.down();
  await page.mouse.move(chromeBox.x + chromeBox.width / 2 + 70, chromeBox.y + chromeBox.height / 2 + 46, { steps: 8 });
  await page.mouse.up();
  await page.waitForTimeout(150);
  const assetBoxAfterDrag = await assetPanel.boundingBox();
  assertCondition(assetBoxAfterDrag && Math.abs(assetBoxAfterDrag.x - assetBoxBefore.x - 70) <= 10 && Math.abs(assetBoxAfterDrag.y - assetBoxBefore.y - 46) <= 10, `[${theme}] 素材库浮窗拖动无效`);
  const paneAfterDrag = await pane.boundingBox();
  assertCondition(JSON.stringify(paneAfterDrag) === JSON.stringify(paneBefore), `[${theme}] 拖动素材库浮窗改变了画布宽度/位置`);
  await page.screenshot({ path: path.join(outDir, `workspace-shell-${theme}.png`) });
  await page.keyboard.press("Escape");
  await page.waitForTimeout(250);
  assertCondition(await page.locator("#workspaceAssets").count() === 0 || !(await assetPanel.isVisible()), `[${theme}] Esc 未关闭素材库浮窗`);
  assertCondition((await assetsBtn.getAttribute("aria-expanded")) === "false", `[${theme}] 关闭素材库后 aria-expanded 未复位`);
  let focusClass = await page.evaluate(() => document.activeElement?.className || "");
  assertCondition(focusClass.includes("assetsButton"), `[${theme}] 关闭素材库后焦点未回到素材库入口（当前 ${focusClass}）`);

  // Layered Esc & quick open: first click searches files AND nodes; Esc closes quick open first
  await assetsBtn.click();
  await assetPanel.waitFor({ state: "visible", timeout: 5000 });
  await quickEntry.click();
  const quickDialog = page.locator(".quickOpen");
  await quickDialog.waitFor({ state: "visible", timeout: 8000 });
  await page.waitForSelector(".quickOpen .resultList .resultItem", { timeout: 8000 });
  const allLabels = await page.locator(".quickOpen .resultItem .label").allInnerTexts();
  assertCondition(allLabels.some((t) => t.includes("script.md")) && allLabels.some((t) => t.includes("视频生成")), `[${theme}] 快速打开首次点击应同时列出文件与节点，实际: ${allLabels.join(",")}`);
  await page.locator(".quickOpen input").fill("script");
  await page.waitForTimeout(150);
  const filtered = await page.locator(".quickOpen .resultItem .label").allInnerTexts();
  assertCondition(filtered.length > 0 && filtered.every((t) => t.toLowerCase().includes("script") || t.includes("脚本")), `[${theme}] 快速打开过滤不生效: ${filtered.join(",")}`);
  await page.keyboard.press("Escape");
  await quickDialog.waitFor({ state: "hidden", timeout: 1500 }).catch(() => {});
  assertCondition(!(await quickDialog.isVisible().catch(() => false)), `[${theme}] Esc 未关闭快速打开`);
  assertCondition(await assetPanel.isVisible(), `[${theme}] 关闭快速打开时误关了素材库浮窗`);
  await page.keyboard.press("Escape");
  await page.waitForTimeout(200);
  assertCondition(await page.locator("#workspaceAssets").count() === 0 || !(await assetPanel.isVisible()), `[${theme}] 第二次 Esc 未关闭素材库浮窗`);
  assertCondition((await assetsBtn.getAttribute("aria-expanded")) === "false", `[${theme}] 第二次 Esc 后 aria-expanded 未复位`);

  // Re-click entry toggles; clicking canvas blank area collapses
  await assetsBtn.click();
  await assetPanel.waitFor({ state: "visible", timeout: 5000 });
  await assetsBtn.click();
  await page.waitForTimeout(200);
  assertCondition(await page.locator("#workspaceAssets").count() === 0, `[${theme}] 再次点击素材库入口未从 DOM 移出浮窗`);
  await assetsBtn.click();
  await assetPanel.waitFor({ state: "visible", timeout: 5000 });
  await page.mouse.click(paneBefore.x + paneBefore.width - 160, paneBefore.y + 260);
  await page.waitForTimeout(200);
  assertCondition(await page.locator("#workspaceAssets").count() === 0 || !(await assetPanel.isVisible()), `[${theme}] 点击画布空白处未收起素材库浮窗`);

  // 2d. Agent floats on demand; toggling does not resize/zoom the canvas
  const agentBtn = page.locator("button.agentButton");
  await agentBtn.click();
  const agentPanel = page.locator("#agentPanel");
  await agentPanel.waitFor({ state: "visible", timeout: 8000 });
  await page.waitForTimeout(300);
  assertCondition((await agentBtn.getAttribute("aria-expanded")) === "true", `[${theme}] 助手入口 aria-expanded 未同步`);
  const paneWithAgent = await pane.boundingBox();
  const transformWithAgent = await page.locator(".vue-flow__transformationpane").evaluate((el) => el.getAttribute("style"));
  assertCondition(JSON.stringify(paneWithAgent) === JSON.stringify(paneBefore), `[${theme}] 打开助手浮窗改变了画布宽度/位置`);
  assertCondition(transformWithAgent === transformBefore, `[${theme}] 打开助手浮窗改变了画布缩放/平移`);
  const agentBox = await agentPanel.boundingBox();
  assertCondition(agentBox && agentBox.x > paneBefore.x + paneBefore.width / 2, `[${theme}] 助手浮窗应悬浮于画布右半侧`);
  await page.keyboard.press("Escape");
  await agentPanel.waitFor({ state: "hidden", timeout: 1500 }).catch(() => {});
  assertCondition(await page.locator("#agentPanel").count() === 0 || !(await agentPanel.isVisible()), `[${theme}] Esc 未关闭助手浮窗`);
  assertCondition((await agentBtn.getAttribute("aria-expanded")) === "false", `[${theme}] 关闭助手后 aria-expanded 未复位`);
  focusClass = await page.evaluate(() => document.activeElement?.className || "");
  assertCondition(focusClass.includes("agentButton"), `[${theme}] 关闭助手后焦点未回到助手入口（当前 ${focusClass}）`);
  await agentBtn.click();
  await agentPanel.waitFor({ state: "visible", timeout: 5000 });
  await agentBtn.click();
  await agentPanel.waitFor({ state: "hidden", timeout: 1500 }).catch(() => {});
  assertCondition(await page.locator("#agentPanel").count() === 0 || !(await agentPanel.isVisible()), `[${theme}] 再次点击助手入口未关闭浮窗`);
  const paneAfterAgent = await pane.boundingBox();
  assertCondition(JSON.stringify(paneAfterAgent) === JSON.stringify(paneBefore), `[${theme}] 关闭助手浮窗后画布几何发生变化`);

  // 2e. Select video generation node & verify promptCard layout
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

  // 3. Switch to Document panel & Settings dialog on dark flagship theme
  if (theme === "dark") {
    await page.locator(".panelSwitcherSlot").getByText("文档", { exact: true }).click();
    await page.waitForSelector(".documentPanel .documentLayout", { timeout: 8000 });
    const filesBtn = page.locator(".documentPanel .filesToggle");
    await filesBtn.waitFor({ state: "visible", timeout: 8000 });
    await filesBtn.click();
    await page.waitForSelector("#workspaceFiles .fileTree", { timeout: 8000 });
    await page.waitForTimeout(350);
    await page.screenshot({ path: path.join(outDir, "workspace-doc-dark.png") });
    await page.locator('#workspaceFiles button[aria-label="关闭文件树"]').click();
    await page.waitForTimeout(200);

    // Asset library opens independently in document mode; closing keeps document intact
    await assetsBtn.click();
    await assetPanel.waitFor({ state: "visible", timeout: 8000 });
    await page.waitForTimeout(200);
    assertCondition(await page.locator(".documentPanel .documentLayout").isVisible(), `[dark] 文档模式下打开素材库影响了文档可见性`);
    await page.screenshot({ path: path.join(outDir, "workspace-doc-assets-dark.png") });
    await assetsBtn.click();
    await page.waitForTimeout(200);
    assertCondition(await page.locator("#workspaceAssets").count() === 0 || !(await assetPanel.isVisible()), `[dark] 文档模式下再次点击素材库入口未关闭浮窗`);
    assertCondition(await page.locator(".documentPanel .documentLayout").isVisible(), `[dark] 收起素材库后文档未保留`);

    assertCondition(await page.getByRole("button", { name: "成员与设置" }).count() === 1, `[dark] 顶栏成员入口缺失`);
    assertCondition(await page.getByRole("button", { name: "返回项目台" }).count() === 1, `[dark] 顶栏返回项目台入口缺失`);
    await page.locator('button[aria-label="设置"]').click();
    await page.waitForSelector(".el-dialog.settingsDialog", { timeout: 8000 });
    await page.waitForTimeout(350);
    await page.screenshot({ path: path.join(outDir, "settings-dark.png") });
    await page.keyboard.press("Escape");
    await page.waitForTimeout(250);
  }

  assertCondition(pageErrors.length === 0, `[${theme}] 页面抛出未捕获异常: ${pageErrors.join("; ")}`);
  await context.close();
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
      await verifyTheme(browser, baseUrl, theme);
      console.log(`✓ [${theme}] 首页、单画布壳层、浮窗拖拽/Esc 分层/焦点恢复、画布宽度与缩放不变断言通过`);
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
