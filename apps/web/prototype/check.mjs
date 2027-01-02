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
    await page.waitForFunction(
      (element) => {
        const box = element.getBoundingClientRect();
        const center = document.elementFromPoint(box.x + box.width / 2, box.y + box.height / 2);
        return element.checkVisibility({ opacityProperty: true, visibilityProperty: true }) && element.contains(center);
      },
      await modal.elementHandle(),
    );
  }
  await page.goto(url.href);
  await button("原型导航").click();
  const nav = page.getByRole("navigation", { name: "原型场景" });
  const links = nav.getByRole("link");
  await links.first().waitFor();
  const entries = await links.evaluateAll((anchors) => anchors.map((a) => [a.innerText, a.href]));
  assert.equal(new Set(entries.map(([label]) => label)).size, 22);
  assert.equal(entries.length, 22);
  assert.equal(new Set(entries.map(([, href]) => new URL(href).searchParams.get("scene"))).size, entries.length);
  for (const [, href] of entries) assert.equal(new URL(href).pathname, url.pathname);
  await nav.getByRole("link", { name: "设置", exact: true }).click();
  await page.getByRole("dialog", { name: "设置" }).waitFor();
  assert.equal(await page.getByRole("navigation", { name: "设置分类" }).getByRole("button", { name: /技能/ }).count(), 0);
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
  await page.goto(url.href + "?scene=settings");
  await button("个人账号").click();
  await page.getByLabel("昵称", { exact: true }).fill("潮生");
  await button("保存资料").click();
  await page.getByText("个人资料已保存").waitFor();
  assert.ok(await button("修改密码").isDisabled());
  await button("关闭设置").click();
  await heading("欢迎回来，潮生").waitFor();
  await button("设置").click();
  await button("个人记忆").click();
  const memory = page.getByLabel("个人记忆内容");
  await memory.fill("试写一段新记忆");
  await button("外观").click();
  await button("个人记忆").click();
  assert.equal(await memory.inputValue(), "试写一段新记忆");
  await button("保存个人记忆").click();
  await page.getByText("个人记忆已保存").waitFor();
  assert.ok(await memory.evaluate(field => document.activeElement === field));
  for (const [tab, name, edit, save] of [
    ["文本模型", "Google Gemini", "编辑", "保存修改"],
    ["媒体模型", "MiniMax H3", "配置", "保存配置"],
  ]) {
    await button(tab).click();
    const toggle = page.getByRole("switch", { name: "启用 " + name });
    await toggle.focus();
    await page.keyboard.press("Space");
    assert.equal(await toggle.isChecked(), false);
    await button(edit + " " + name).click();
    const enabled = page.getByRole("switch", { name: "启用此供应商" });
    assert.equal(await enabled.isChecked(), false);
    await page.getByText("已停用", { exact: true }).click();
    await button(save).click();
    assert.equal(await toggle.isChecked(), true);
  }
  await page.goto(url.href + "?scene=home");
  await button("故事分镜").click();
  const creation = await page.getByLabel("创作描述").inputValue();
  await button("开始创作").click();
  const messages = page.getByRole("region", { name: "对话消息" });
  await messages.getByText(/离线示例回复/).first().waitFor();
  assert.equal((await messages.innerText()).split(creation).length, 2);
  await page.getByRole("textbox", { name: "消息", exact: true }).fill("补充一段镜头");
  await button("发送消息").click();
  await messages.getByText(/离线示例回复/).nth(1).waitFor();
  await page.getByRole("textbox", { name: "消息", exact: true }).fill("请生成一张图片和一段视频");
  await button("发送消息").click();
  const plan = page.getByRole("region", { name: "生成确认" });
  await plan.getByText("共 2 项").waitFor();
  await plan.locator("summary").first().click();
  await plan.getByText("等待「海岬灯塔」生成").waitFor();
  await plan.screenshot({ path: ".tmp/prototype-review/plan.png", animations: "disabled" });
  await button("仅保留编排").click();
  await plan.waitFor({ state: "hidden" });
  await page.getByRole("textbox", { name: "消息", exact: true }).fill("请生成图片");
  await button("发送消息").click();
  await plan.waitFor();
  await button("停止执行").click();
  await plan.waitFor({ state: "hidden" });
  await button("新建对话").click();
  await button("历史对话").click();
  await page.getByRole("menuitem", { name: /海边黄昏重逢/ }).click();
  await messages.getByText(/离线示例回复/).nth(1).waitFor();
  assert.equal((await messages.innerText()).split(creation).length, 2);
  await page.goto(url.href + "?scene=home");
  const [picker] = await Promise.all([page.waitForEvent("filechooser"), button("添加附件").click()]);
  await picker.setFiles({ name: "示例.md", mimeType: "text/markdown", buffer: Buffer.from("# 合成测试") });
  await button("开始创作").click();
  await messages.getByText(/离线示例回复/).first().waitFor();
  await messages.getByText("仅本人与助手可读").waitFor();
  await page.goto(url.href + "?scene=flow");
  for (let i = 0; i < 7; i++) await button("放大").click();
  await button("快速搜索").click();
  await page.getByLabel("搜索画布节点").fill("月台");
  await page.keyboard.press("Enter");
  await page.getByRole("region", { name: "镜头 02 · 月台 视频提示词面板" }).waitFor();
  await button("画布管理").click();
  await button("打开助手").click();
  await page.getByRole("textbox", { name: "消息", exact: true }).fill("生成镜头");
  await button("发送消息").click();
  await button("开始全部生成").click();
  await page.getByText("后台生成 · 0/2").click();
  await button("取消剩余任务").waitFor();
  await page.getByRole("complementary", {name: "AI 对话"}).screenshot({ path: ".tmp/prototype-review/plan-progress.png", animations: "disabled" });
  await button("取消剩余任务").click();
  await page.getByText("已取消", { exact: true }).waitFor();
  await button("定位 镜头 03 · 灯塔").click();
  await page.getByRole("region", { name: "镜头 03 · 灯塔 视频提示词面板" }).waitFor();
  await page.waitForFunction(() => {
    const stage = document.querySelector(".canvasStage").getBoundingClientRect();
    return [".react-flow__node.selected", ".nc-tools", ".nc-composer"].every((selector) => {
      const box = document.querySelector(selector)?.getBoundingClientRect();
      return box && box.left >= stage.left && box.right <= stage.right && box.top >= 0 && box.bottom <= stage.bottom;
    });
  });
  await page.goto(url.href + "?scene=text-toc");
  await button("跳转到 近景 · 旧信封").click();
  await button("主动拆分").click();
  await button("拆分为新节点").click();
  await page.getByRole("group", { name: "近景 · 旧信封", exact: true }).getByText(/水汽把信封/).waitFor();
  await page.goto(url.href + "?scene=library");
  await button("图片").click();
  for (const name of ["黄昏的海岬", "夏禾回眸"]) {
    const choice = page.getByRole("checkbox", { name: "选择 " + name });
    await choice.press("Space");
    assert.equal(await choice.isChecked(), true);
  }
  await page.getByText("添加后项目成员可见", {exact:true}).waitFor();
  await button("添加到画布").press("Enter");
  await page.getByRole("dialog", {name:"素材库"}).waitFor({state:"hidden"});
  await button("画布管理").click();
  const manager = page.getByRole("complementary", { name: "画布管理" });
  for (const name of ["黄昏的海岬", "夏禾回眸"]) {
    const row = button("定位 " + name);
    await row.scrollIntoViewIfNeeded();
    await row.locator("img").waitFor();
    assert.ok(await row.locator("img").evaluate(img => img.complete && img.naturalWidth > 0));
  }
  assert.doesNotMatch(await manager.innerText(), /媒体读取失败/);
  await page.goto(url.href + "?scene=hello");
  const advanced = page.getByText("高级设置", { exact: true });
  const address = page.getByLabel("API 地址");
  const protocol = page.getByRole("combobox", { name: "API 协议" });
  const endpoint = "https://studio.example.invalid/v1";
  await advanced.click();
  assert.equal(await page.getByText("连接设置", { exact: true }).count(), 0);
  for (const field of [
    address,
    protocol,
    page.getByLabel("模型 ID", { exact: true }),
    page.getByLabel("上下文窗口"),
    page.getByLabel("最大输出 token"),
  ]) {
    assert.ok(
      await field.evaluate((el) => {
        const box = el.getBoundingClientRect();
        return [box.top + 1, box.bottom - 1].every((y) => document.elementFromPoint(box.x + box.width / 2, y) === el);
      }),
      "打开高级设置后应直接看到并能操作 " + field,
    );
  }
  await address.fill(endpoint);
  await protocol.selectOption("openai-responses");
  await page.getByLabel("上下文窗口").fill("8192");
  const modelFields = ["模型 ID", "显示名称", "上下文窗口", "最大输出 token"].map((name) => page.getByLabel(name, { exact: true }));
  const modelInputs = modelFields.reduce((fields, next) => fields.or(next));
  const modelBoxes = () =>
    modelInputs.evaluateAll((inputs) =>
      inputs.map((input) => {
        const { x, width, height } = input.getBoundingClientRect();
        return [Math.round(x), Math.round(width), Math.round(height)];
      }),
    );
  const singleModel = await modelBoxes();
  assert.equal(singleModel.length, 4);
  assert.deepEqual(singleModel.slice(0, 2), singleModel.slice(2), "模型参数两行应对齐");
  await button("添加模型").click();
  assert.deepEqual(await modelBoxes(), [...singleModel, ...singleModel], "添加模型后应保持输入框位置和尺寸");
  async function checkVisibleModel(index) {
    for (const field of modelFields) {
      const input = field.nth(index);
      assert.ok(
        await input.evaluate((el) => {
          const { x, top, width, bottom } = el.getBoundingClientRect();
          return [top + 1, bottom - 1].every((y) => document.elementFromPoint(x + width / 2, y) === el);
        }),
        "整组模型字段应直接可见 " + input,
      );
    }
    assert.ok(await modelFields[0].nth(index).evaluate((el) => el === document.activeElement), "应聚焦待编辑的模型 ID");
  }
  async function checkNewModel() {
    await checkVisibleModel(-1);
    await page.keyboard.press("Tab");
    const display = page.getByLabel("显示名称", { exact: true }).last();
    const remove = page.getByRole("button", { name: /^移除模型 / }).last();
    for (const control of [display, remove]) {
      const outline = await control.evaluate((el) => {
        const style = getComputedStyle(el);
        return el === document.activeElement ? parseFloat(style.outlineOffset) + parseFloat(style.outlineWidth) : 0;
      });
      assert.ok(outline > 0);
      const action = await remove.boundingBox();
      const name = await display.boundingBox();
      assert.ok(name.y - action.y - action.height > outline, "移除按钮和显示名称的焦点框应与相邻控件留有间距");
      await page.keyboard.press("Tab");
    }
  }
  await checkNewModel();
  await page.getByLabel("模型 ID", { exact: true }).last().fill("studio-chat");
  await page.setViewportSize({ width: 1600, height: 960 });
  await button("添加模型").click();
  await checkNewModel();
  await page.getByLabel("模型 ID", { exact: true }).last().fill("studio-chat");
  await button("添加模型").click();
  await modelFields[0].last().fill("studio-last");
  await button("返回基础设置").click();
  await button("保存并进入首页").click();
  await page.getByText("模型 ID 不能重复。").waitFor();
  await checkVisibleModel(2);
  await button("移除模型 3").click();
  await checkVisibleModel(2);
  assert.equal(await modelFields[0].last().inputValue(), "studio-last");
  await page.setViewportSize({ width: 1280, height: 720 });
  assert.deepEqual(await modelBoxes(), [...singleModel, ...singleModel, ...singleModel]);
  await button("移除模型 3").click();
  assert.equal(await page.getByLabel("模型 ID", { exact: true }).last().inputValue(), "studio-chat");
  await button("移除模型 2").click();
  assert.deepEqual(await modelBoxes(), singleModel);
  await button("返回基础设置").click();
  await advanced.click();
  assert.equal(await address.inputValue(), endpoint);
  assert.equal(await protocol.inputValue(), "openai-responses");
  assert.equal(await page.getByLabel("上下文窗口").inputValue(), "8192");
  await button("返回基础设置").click();
  await button("下一镜").click();
  await page.getByText(/镜头 2 · 海岬灯塔/).waitFor();
  await button("自定义接入").click();
  await page.getByLabel("供应商名称").fill("分镜工作室");
  await page.getByLabel("模型 ID", { exact: true }).fill("studio-assistant");
  await advanced.click();
  assert.equal(await page.getByLabel("模型 ID", { exact: true }).inputValue(), "studio-assistant");
  await address.fill("https://custom.example.invalid");
  await button("返回基础设置").click();
  assert.equal(await address.inputValue(), "https://custom.example.invalid");
  await button("DeepSeek").click();
  await button("自定义接入").click();
  assert.equal(await page.getByLabel("供应商名称").inputValue(), "分镜工作室");
  await button("DeepSeek").click();
  await button("测试连接").click();
  await page.getByText("离线演示，未连接供应商。").waitFor();
  assert.equal(await page.getByLabel("供应商 ID").isVisible(), false);
  await button("保存并进入首页").click();
  await page.getByLabel("创作描述").waitFor();
  await button("设置").click();
  await button("文本模型").click();
  await button("编辑 DeepSeek").click();
  await page.getByText("连接设置", { exact: true }).click();
  assert.equal(await address.inputValue(), endpoint);
  assert.equal(await protocol.inputValue(), "openai-responses");
  await button("添加模型").click();
  await page.getByLabel("模型 ID", { exact: true }).last().fill("deepseek-chat");
  await button("DeepSeek Chat").click();
  await button("保存修改").click();
  await page.getByText("模型 ID 不能重复。").waitFor();
  assert.ok(await modelFields[0].evaluate(input => input === document.activeElement));
  await page.getByText("取消", { exact: true }).click();
  await button("媒体模型").click();
  await button("添加供应商").click();
  await button("APIMart").click();
  await page.getByRole("combobox", { name: "请求地区" }).selectOption("2");
  assert.equal(await page.getByRole("dialog").locator("textarea:visible").count(), 0);
  await button("保存配置").click();
  await button("配置 APIMart").waitFor();
  await button("配置 APIMart").click();
  assert.equal(await page.getByRole("combobox", { name: "请求地区" }).inputValue(), "2");
  await page.getByText("更多操作", { exact: true }).click();
  await button("删除供应商").click();
  await button("返回").click();
  await page.getByText("取消", { exact: true }).click();
  await button("配置 APIMart").waitFor();
  await button("添加供应商").click();
  await page.getByText("导入自定义模板").click();
  const template = page.getByLabel("供应商模板");
  const sample = { id: "demo", label: "示例", type: "video" };
  const source = JSON.stringify({ id: "offline", label: "离线模板", models: [sample, sample] });
  await template.fill(source);
  await button("校验模板").click();
  await page.getByText("模型 ID 不能重复。").waitFor();
  assert.equal(await template.inputValue(), source);
  const targets = {
    创作首页: page.getByLabel("创作描述"),
    全部项目: page.getByLabel("搜索项目"),
    首页素材库: page.getByRole("main", { name: "素材库" }),
    设置: heading("外观"),
    管理员技能管理: page.getByRole("article", { name: "workflow", exact: true }),
    使用帮助: heading("使用帮助"),
    全流程画布: heading("镜头 03 · 灯塔"),
    空白画布: button("与 AI 创作"),
    画布管理与助手: page.getByLabel("AI 对话", { exact: true }),
    快速搜索: dialog("快速定位画布节点"),
    画布素材库: dialog("素材库"),
    长文编辑: dialog("编辑正文"),
    文本写作: page.getByRole("region", { name: /文本提示词面板/ }),
    图片提示词: page.getByRole("region", { name: /图片提示词面板/ }),
    音频提示词: page.getByRole("region", { name: /音频提示词面板/ }),
    生成重试: button("重试"),
    视频提示词: page.getByRole("region", { name: /视频提示词面板/ }),
    拼接视频: dialog("拼接视频"),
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
          if (label !== "首次配置文本模型") assert.ok(await button(label === "登录" ? "登录" : "注册并登录").isDisabled());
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
  await page.setViewportSize({ width: 1280, height: 720 });
  for (const theme of ["dark", "light"]) {
    async function scene(name) {
      await page.goto(url.href + "?scene=" + name + "&theme=" + theme);
    }
    await scene("admin-skills");
    const workflow = page.getByRole("article", { name: "workflow", exact: true });
    await workflow.getByText("全站启用", { exact: true }).click();
    await workflow.getByRole("switch", { checked: false }).waitFor();
    await workflow.getByRole("button", { name: "查看" }).click();
    assert.ok(await page.getByLabel("技能文件内容").evaluate(input => input.readOnly));
    await button("返回技能列表").click();
    await workflow.getByRole("switch", { checked: false }).waitFor();
    await scene("generation-retry");
    assert.equal(await button("撤回未受理请求").count(), 0);
    await button("重试").press("Enter");
    await button("取消任务").click();
    await page.getByText("生成已取消", { exact:true }).waitFor();
    await scene("generation-retry");
    await button("重试").waitFor();
    await page.locator(".nc-composer textarea").fill("新的创作内容");
    await button("重新生成").waitFor();
    assert.equal(await button("重试").count(), 0);
    await scene("flow");
    await page.locator('[data-id="shot4"] h3').click();
    await page.locator(".nc-tools").getByRole("link", { name: "下载" }).click({ trial: true });
    await page.keyboard.down("Control");
    for (const id of ["v", "shot5"]) await page.locator('[data-id="' + id + '"] .nc-media').click();
    await page.keyboard.up("Control");
    await button("拼接视频").click();
    assert.equal(await page.locator(".nc-shot").count(), 3);
    await button("取消").click();
    await scene("splice");
    await dialog("拼接视频").waitFor();
    await page.keyboard.press("F2");
    await nav.waitFor();
    await checkDialog();
    await page.keyboard.press("Escape");
    await nav.waitFor({ state: "hidden" });
    await dialog("拼接视频").waitFor();
    await button("后移 镜头 01 · 站台").click();
    const start = page.getByRole("spinbutton", { name: /起点/ });
    const end = page.getByRole("spinbutton", { name: /终点/ });
    await start.fill("2.001");
    await end.fill("2.002");
    assert.equal(await end.inputValue(), "2.002");
    assert.match(await dialog("拼接视频").innerText(), /00:12\.001/);
    await end.press("ArrowUp");
    assert.equal(await end.inputValue(), "2.102");
    await end.fill("2.001");
    assert.ok(await button("开始拼接").isDisabled());
    assert.ok(await dialog("拼接视频").getByRole("alert").isVisible());
    await end.fill("6");
    await start.fill("2");
    await page.getByRole("combobox", { name: "画幅" }).selectOption("1");
    await page.getByLabel("保留原声").uncheck();
    await button("开始拼接").click();
    const sequence = page.locator(".nc-media .nc-sequence");
    await sequence.waitFor();
    assert.match(await sequence.innerText(), /00:16/);
    assert.equal(await sequence.locator("video").evaluate((v) => v.muted), true);
    await button("素材库").click();
    await button("生成历史").click();
    await dialog("素材库").getByText("拼接成片", { exact: true }).first().click();
    const detail = page.locator('[aria-label="完整媒体"] .nc-sequence');
    await detail.waitFor();
    assert.match(await detail.innerText(), /00:16/);
    const first = await detail.locator("video").evaluate((v) => v.src);
    assert.equal(first, await page.locator('[data-id="shot5"] video').evaluate((v) => v.src));
    await button("添加到画布").click();
    assert.equal(await button("确认添加").count(), 0);
    await sequence.nth(1).waitFor();
    assert.equal(await page.locator(".react-flow__edge").count(), 2);
    await scene("text-inline");
    const prompt = page.getByLabel("创作提示词");
    await prompt.fill("让气氛更紧张");
    const original = await page.locator(".nc-body").innerText();
    await button("写作").click();
    await page.getByText(/接受后将替换全文/).waitFor();
    await button("放弃").click();
    assert.equal(await page.locator(".nc-body").innerText(), original);
    await button("写作").click();
    await button("接受").click();
    await page.locator(".nc-body").getByText(/海雾/).waitFor();
    await scene("flow");
    const origin = page.locator('[data-id="a"]');
    await origin.locator("h3").click();
    await button("生成视频").click();
    await button("移除参考 海岬灯塔").waitFor();
    assert.equal(await page.locator(".react-flow__edge").count(), 3);
    await button("更多设置").click();
    await page.getByLabel("分辨率", { exact: true }).selectOption("720P");
    await button("更多设置").click();
    const current = await page.locator(".react-flow__node.selected").getAttribute("data-id");
    await origin.locator("h3").click();
    await page.locator('[data-id="' + current + '"] h3').click();
    await button("更多设置").click();
    assert.equal(await page.getByLabel("分辨率", { exact: true }).inputValue(), "720P");
    await button("移除参考 海岬灯塔").click();
    assert.equal(await prompt.inputValue(), "");
    assert.equal(await page.locator(".react-flow__edge").count(), 2);
    console.log(theme, "拼接、历史放回、文本建议、衍生和设置保留通过");
  }
  assert.deepEqual(errors, []);
} finally {
  await browser.close();
}
