import { mkdirSync, mkdtempSync, readFileSync, writeFileSync } from "node:fs";
import { createRequire } from "node:module";
import { dirname, join, resolve } from "node:path";
import { pathToFileURL } from "node:url";

export async function launchBrowser() {
  const { chromium } = createRequire(resolve("package.json"))("@playwright/test");
  for (const channel of [undefined, "msedge", "chrome"]) {
    try {
      return await chromium.launch({ headless: true, channel, args: ["--disable-gpu"] });
    } catch (error) {
      if (channel === "chrome") throw new Error("找不到可用浏览器，请安装 Playwright Chromium", { cause: error });
    }
  }
}

export const pageOptions = (width, height, theme) => ({
  viewport: { width, height }, deviceScaleFactor: 1, locale: "zh-CN", timezoneId: "Asia/Shanghai",
  reducedMotion: "reduce", colorScheme: theme, serviceWorkers: "block",
});

async function measure(locator) {
  if (!(await locator.isVisible())) return null;
  return locator.evaluate(async el => {
    if (!el.checkVisibility({ opacityProperty: true, visibilityProperty: true, contentVisibilityAuto: true })) return null;
    // A box can be in the viewport and still be completely clipped by its parent.
    const visible = await new Promise(resolve => {
      const observer = new IntersectionObserver(([entry]) => {
        observer.disconnect();
        resolve(entry.intersectionRect.width > 0 && entry.intersectionRect.height > 0);
      });
      observer.observe(el);
    });
    if (!visible) return null;
    const { x, y, width, height } = el.getBoundingClientRect();
    const css = getComputedStyle(el);
    const properties = ["fontFamily", "fontSize", "fontWeight", "lineHeight", "letterSpacing",
      "paddingTop", "paddingRight", "paddingBottom", "paddingLeft", "columnGap", "rowGap",
      "color", "backgroundColor", "borderRadius", "borderTop", "borderRight", "borderBottom",
      "borderLeft", "boxShadow", "opacity"];
    return { box: { x, y, width, height }, style: Object.fromEntries(properties.map(key => [key, css[key]])) };
  });
}

// Callers settle their own data and interaction state before sampling; no arbitrary sleeps.
export async function capture(page, stem, theme, locators) {
  if (!Object.keys(locators).length) throw new Error("请指定关键元素");
  const metrics = await page.evaluate(async () => {
    await document.fonts.ready;
    await new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve)));
    return {
      width: innerWidth, height: innerHeight, dpr: devicePixelRatio, locale: navigator.language,
      timezone: Intl.DateTimeFormat().resolvedOptions().timeZone,
      motion: matchMedia("(prefers-reduced-motion: reduce)").matches ? "reduce" : "normal",
      theme: document.documentElement.dataset.theme,
    };
  });
  if (metrics.theme && metrics.theme !== theme) throw new Error("页面实际主题不匹配 " + metrics.theme);
  const browser = page.context().browser();
  const environment = { ...metrics, theme, platform: process.platform,
    browser: browser.browserType().name() + " " + browser.version() };
  const targets = Object.fromEntries(await Promise.all(Object.entries(locators).map(async ([key, locator]) =>
    [key, await measure(locator)])));
  mkdirSync(dirname(stem), { recursive: true });
  await page.screenshot({ path: stem + ".png", animations: "disabled", caret: "hide" });
  writeFileSync(stem + ".json", JSON.stringify({ environment, targets }, null, 2) + "\n");
  return targets;
}

export async function captureLocalScene(file, dir = resolve(".tmp/design-fidelity")) {
  if (!file) throw new Error("用法: node capture.mjs <scene.json>");
  const { url, theme, width, height, ready, targets } = JSON.parse(readFileSync(file, "utf8"));
  if (!url || !ready || !["dark", "light"].includes(theme) ||
      ![width, height].every(value => Number.isInteger(value) && value > 0))
    throw new Error("请指定本地页面、就绪条件、主题和视口尺寸");
  const address = new URL(url, pathToFileURL(resolve(file)));
  if (address.protocol !== "file:" &&
      !(["http:", "https:"].includes(address.protocol) && ["127.0.0.1", "localhost", "[::1]"].includes(address.hostname)))
    throw new Error("使用本地预览 URL，业务场景通过项目测试夹具采集");
  const browser = await launchBrowser();
  try {
    const page = await browser.newPage(pageOptions(width, height, theme));
    await page.routeWebSocket("**/*", socket => socket.close());
    await page.route("**/*", async route => {
      const request = route.request();
      const target = new URL(request.url());
      const staticTypes = ["stylesheet", "image", "media", "font", "script"];
      const document = request.isNavigationRequest() && target.href === address.href.split("#")[0];
      if (request.method() !== "GET" || target.origin !== address.origin || target.protocol !== address.protocol ||
          /^\/api(?:\/|$)/.test(target.pathname) || !(document || staticTypes.includes(request.resourceType())))
        return route.abort();
      if (target.protocol === "file:") return route.continue();
      const response = await route.fetch({ maxRedirects: 0 });
      return response.ok() ? route.fulfill({ response }) : route.abort();
    });
    await page.goto(address.href);
    await page.locator(ready).waitFor({ state: "visible" });
    await page.evaluate(async () => {
      await document.fonts.ready;
      if ([...document.fonts].some(font => font.status === "error")) throw new Error("字体加载失败");
      for (const img of document.images) {
        const box = img.getBoundingClientRect();
        if (box.bottom <= 0 || box.right <= 0 || box.top >= innerHeight || box.left >= innerWidth ||
            !img.checkVisibility({ opacityProperty: true, visibilityProperty: true })) continue;
        if (!img.complete || !img.naturalWidth) throw new Error("页面可见图片尚未就绪或加载失败");
      }
    });
    mkdirSync(dir, { recursive: true });
    const stem = join(mkdtempSync(join(dir, "capture-")), "scene");
    const locators = Object.fromEntries(Object.entries(targets).map(([name, selector]) => [name, page.locator(selector)]));
    await capture(page, stem, theme, locators);
    return stem;
  } finally {
    await browser.close();
  }
}

if (process.argv[1] && pathToFileURL(process.argv[1]).href === import.meta.url) {
  captureLocalScene(process.argv[2]).then(console.log).catch(err => { console.error(err); process.exitCode = 2; });
}
