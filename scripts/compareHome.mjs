// Local diagnostic only. This command has no baseline-writing or approval mode.
import { existsSync } from "node:fs";
import { resolve } from "node:path";
import { pathToFileURL } from "node:url";
import { expect } from "@playwright/test";
import { capture, launchBrowser, pageOptions } from "./design-fidelity/capture.mjs";
import { compare } from "./design-fidelity/compare.mjs";
import { homeTargets, startStaticServer } from "./uiSmoke.mjs";

const prototype = resolve(".tmp/takeone-react-prototype/TakeOne-HighFi-Prototype.html");
const output = resolve(".tmp/design-fidelity/home-creation");
const user = { id: 1, username: "demo", nickname: "林禾", role: "user", status: "active", helloCompleted: true };
const projects = [
  ["潮汐来信", "owner", 3, "林禾", "2026-12-27"],
  ["灯塔日记", "manager", 2, "周屿", "2026-12-26"],
  ["末班车广告片", "editor", 5, "陈叙", "2026-12-22"],
].map(([name, role, memberCount, ownerNickname, date], i) => ({
  id: i + 1, name, role, memberCount, ownerUsername: i ? "demo" + i : user.username,
  canvasCount: [3, 2, 2][i], cover: { kind: "asset", id: "home-" + i, version: 1, hasThumbnail: true },
  ownerNickname, lastOpenedAt: date + "T10:00:00Z",
}));

// 原型中日期固定，顺序也与实际库可能不同。只将同一批演示记录传给本地静态构建。
async function readHistory(page) {
  return page.locator(".lib-tile").evaluateAll(tiles => tiles.map((tile, i) => {
    const [creator, projectName, time] = tile.querySelector(".lib-tile-sub").textContent.split(" · ");
    const day = tile.closest("section").querySelector(".lib-date").textContent;
    const duration = tile.querySelector(".lib-dur-badge")?.textContent;
    const audio = !!tile.querySelector(".lib-cover-audio");
    const poster = audio ? null : tile.querySelector(".lib-cover img").src;
    return {
      id: "demo-" + i, version: 1, projectId: projectName === "潮汐来信" ? 1 : 2, projectName, creator,
      generatedAt: day + "T" + time + ":00+08:00", displayName: tile.querySelector(".lib-tile-title").textContent,
      mediaType: audio ? "audio" : duration ? "video" : "image", hasThumbnail: !!poster, poster,
      durationMs: duration ? Number(duration.split(":")[1]) * 1000 : null,
      origin: tile.querySelector(".lib-composed-badge") ? "composed" : "generated",
    };
  }));
}

async function settle(page) {
  await page.mouse.move(1, 1);
  await page.evaluate(async () => {
    await new Promise(r => requestAnimationFrame(() => requestAnimationFrame(r)));
    await Promise.all(document.getAnimations().filter(a => a.effect.getTiming().iterations === 1)
      .map(a => a.finished.catch(() => {})));
  });
}

async function captureCreation(page, dir, theme, reference) {
  const button = name => page.getByRole("button", { name, exact: true });
  const prompt = page.getByRole("textbox", { name: "创作描述" });
  const targets = homeTargets(page, projects[0].name);
  const save = async state => {
    await settle(page);
    const measurements = await capture(page, resolve(dir, state, reference ? "prototype" : "actual"), theme, targets);
    expect(Object.values(measurements).every(Boolean)).toBe(true);
  };
  await expect(button("开始创作")).toBeDisabled();
  await expect(page.getByRole("article").last()).toBeInViewport({ ratio: 1 });
  await save("default");
  // 原型保留原选择器的两种状态。正式首页按用户决定直接新建，不遮罩这处差异。
  if (reference) await page.locator('label[aria-label="目标项目"] select').selectOption("new");
  else await expect(page.getByRole("button", { name: /创作项目|目标项目/ })).toHaveCount(0);
  await save("new");
  await button("故事分镜").click();
  await expect(prompt).toHaveValue(/海边黄昏重逢.*6 个连贯分镜/);
  await expect(button("开始创作")).toBeEnabled();
  await prompt.focus();
  await save("template");
  await prompt.fill("");
}

async function takeHome(browser, baseUrl, theme, reference, library) {
  const { width, height } = library;
  const page = await browser.newPage(pageOptions(width, height, theme));
  await page.clock.setFixedTime(new Date("2026-12-27T10:00:08Z"));
  page.setDefaultTimeout(10000);
  const errors = [];
  page.on("pageerror", error => errors.push(error.message));
  const endpoints = {
    "/api/auth/me": user,
    "/api/workspaces/projects": projects,
    "/api/settings/get": { ui: { theme }, providers: [{ id: "studio", label: "工作室", enabled: true,
      models: [{ id: "gemini-2.5-pro", label: "Gemini 2.5 Pro · 剧本" }] }] },
  };
  await page.route("**/*", route => {
    const request = route.request();
    const url = new URL(request.url());
    if (reference) return url.href.split("?")[0] === pathToFileURL(prototype).href ? route.continue() : route.abort();
    if (url.origin !== baseUrl || request.method() !== "GET") return route.abort();
    if (!url.pathname.startsWith("/api/")) return route.continue();
    if (url.pathname === "/api/asset-library/generation-history") {
      const items = library.items.map(({ poster, ...item }) => item);
      return route.fulfill({ json: { code: 200, data: { items, total: items.length, page: 0, size: 36 } } });
    }
    if (url.pathname.endsWith("/thumbnail")) {
      const index = projects.findIndex(p => url.pathname === "/api/asset-library/assets/" + p.cover.id + "/thumbnail");
      const poster = library.covers[index] ?? library.items.find(item => url.pathname === "/api/asset-library/assets/" + item.id + "/thumbnail")?.poster;
      if (poster?.startsWith("data:image/")) return route.fulfill({
        body: Buffer.from(poster.split(",")[1], "base64"), contentType: poster.split(";")[0].slice(5),
      });
    }
    if (Object.hasOwn(endpoints, url.pathname))
      return route.fulfill({ json: { code: 200, data: endpoints[url.pathname] } });
    errors.push(url.pathname);
    return route.abort();
  });
  try {
    if (reference) {
      await page.goto(pathToFileURL(prototype).href + "?scene=home&theme=" + theme + "&dock=0");
    } else {
      await page.goto(baseUrl + "/#/home");
      await expect(page.getByRole("button", { name: "选择文本模型" })).toBeVisible();
    }
    await expect(page.getByRole("article")).toHaveCount(3);
    await expect(page.locator("html")).toHaveAttribute("data-theme", theme);
    await expect.poll(() => page.evaluate(() => Array.from(document.images).every(img => img.naturalWidth > 0))).toBe(true);
    const covers = page.locator(".project-cover img");
    await expect(covers).toHaveCount(projects.length);
    if (reference) library.covers = await covers.evaluateAll(images => images.map(i => i.src));
    else for (const [i, { cover }] of projects.entries())
      await expect(covers.nth(i)).toHaveAttribute("src", "/api/asset-library/assets/" + cover.id + "/thumbnail?v=1");
    await captureCreation(page, resolve(output, String(width), theme), theme, reference);
    const stem = resolve(library.dir, theme, reference ? "prototype" : "actual");
    const button = name => page.getByRole("button", { name, exact: true });
    await button("素材库").click();
    await page.mouse.move(1, 1);
    const title = page.getByRole("heading", { name: "素材库", level: 1 });
    await expect(title).toBeVisible();
    await expect(page.getByRole("dialog")).toHaveCount(0);
    await expect(button("生成历史")).toHaveAttribute("aria-pressed", "true");
    await expect(page.locator(".lib-tile")).toHaveCount(8);
    if (reference) library.items = await readHistory(page);
    await expect.poll(() => page.locator(".lib-cover img").evaluateAll(imgs => imgs.every(i => i.naturalWidth))).toBe(true);
    await settle(page);
    const targets = await capture(page, stem, theme, {
      标题: title, 生成历史: button("生成历史"), 搜索: page.getByLabel("搜索素材名称"),
      上传: button("上传素材"), 首张封面: page.locator(".lib-cover").first(),
      作品名: page.locator(".lib-tile-title").first(), 日期: page.locator(".lib-date").first(),
    });
    expect(Object.values(targets).every(Boolean)).toBe(true);
    expect(errors).toEqual([]);
    return stem;
  } finally {
    await page.close();
  }
}

async function main() {
  if (!existsSync(prototype)) throw new Error("需要本机候选原型 " + prototype);
  if (!existsSync("build/web/index.html")) throw new Error("请先执行 bun run build");
  const browser = await launchBrowser();
  const { server, baseUrl } = await startStaticServer();
  try {
    for (const theme of ["dark", "light"]) {
      for (const [width, height] of [[1280, 720], [1600, 960], [2560, 1440]]) {
        const dir = resolve(".tmp/design-fidelity/home-library", String(width));
        const library = { width, height, dir };
        const reference = await takeHome(browser, baseUrl, theme, true, library);
        const actual = await takeHome(browser, baseUrl, theme, false, library);
        const report = resolve(dir, theme, "report");
        const result = compare(reference, actual, report, {
          title: "TakeOne 首页素材库 · 点击入口后对照",
          note: "使用本机原型中的八条示例记录，保留正式来源筛选和品牌底板。退出登录位于头像菜单内。音频无波形数据时显示音频图标。整屏对比，未登记为定稿。",
        });
        console.log("首页素材库", theme, width, result.rate, "属性偏差", result.differences.length, resolve(report, "index.html"));
        for (const [state, label] of [["default", "进入首页"], ["new", "原型选新建项目"], ["template", "填入故事分镜后聚焦输入框"]]) {
          const folder = resolve(output, String(width), theme, state);
          const result = compare(resolve(folder, "prototype"), resolve(folder, "actual"), resolve(folder, "report"), {
            title: "TakeOne 首页 · " + label,
            note: "同一浏览器、示例用户和三个项目。正式首页去掉项目选择器，保留品牌底板和模型图标。退出登录位于头像菜单内。整屏逐像素对照，未登记为定稿。",
          });
          console.log(label, theme, width, result.rate, "属性偏差", result.differences.length, resolve(folder, "report/index.html"));
        }
      }
    }
  } finally {
    server.close();
    await browser.close();
  }
}

main().catch(error => { console.error(error); process.exitCode = 1; });
