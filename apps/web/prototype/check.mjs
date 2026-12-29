import assert from "node:assert/strict";
import { pathToFileURL } from "node:url";
import { launchBrowser, pageOptions } from "../../../scripts/design-fidelity/capture.mjs";

const url = process.argv[2] ? pathToFileURL(process.argv[2]) : new URL("../../../docs/design/TakeOne.html", import.meta.url);
const browser = await launchBrowser();
const errors = [];
try {
  const page = await browser.newPage(pageOptions(1280, 720, "dark"));
  page.setDefaultTimeout(5000);
  page.on("pageerror", (e) => errors.push(e.message));
  page.on("request", (r) => {
    if (/^https?:/.test(r.url())) errors.push(new URL(r.url()).hostname);
  });
  const button = (name) => page.getByRole("button", { name, exact: true });
  async function checkDialog() {
    const modal = page.getByRole("dialog").last();
    await page.waitForFunction((element) => {
      const box = element.getBoundingClientRect();
      const center = document.elementFromPoint(box.x + box.width / 2, box.y + box.height / 2);
      return element.checkVisibility({ opacityProperty: true, visibilityProperty: true }) && element.contains(center);
    }, await modal.elementHandle());
  }
  await page.goto(url.href);
  await button("原型导航").click();
  const nav = page.getByRole("navigation", { name: "原型场景" });
  const links = nav.getByRole("link");
  await links.first().waitFor();
  const entries = await links.evaluateAll((anchors) => anchors.map((a) => [a.innerText, a.href]));
  assert.equal(new Set(entries.map(([label]) => label)).size, 20);
  assert.equal(entries.length, 20);
  assert.equal(new Set(entries.map(([, href]) => new URL(href).searchParams.get("scene"))).size, entries.length);
  for (const [, href] of entries) assert.equal(new URL(href).pathname, url.pathname);
  await nav.getByRole("link", { name: "设置", exact: true }).click();
  await page.getByRole("dialog", { name: "设置" }).waitFor();
  await page.keyboard.press("F2");
  await nav.waitFor();
  await page.keyboard.press("Escape");
  await nav.waitFor({ state: "hidden" });
  await button("关闭设置").click();
  await page.getByLabel("创作描述").waitFor();
  await page.getByLabel("创作描述").fill("返回后保留的草稿");
  await page.getByRole("link", { name: "打开项目 潮汐来信" }).click();
  await button("返回首页").click();
  assert.equal(await page.getByLabel("创作描述").inputValue(), "返回后保留的草稿");
  await button("浅色主题").click();
  await button("深色主题").waitFor();
  await button("原型导航").click();
  await nav.getByRole("link", { name: "首页素材库" }).click();
  await page.getByRole("main", { name: "素材库" }).waitFor();
  assert.equal(await page.locator("html").getAttribute("data-theme"), "light");
  assert.equal(await page.getByRole("dialog").count(), 0);
  const dialog = (name) => page.getByRole("dialog", { name });
  const heading = (name) => page.getByRole("heading", { name, exact: true });
  const targets = {
    创作首页: page.getByLabel("创作描述"),
    全部项目: page.getByLabel("搜索项目"),
    首页素材库: page.getByRole("main", { name: "素材库" }),
    设置: heading("外观"),
    使用帮助: heading("使用帮助"),
    全流程画布: button("打开剪辑器"),
    空白画布: button("与 AI 创作"),
    画布管理与助手: page.getByLabel("AI 对话", { exact: true }),
    快速搜索: dialog("快速定位画布节点"),
    画布素材库: dialog("素材库"),
    长文编辑: dialog("编辑正文"),
    主体设置: dialog("主体设置"),
    图片提示词: page.getByRole("region", { name: /图片提示词面板/ }),
    音频提示词: page.getByRole("region", { name: /音频提示词面板/ }),
    视频提示词: page.getByRole("region", { name: /视频提示词面板/ }),
    全屏剪辑器: dialog(/全屏剪辑工作区/),
    成片详情: dialog("生成详情"),
    登录: heading("登录工作台"),
    注册: heading("创建账号"),
    首次配置文本模型: heading("配置文本模型"),
  };
  for (const [width, height] of [
    [1280, 720],
    [1600, 960],
    [2560, 1440],
  ])
    for (const theme of ["dark", "light"]) {
      await page.setViewportSize({ width, height });
      await page.emulateMedia({ colorScheme: theme });
      if (width === 1280) {
        await page.goto(url.href + "?theme=" + theme);
        await button("原型导航").click();
        await nav.waitFor();
        await checkDialog();
        await page.screenshot({ path: ".tmp/prototype-review/nav-" + theme + ".png", animations: "disabled" });
      }
      for (const [label, href] of entries) {
        const dest = new URL(href);
        dest.searchParams.set("theme", theme);
        await page.goto(dest.href);
        await targets[label].waitFor();
        // 弹窗挂载时仍可能透明。确认目标已经显示且能收到鼠标事件。
        if (await page.getByRole("dialog").count()) await checkDialog();
        assert.equal(await page.locator("html").getAttribute("data-theme"), theme);
        if (["登录", "注册", "首次配置文本模型"].includes(label)) {
          await page.locator("input[type=password]:disabled").first().waitFor();
          assert.equal(await page.locator("input[type=password]:enabled").count(), 0);
        }
        if (label === "画布管理与助手") {
          await page.getByRole("complementary", { name: "画布管理" }).waitFor();
          await button("快速搜索").click({ trial: true });
        }
        if (width === 1280) {
          await page.evaluate(async () => {
            await document.fonts.ready;
            await new Promise((resolve) => requestAnimationFrame(() => requestAnimationFrame(resolve)));
            await Promise.allSettled(
              document
                .getAnimations()
                .filter((a) => a.effect?.getComputedTiming().endTime < 2000)
                .map((a) => a.finished),
            );
          });
          const scene = dest.searchParams.get("scene");
          await page.screenshot({ path: ".tmp/prototype-review/" + scene + "-" + theme + ".png", animations: "disabled" });
        }
      }
      console.log(width, theme, entries.length, "个场景通过");
    }
  assert.deepEqual(errors, []);
} finally {
  await browser.close();
}
