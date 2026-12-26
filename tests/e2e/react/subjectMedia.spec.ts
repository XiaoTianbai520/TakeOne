import { createServer } from "node:http";
import { readFileSync } from "node:fs";
import { execFileSync } from "node:child_process";
import { expect, test, type Page } from "@playwright/test";
import { configuredMember } from "./account";
import { placeFixtures, uploadFixture } from "./placement";

async function setup(page: Page, username: string, library = false) {
  await configuredMember(page, username);
  const projectId = (await (await page.request.post("/api/workspaces/projects", { data: { name: "音视频" } })).json()).data.id;
  const params = { projectId, path: "分镜.json" };
  const read = async () => (await page.request.get("/api/workspaces/files/read", { params })).json();
  const write = async (data: object) => (await page.request.put("/api/workspaces/files/write", {
    params, data: Buffer.from(JSON.stringify(data)), headers: { "Content-Type": "application/octet-stream" },
  })).status();
  const sources = [await uploadFixture(page, projectId, "正面.png")];
  for (const seconds of [1.9, 2, 5, 5.1, 1.9, 2, 15, 15.1]) {
    const audio = sources.length <= 4;
    const type = audio ? "wav" : "webm";
    // 将容器封装到可寻址文件，确保 FFmpeg 能回填时长，管道输出可能缺少该元数据。
    const path = test.info().outputPath("sample-" + seconds + "." + type);
    execFileSync("ffmpeg", ["-v", "error", "-f", "lavfi", "-i",
      audio ? "sine=sample_rate=8000" : "color=blue:s=48x48:r=10", "-t", String(seconds),
      ...(audio ? [] : ["-c:v", "libvpx"]), "-f", type, path]);
    const bytes = readFileSync(path);
    sources.push(await uploadFixture(page, projectId, "样本" + seconds + "." + type, bytes, (audio ? "audio/" : "video/") + type));
  }
  await placeFixtures(page, projectId, params.path, library ? sources.slice(0, 1) : sources, true);
  return { projectId, read, write };
}

test("主体音视频按真实时长校验上下界，拒绝伪造、混用和超量", async ({ page }) => {
  test.setTimeout(120000);
  const { read, write } = await setup(page, "subject_api_90");
  const doc = await read();
  const ref = (i: number) => {
    const source = doc.nodes[i];
    const kind = i === 0 ? "image" : i <= 4 ? "audio" : "video";
    const {url, mimeType} = source.data.outputs[kind].value;
    return { sourceId: source.id, file: { url, mimeType } };
  };
  const save = (indexes: number[], patch: object = {}) => {
    const edges = indexes.map(i => ({ id: String(i), source: doc.nodes[i].id, target: "s", targetHandle: "in",
      sourceHandle: i === 0 ? "image" : i <= 4 ? "audio" : "video" }));
    const subject = { category: "角色", description: "夏", images: indexes.includes(0) ? [ref(0)] : [],
      voice: refOrNone(indexes.find(i => i > 0 && i <= 4)), video: refOrNone(indexes.find(i => i > 4)), ...patch };
    function refOrNone(i?: number) { return i === undefined ? undefined : ref(i); }
    const node = { id: "s", type: "subjectNode", position: {x: 100, y: 250}, data: { label: "夏禾", subject } };
    return write({ ...doc, nodes: [...doc.nodes, node], edges });
  };
  for (const seq of [[0, 2], [0, 3], [6], [7]]) expect(await save(seq), String(seq)).toBe(200);
  doc.nodes[1].data.outputs.audio.value.durationMs = 3000;
  for (const seq of [[0, 1], [0, 4], [5], [8], [2], [0, 2, 3], [6, 7], [0, 6], [2, 6]]) {
    expect(await save(seq), String(seq)).toBe(400);
  }
  expect(await save([0, 2], {voice: [ref(2)]})).toBe(400);
  expect((await read()).nodes.at(-1).data.subject.video).toEqual(ref(7));
});

test("主体音视频在设置中试听、递补主图、取消暂存和切换独立视频", async ({ page }) => {
  test.setTimeout(120000);
  const { projectId, read } = await setup(page, "subject_form_90", true);
  await uploadFixture(page, projectId, "侧面.png");
  await page.setViewportSize({width: 1280, height: 720});
  await page.goto("/#/workspace?projectId=" + projectId);
  const button = (name: string) => page.getByRole("button", {name, exact: true});
  const panel = page.getByRole("dialog", {name: "主体设置"});
  const saved = page.getByText("已保存", { exact: true });
  const voice = button("音色");
  const video = button("独立视频");
  const save = button("保存");
  await button("添加主体节点").click();
  await button("添加素材").click();
  await expect(voice).toBeDisabled();
  await page.getByRole("textbox", {name: "主体名称"}).fill("夏禾");
  await page.getByRole("textbox", {name: "主体描述"}).fill("声线轻快");
  await button("添加 正面").click();
  await expect(video).toBeDisabled();
  await button("我上传的").click();
  await button("添加 侧面.png").click();
  await voice.click();
  for (const t of [1.9, 5.1]) await expect(button("添加 样本" + t + ".wav")).toBeDisabled();
  await expect(button("添加 样本5.wav")).toBeEnabled();
  await button("添加 样本2.wav").click();
  const wave = panel.getByRole("slider", {name: "音频波形"});
  await expect(wave).toHaveAttribute("aria-disabled", "false");
  await wave.click();
  await expect.poll(() => panel.locator("audio").evaluate((el: HTMLMediaElement) => el.currentTime)).toBeCloseTo(1, 1);
  await expect(voice).toBeDisabled();
  await expect(save).toBeInViewport({ ratio: 1 });
  await page.screenshot({path: ".tmp/react/subject-voice.png"});
  await save.click();
  await expect(page.getByRole("dialog", {name: "确认添加到画布"})).toContainText("音色");
  await button("确认分享并添加").click();
  await expect(panel).toHaveCount(0);
  await expect(saved).toBeVisible();
  const before = await read();
  expect(before.edges.map((edge: {sourceHandle: string}) => edge.sourceHandle)).toEqual(["image", "image", "audio"]);
  await page.reload();
  async function removeInputs() {
    await button("主体设置").click();
    await button("移除 正面").click();
    await expect(page.getByRole("img", {name: "主图 侧面"})).toBeVisible();
    await button("移除 侧面").click();
    await expect(wave).toHaveAttribute("aria-disabled", "false");
    await expect(panel.getByRole("alert")).toContainText("补充主图");
    await expect(save).toBeDisabled();
    await expect(video).toBeDisabled();
  }
  await removeInputs();
  await button("添加 正面").click();
  await expect(save).toBeEnabled();
  await button("取消").click();
  expect((await read()).nodes).toEqual(before.nodes);
  await button("设置").click();
  await page.getByText("浅色", {exact:true}).click();
  await page.keyboard.press("Escape");
  await removeInputs();
  await page.screenshot({path: ".tmp/react/subject-repair.png"});
  await button("移除音色").click();
  await expect(voice).toBeDisabled();
  await video.click();
  await button("我上传的").click();
  for (const t of [1.9, 15.1]) await expect(button("添加 样本" + t + ".webm")).toBeDisabled();
  await expect(button("添加 样本2.webm")).toBeEnabled();
  await button("添加 样本15.webm").click();
  await expect.poll(() => panel.locator("video").first().evaluate((el: HTMLMediaElement) => el.duration)).toBe(15);
  await expect(button("图片")).toBeDisabled();
  await expect(voice).toBeDisabled();
  await page.screenshot({path: ".tmp/react/subject-video.png"});
  await save.click();
  await button("确认分享并添加").click();
  await expect(panel).toHaveCount(0);
  await expect(saved).toBeVisible();
  const after = await read();
  expect(after.edges).toHaveLength(1);
  expect(after.nodes[1].data).toMatchObject({ label:"夏禾", subject: {
    category:"角色", description:"声线轻快", images:[], video:{sourceId: after.nodes.at(-1).id},
  }});
  expect(after.nodes[1].data.subject.voice).toBeUndefined();
});

test("主体音视频从生成历史使用真实产物音色", async ({page}) => {
  await configuredMember(page, "subject_gen_90");
  const projectId = (await (await page.request.post("/api/workspaces/projects", { data: {name: "试音"} })).json()).data.id;
  await placeFixtures(page, projectId, "试音.json", [await uploadFixture(page, projectId)], true);
  const sample = readFileSync("tests/e2e/react/fixtures/pulse.mp3");
  const provider = createServer((_, res) => {
    res.setHeader("Content-Type", "application/json");
    res.end(JSON.stringify({result: sample.toString("base64")}));
  });
  await new Promise<void>(resolve => provider.listen(0, "127.0.0.1", resolve));
  try {
    const address = provider.address();
    if (!address || typeof address === "string") throw new Error("测试供应商启动失败");
    const source = JSON.stringify({
      id: "sound", label: "试音", baseUrl: "http://127.0.0.1:" + address.port,
      endpoints: {audio: {path: "/sound", b64Path: "result", body: {text:"{{prompt}}"}}},
      models: [{id: "speech", label: "音频", type: "audio"}],
    });
    await expect(await page.request.post("/api/providers/media/add", { data: { source } })).toBeOK();
    const idempotencyKey = crypto.randomUUID();
    await expect(await page.request.post("/api/ai/media/tasks", {data: {
      projectId, idempotencyKey, providerId:"sound", modelId:"speech", mediaType:"audio", prompt:"你好",
    }})).toBeOK();
    const task = async () => (await (await page.request.get("/api/ai/media/tasks/by-key", {
      params:{projectId,idempotencyKey},
    })).json()).data;
    await expect.poll(async () => (await task()).status).toBe("completed");
    expect((await task()).resultAssets[0].durationMs).toBe(4066);
    const button = (name: string) => page.getByRole("button", {name, exact:true});
    await page.goto("/#/workspace?projectId=" + projectId);
    await button("添加主体节点").click();
    await button("添加素材").click();
    await button("添加 夏禾").click();
    await button("音色").click();
    await button("生成历史").click();
    await page.getByRole("dialog", {name: "主体设置"}).getByRole("button", {name:/^添加 /}).click();
    await expect(page.getByRole("slider", {name:"音频波形"})).toHaveAttribute("aria-disabled","false");
    await button("保存").click();
    await page.getByRole("dialog", {name:"确认添加到画布"}).getByRole("button", {name:/^确认/}).click();
    await expect(page.getByText("已保存", {exact:true})).toBeVisible();
    await page.reload();
    await expect(page.getByText(/含音色/)).toBeVisible();
  } finally {
    provider.closeAllConnections();
    provider.close();
  }
});
