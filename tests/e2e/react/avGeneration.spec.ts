import { chooseOption, expectChoiceCount, selection } from "./selection";
import { readFileSync } from "node:fs";
import { createServer, type ServerResponse } from "node:http";
import { expect, test, type Page } from "../browserTest";
import { configuredMember } from "./account";

async function project(page: Page, user: string, port: number) {
  await configuredMember(page, user);
  const source = JSON.stringify({
    id: "studio", label: "录音棚", baseUrl: "http://127.0.0.1:" + port,
    endpoints: {
      video: { path: "/clip", b64Path: "result", body: {
        prompt: "镜头 {{duration}} 秒 {{prompt}}。", duration: "{{duration}}", resolution: "{{resolution}}",
        ratio: "{{ratio}}", sound: "{{generateAudio}}",
      } },
      audio: { path: "/speech", b64Path: "result", body: {
        prompt: "旁白 {{voice}} {{prompt}}。", voice: "{{voice}}", sampleRate: "{{sampleRate}}",
      } },
    },
    models: [
      { id: "clip", label: "镜头", type: "video", audio: "optional", supportedRatios: ["16:9", "9:16"],
        durationResolutionMap: [
          { duration: [4, 5], resolution: ["1080p"] },
          { duration: [5, 8], resolution: ["480p", "720p"] },
        ] },
      { id: "speech", label: "对白", type: "audio", supportedSampleRates: [16000, 24000],
        voices: [{ title: "夏禾", voice: "xia" }, { title: "秋实", voice: "qiu" }] },
    ],
  });
  await expect(await page.request.post("/api/providers/media/add", { data: { source } })).toBeOK();
  const response = await page.request.post("/api/workspaces/projects", { data: { name: "夏夜" } });
  return (await response.json()).data.id as number;
}

test("画布视听拒绝不匹配的参数且不提交供应商", async ({ page }) => {
  let calls = 0;
  const provider = createServer((_, res) => { calls++; res.writeHead(422).end("{}"); });
  await new Promise<void>(resolve => provider.listen(0, "127.0.0.1", resolve));
  try {
    const address = provider.address();
    if (!address || typeof address === "string") throw new Error("测试供应商启动失败");
    const projectId = await project(page, "canvas_options_85", address.port);
    const base = { projectId, providerId: "studio", prompt: "夏夜" };
    const video = { ...base, mediaType: "video", modelId: "clip", duration: 8, resolution: "720p" };
    const audio = { ...base, mediaType: "audio", modelId: "speech", voice: "qiu", sampleRate: 24000 };
    const url = "/api/ai/media/tasks";
    for (const bad of [{ resolution: "1080p" }, { duration: 6 }, { duration: "8" }, { ratio: "1:1" },
      { generateAudio: "true" }, { voice: "qiu" }, { resolution: ["720p"] }]) {
      expect((await page.request.post(url, { data: { ...video, ...bad } })).status(), JSON.stringify(bad)).toBe(400);
    }
    for (const bad of [{ voice: "秋实" }, { voice: [] }, { sampleRate: "24000" }, { sampleRate: 8000 }, { resolution: "720p" }]) {
      expect((await page.request.post(url, { data: { ...audio, ...bad } })).status(), JSON.stringify(bad)).toBe(400);
    }
    expect(calls).toBe(0);
  } finally {
    provider.closeAllConnections();
    provider.close();
  }
});

for (const type of ["video", "audio"] as const) {
  const video = type === "video";
  const label = video ? "视频" : "音频";
  test("画布视听" + label + "参数、失败重试、切换和重开后恢复播放", async ({ page }) => {
    test.setTimeout(90000);
    // FFmpeg 生成的 1 秒蓝屏 VP9/MP4 与 24kHz 静音 MP3。运行测试无需本机编码器。
    const sample = readFileSync("tests/e2e/react/fixtures/" + (video ? "blue.mp4" : "silence.mp3"));
    let pending: ServerResponse | undefined;
    const calls: unknown[] = [];
    const provider = createServer(async (req, res) => {
      let raw = "";
      for await (const chunk of req) raw += chunk;
      calls.push({ path: req.url, body: JSON.parse(raw) });
      res.setHeader("Content-Type", "application/json");
      if (calls.length === 1) res.writeHead(422).end("{}");
      else pending = res;
    });
    await new Promise<void>(resolve => provider.listen(0, "127.0.0.1", resolve));
    try {
      const address = provider.address();
      if (!address || typeof address === "string") throw new Error("测试供应商启动失败");
      const projectId = await project(page, "canvas_" + type + "_85", address.port);
      await page.setViewportSize({ width: 1280, height: 720 });
      await page.goto("/#/workspace?projectId=" + projectId);
      const button = (name: string) => page.getByRole("button", { name, exact: true });
      const menu = (name: string) => page.getByRole("menuitem", { name, exact: true });
      const edit = page.getByRole("heading", { name:label, exact:true });
      const saved = () => expect(page.getByText("已保存", { exact: true })).toBeVisible();
      let submissions = 0;
      page.on("request", req => { if (req.method() === "POST" && req.url().endsWith("/api/ai/media/tasks")) submissions++; });
      if (video) await button("添加视频节点").click();
      else {
        await button("设置").click();
        await page.getByText("浅色", { exact: true }).click();
        await expect(page.locator("body")).toHaveCSS("color-scheme", "light");
        await page.keyboard.press("Escape");
        await expect(page.getByRole("dialog")).toHaveCount(0);
        await page.getByLabel("画布", { exact: true }).dblclick({ position: { x: 460, y: 300 } });
        await menu("音频").click();
      }
      const prompt = video ? "  海边的夏夜  " : "  晚安。\n夏禾。  ";
      await chooseOption(page, "模型", video ? "镜头" : "对白");
      await expectChoiceCount(page, "模型", 1);
      await button("更多设置").click();
      await expect(page.getByLabel("请求张数")).toHaveCount(0);
      await page.getByLabel("创作提示词").fill(prompt);
      if (video) {
        await chooseOption(page, "时长", "5 秒");
        await expectChoiceCount(page, "分辨率", 3);
        await chooseOption(page, "时长", "8 秒");
        await expectChoiceCount(page, "分辨率", 2);
        await chooseOption(page, "分辨率", "720p");
        await chooseOption(page, "画面比例", "9:16");
        await page.getByRole("checkbox", { name: "生成音轨" }).press("Space");
        await expect(page.getByRole("checkbox", { name: "生成音轨" })).toBeChecked();
      } else {
        await chooseOption(page, "音色", "秋实");
        await chooseOption(page, "采样率", "24000 Hz");
      }
      await page.getByText("模型输入预览").click();
      const rendered = (video ? "镜头 8 秒 " : "旁白 qiu ") + prompt + "。";
      await expect(page.getByLabel("模型收到的文字")).toHaveJSProperty("textContent", rendered);
      await expect(button("生成")).toBeInViewport({ ratio: 1 });
      await page.screenshot({ path: ".tmp/react/" + type + "-generation.png", animations: "disabled" });
      await button("生成").click();
      await expect.poll(()=>calls.length).toBe(1);
      await button("生成").click();
      const expected = video
        ? { path: "/clip", body: { prompt: rendered, duration: 8, resolution: "720p", ratio: "9:16", sound: true } }
        : { path: "/speech", body: { prompt: rendered, voice: "qiu", sampleRate: 24000 } };
      await expect.poll(() => calls).toEqual([expected, expected]);
      await page.getByLabel("创作提示词").press("Escape");
      await page.getByLabel("创作提示词").press("Escape");
      await expect(page.getByRole("dialog")).toHaveCount(0);
      await saved();
      await button("切换画布").click();
      await menu("新建画布").click();
      await page.getByRole("textbox", { name: "画布名称" }).fill("另一张");
      await button("创建画布").click();
      await expect(button("切换画布")).toContainText("另一张");
      await expect(edit).toHaveCount(0);
      await button("切换画布").click();
      await menu("画布1").click();
      await expect(edit).toBeVisible();
      await page.reload();
      await expect(page.getByText(/生成中 10%/)).toBeVisible();
      pending!.end(JSON.stringify({ result: sample.toString("base64") }));
      const player = page.locator(type);
      const control = video ? player : page.getByRole("button",{name:"播放音频",exact:true});
      await expect(control).toBeVisible();
      await saved();
      await page.reload();
      await expect(control).toBeVisible();
      await player.evaluate(async (el: HTMLMediaElement) => { el.muted = true; await el.play(); });
      await expect.poll(() => player.evaluate((el: HTMLMediaElement) => el.currentTime)).toBeGreaterThan(0);
      const received = await player.evaluate(async (el: HTMLMediaElement) =>
        Array.from(new Uint8Array(await (await fetch(el.currentSrc)).arrayBuffer())));
      expect(Buffer.from(received).equals(sample)).toBe(true);
      await edit.click();
      await button("更多设置").click();
      await expect(selection(page, video ? "分辨率" : "音色")).toContainText(video ? "720p" : "秋实");
      await expect(selection(page, video ? "时长" : "采样率")).toContainText(video ? "8 秒" : "24000 Hz");
      await expect(page.getByLabel("创作提示词")).toHaveValue(prompt);
      expect(calls).toHaveLength(2);
      expect(submissions).toBe(2);
      await page.getByLabel("创作提示词").press("Escape");
      await page.getByLabel("创作提示词").press("Escape");
      await button("素材库").click();
      await button("生成历史").click();
      const history = page.getByRole("region", { name: "生成历史" });
      await expect(history.getByRole("article")).toHaveCount(1);
      await history.getByRole("button", { name: /^查看 / }).click();
      const detail = page.getByRole("dialog", { name: "生成详情" });
      await expect(detail.getByLabel("提示词原文")).toHaveJSProperty("textContent", prompt);
      await expect(detail.getByText(video ? "720p" : "qiu", { exact: true })).toBeVisible();
      await expect(detail.getByText(video ? "8 秒" : "24000 Hz", { exact: true })).toBeVisible();
      await expect.poll(() => detail.locator(type).evaluate((el: HTMLMediaElement) => el.readyState)).toBeGreaterThan(0);
      await page.screenshot({ path: ".tmp/react/history-" + type + ".png", animations: "disabled" });
    } finally {
      provider.closeAllConnections();
      provider.close();
    }
  });
}
