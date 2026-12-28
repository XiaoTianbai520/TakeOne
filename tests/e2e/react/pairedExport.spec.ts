import { execFileSync } from "node:child_process";
import { readFileSync, unlinkSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { expect, test, type Page } from "@playwright/test";
import { configuredMember } from "./account";
import { placeFixtures, uploadFixture } from "./placement";

const path = "两镜.json";
const editorId = "cut";
const editorLabel = "两镜剪辑器";
const jobs = "/api/compositions";
const history = "/api/asset-library/generation-history";
const output = { width: 1280, height: 720, fps: 24, format: "mp4" };

type Canvas = { page: Page; projectId: number };
type Node = {
  id: string;
  type: string;
  position: { x: number; y: number };
  data: {
    label: string;
    origin?: string;
    exportJobId?: string;
    outputs?: Record<string, { value: { url: string; durationMs: number } }>;
  };
};
type Snapshot = { fileId: string; revision: string; text: string };

async function read({ page, projectId }: Canvas): Promise<Snapshot> {
  const response = await page.request.get("/api/workspaces/files/read", { params: { projectId, path, snapshot: true } });
  expect(response.status()).toBe(200);
  return (await response.json()).data;
}

async function write({ page, projectId }: Canvas, snapshot: Snapshot, doc: object) {
  const response = await page.request.put("/api/workspaces/files/write", {
    params: { projectId, path, expectedFileId: snapshot.fileId, expectedRevision: snapshot.revision },
    headers: { "Content-Type": "application/octet-stream" },
    data: Buffer.from(JSON.stringify(doc)),
  });
  expect(response.status(), "条件写入剪辑草稿").toBe(200);
}

function makeClip(color: "blue" | "red", seconds: number) {
  return execFileSync("ffmpeg", [
    "-loglevel", "error", "-f", "lavfi", "-i", "color=c=" + color + ":size=160x90:rate=24",
    "-t", String(seconds), "-c:v", "libx264", "-bf", "0", "-movflags", "+frag_keyframe+empty_moov", "-f", "mp4", "pipe:1",
  ]);
}

function tone(frequency: number) {
  return execFileSync("ffmpeg", [
    "-loglevel", "error", "-f", "lavfi", "-i", "sine=frequency=" + frequency + ":duration=4",
    "-c:a", "libvorbis", "-f", "ogg", "pipe:1",
  ]);
}

function inspectTracks(file: string) {
  // 两条 4 秒音轨分别从第 29 秒和 31 秒开始，听取重叠前、中、后的两个独立频率。
  const pcm = execFileSync("ffmpeg", [
    "-loglevel", "error", "-i", file, "-map", "0:a:0", "-ac", "1", "-ar", "8000", "-f", "s16le", "pipe:1",
  ], { maxBuffer: 2 * 1024 * 1024 });
  function audible(start: number, hz: number) {
    const samples = 1600;
    let x = 0, y = 0;
    for (let i = 0; i < samples; i++) {
      const value = pcm.readInt16LE((start * 8000 + i) * 2) / 32768;
      const phase = 2 * Math.PI * hz * i / 8000;
      x += value * Math.cos(phase);
      y += value * Math.sin(phase);
    }
    return Math.hypot(x, y) * 2 / samples > 0.01;
  }
  const sound = [28.5, 29.5, 31.5, 33.5, 35.5].map(time => [audible(time, 880), audible(time, 660)]);
  expect(sound).toEqual([[false, false], [true, false], [true, true], [false, true], [false, false]]);

  // 30.5、31.5、33.5 秒都是纯红底，只有中间一帧的下部应有白色字幕。
  const strip = execFileSync("ffmpeg", [
    "-loglevel", "error", "-i", file, "-vf", "select='eq(n,732)+eq(n,756)+eq(n,804)',crop=720:160:280:560",
    "-frames:v", "3", "-fps_mode", "passthrough", "-pix_fmt", "gray", "-f", "rawvideo", "pipe:1",
  ]);
  const size = 720 * 160;
  expect(strip.length).toBe(size * 3);
  const subtitles = [0, 1, 2].map(i => strip.subarray(i * size, (i + 1) * size).filter(pixel => pixel > 210).length);
  expect(subtitles[0]).toBe(0);
  expect(subtitles[1]).toBeGreaterThan(60);
  expect(subtitles[2]).toBe(0);
  console.log("[paired-export] tracks", JSON.stringify({ sound, subtitles }));
}

async function prepare(page: Page, seconds: 2 | 30) {
  await configuredMember(page, "export_pair_" + seconds);
  const created = await page.request.post("/api/workspaces/projects", { data: { name: "双镜导出" } });
  expect(created.status()).toBe(200);
  const projectId: number = (await created.json()).data.id;
  const canvas = { page, projectId };
  const blue = await uploadFixture(page, projectId, "海面.mp4", makeClip("blue", seconds), "video/mp4");
  const red = await uploadFixture(page, projectId, "晚霞.mp4", makeClip("red", seconds), "video/mp4");
  const multitrack = seconds === 30;
  const audio = multitrack ? [
    await uploadFixture(page, projectId, "配音.ogg", tone(660), "audio/ogg"),
    await uploadFixture(page, projectId, "背景音.ogg", tone(880), "audio/ogg"),
  ] : [];
  const [blueId, redId, ...audioIds] = await placeFixtures(page, projectId, path, [blue, red, ...audio], true);
  const snapshot = await read(canvas);
  const doc = JSON.parse(snapshot.text);
  doc.viewport = { x: 0, y: 0, zoom: 0.75 };
  const videoClips = [blueId, redId].map((sourceNodeId, i) => {
    const node: Node = doc.nodes.find((node: Node) => node.id === sourceNodeId);
    node.position = { x: 50, y: 40 + i * 380 };
    node.data.label = i === 0 ? "海面" : "晚霞";
    doc.edges.push({ id: "e" + i, source: node.id, target: editorId, sourceHandle: "video", targetHandle: "in" });
    return {
      id: "v" + i, sourceNodeId, sourceName: node.data.label, adoptedVersion: 1,
      adoptedOutputUrl: node.data.outputs!.video.value.url, adoptedMimeType: "video/mp4",
      trimStartSec: 0, trimEndSec: seconds, sourceDurationSec: seconds, volume: 100, muted: false,
    };
  });
  const audioClips = audioIds.map((sourceNodeId, i) => {
    const node: Node = doc.nodes.find((node: Node) => node.id === sourceNodeId);
    node.position = { x: 50 + i * 380, y: 770 };
    const url = node.data.outputs!.audio.value.url;
    doc.edges.push({ id: "sound-" + i, source: node.id, target: editorId, sourceHandle: "audio", targetHandle: "in" });
    return {
      id: "a" + i, sourceNodeId, name: i === 0 ? "配音" : "背景音", trackId: i === 0 ? "voice" : "bgm",
      url, adoptedOutputUrl: url, adoptedVersion: 1, mimeType: "audio/ogg",
      ...(i === 0 ? { linkedClipId: "v1" } : {}), startTimeSec: i === 0 ? 31 : 29,
      offsetFromLinkedSec: i === 0 ? 1 : 0, durationSec: 4, volume: i === 0 ? 80 : 40,
      muted: false, fadeInSec: 0.25, fadeOutSec: 0.25,
    };
  });
  const subtitles = multitrack
    ? [{ id: "caption", text: "晚霞 24", startTimeSec: 31, durationSec: 2, linkedClipId: "v1", offsetFromLinkedSec: 1 }]
    : [];
  doc.nodes.push({
    id: editorId, type: "videoEditorNode", position: { x: 440, y: 40 },
    data: {
      label: editorLabel, draftInitialized: true, videoClips, audioClips, subtitles,
      audioTracks: [
        { id: "voice", name: "A1 配音/对白", kind: "voice" },
        { id: "bgm", name: "A2 背景音乐", kind: "bgm" },
        { id: "sfx", name: "A3 音效", kind: "sfx" },
      ],
      exportSettings: { resolution: "720P", fps: 24, format: "mp4" },
    },
  });
  await write(canvas, snapshot, doc);
  await page.goto("/#/workspace?projectId=" + projectId);
  await page.getByRole("button", { name: "打开剪辑器", exact: true }).click();
  return canvas;
}

function editor(page: Page) {
  return page.getByRole("dialog", { name: editorLabel + " · 全屏剪辑工作区" });
}

async function submit({ page, projectId }: Canvas, durationMs: number) {
  const saved = await read({ page, projectId });
  const response = page.waitForResponse(r => r.request().method() === "POST" && new URL(r.url()).pathname === jobs);
  await editor(page).getByRole("button", { name: "导出成片到画布", exact: true }).click();
  const receipt = await response;
  const request = receipt.request();
  const payload = request.postDataJSON();
  expect(payload).toMatchObject({ projectId, canvasPath: path, editorNodeId: editorId, durationMs, output });
  expect(payload.clips).toHaveLength(2);
  expect(payload).toMatchObject({ canvasFileId: saved.fileId, canvasRevision: saved.revision });
  expect(await request.headerValue("idempotency-key")).toBe(payload.idempotencyKey);
  expect(receipt.status()).toBe(200);
  const job = (await receipt.json()).data;
  expect(job.replayed).toBe(false);
  return { id: job.id as string, payload };
}

async function delivered(canvas: Canvas, id: string) {
  const { page } = canvas;
  const view = editor(page).getByRole("button", { name: "查看画布成片", exact: true });
  await expect(view.or(editor(page).getByRole("alert"))).toBeVisible({ timeout: 120_000 });
  const response = await page.request.get(jobs + "/" + id);
  expect(response.status()).toBe(200);
  const { status, result, outputAssetId, errorCode } = (await response.json()).data;
  expect(status, errorCode).toBe("succeeded");
  await expect(view).toBeVisible();
  const saved = await read(canvas);
  expect(result).toMatchObject({
    ...output, canvasFileId: saved.fileId, canvasRevision: saved.revision, canvasPath: path, assetId: outputAssetId,
  });
  const doc = JSON.parse(saved.text);
  const node: Node = doc.nodes.find((node: Node) => node.id === result.exportedNodeId);
  expect(node).toMatchObject({
    type: "videoNode", data: { origin: "composed", exportJobId: id, composedFromEditorId: editorId },
  });
  expect(node.position.x).toBeGreaterThan(doc.nodes.find((node: Node) => node.id === editorId).position.x);
  expect(doc.edges.filter((edge: { source: string; target: string }) => [edge.source, edge.target].includes(node.id))).toEqual([]);
  const media = node.data.outputs!.video.value;
  expect(media).toMatchObject({ url: expect.stringMatching(/^assets\/canvas-media\//), mimeType: "video/mp4" });
  expect(media).not.toHaveProperty("assetId");
  expect(media.durationMs).toBe(result.durationMs);
  const file = await page.request.get("/api/workspaces/files/read", { params: { projectId: canvas.projectId, path: media.url } });
  expect(file.status()).toBe(200);
  return { node, result, bytes: await file.body() };
}

function frame(file: string, seconds: number) {
  const [r, g, b] = execFileSync("ffmpeg", [
    "-loglevel", "error", "-ss", String(seconds), "-i", file, "-frames:v", "1", "-vf", "crop=4:4:40:40",
    "-pix_fmt", "rgb24", "-f", "rawvideo", "pipe:1",
  ]);
  if (r > 200 && b < 40 && g < 40) return "red";
  if (b > 200 && r < 40 && g < 40) return "blue";
  return r === undefined ? "missing" : "other";
}

function inspect(bytes: Buffer, duration: number, cut: number, tracks = false) {
  // BrowserIT 将临时目录限定在本次测试。文件输入让 FFprobe 和抽帧可以随机定位。
  const file = join(tmpdir(), crypto.randomUUID() + ".mp4");
  writeFileSync(file, bytes, { flag: "wx" });
  try {
    inspectVideo(file, duration, cut);
    if (tracks) inspectTracks(file);
  } finally {
    unlinkSync(file);
  }
}

function inspectVideo(file: string, duration: number, cut: number) {
  const probe = JSON.parse(execFileSync("ffprobe", [
    "-v", "error", "-select_streams", "v:0", "-show_entries", "stream=width,height,avg_frame_rate,duration,nb_frames",
    "-of", "json", file,
  ], { encoding: "utf8" }));
  const stream = probe.streams[0];
  const colors = [frame(file, cut - 0.25), frame(file, cut + 0.25), frame(file, duration - 0.25)];
  console.log("[paired-export] ffprobe", JSON.stringify({ duration, stream, colors }));
  expect.soft(stream).toMatchObject({ width: 1280, height: 720, avg_frame_rate: "24/1", nb_frames: String(duration * 24) });
  expect.soft(Number(stream.duration)).toBe(duration);
  expect.soft(colors).toEqual(["blue", "red", "red"]);
}

type Movie = Awaited<ReturnType<typeof delivered>>;

async function openDetail(canvas: Canvas, movie: Movie, count: number, clock: string) {
  const { page, projectId } = canvas;
  await page.getByRole("button", { name: "素材库", exact: true }).click();
  const library = page.getByRole("dialog", { name: "素材库", exact: true });
  await library.getByRole("button", { name: "生成历史", exact: true }).click();
  await library.getByRole("button", { name: "视频", exact: true }).click();
  await expect(library.getByLabel("来源：合成")).toHaveCount(count);
  // 多次导出的历史可以同名，按真实时长徽标区分，随后再核实历史 ID。
  const detailResponse = page.waitForResponse(r => new URL(r.url()).pathname === history + "/" + movie.result.assetId);
  await library.getByRole("button", { name: /^查看 两镜剪辑器/ }).filter({ has: page.getByText(clock, { exact: true }) }).click();
  const response = await detailResponse;
  expect(response.status()).toBe(200);
  const item = (await response.json()).data;
  expect(item).toMatchObject({
    ...output, id: movie.result.assetId, durationMs: movie.result.durationMs, origin: "composed", projectId,
    canvasPath: path, canvasFileId: movie.result.canvasFileId, exportedNodeId: movie.node.id, sourceEditorNodeId: editorId,
    canLocateOnCanvas: true, canOpenEditor: true, canRestore: false,
  });
  expect(item.exportedAt).toEqual(expect.any(String));
  expect(item.originalPrompt ?? null).toBeNull();
  expect(item.modelLabel ?? null).toBeNull();
  expect(JSON.stringify(item)).not.toMatch(/"(objectKey|videoClips|audioClips|trimStartMs|inputs)"/);
  const detail = page.getByRole("dialog", { name: "生成详情", exact: true });
  for (const field of ["1280 × 720", "24 fps", "MP4", "剪辑器合成", clock]) {
    await expect(detail).toContainText(field);
  }
  await expect(detail).not.toContainText(/原始提示词|模型/);
  await expect(detail.getByRole("button", { name: "去画布编辑" })).toHaveCount(0);
  await expect(detail.getByRole("button", { name: "定位到画布" })).toBeVisible();
  await expect(detail.getByRole("button", { name: "打开剪辑器" })).toBeVisible();
  const [download] = await Promise.all([
    page.waitForEvent("download"),
    detail.getByRole("link", { name: "下载", exact: true }).click(),
  ]);
  expect(readFileSync(await download.path()).equals(movie.bytes)).toBe(true);
  const theme = await page.locator("body").evaluate(body => getComputedStyle(body).colorScheme);
  console.log("[paired-export] history", JSON.stringify({
    theme, name: item.displayName, durationMs: item.durationMs, origin: item.origin, sameDownload: true,
  }));
  return detail;
}

async function checkPrompt(canvas: Canvas, node: Node) {
  const { page } = canvas;
  await expect(page.locator('.react-flow__node[data-id="' + node.id + '"]')).toHaveClass(/selected/);
  const panel = page.getByRole("region", { name: node.data.label + " 视频提示词面板", exact: true });
  await expect(panel.getByLabel("来源：合成")).toBeVisible();
  const prompt = panel.getByRole("textbox", { name: "视频提示词", exact: true });
  await expect(prompt).toHaveValue("");
  await prompt.fill("海面上的灯塔亮起，镜头拉远");
  await expect(prompt).toHaveValue("海面上的灯塔亮起，镜头拉远");
  await panel.getByRole("button", { name: "切换模型输入预览" }).click();
  await expect(panel.getByLabel("行内模型输入预览")).toContainText("海面上的灯塔亮起");
  const doc = JSON.parse((await read(canvas)).text);
  expect(doc.nodes.find((n: Node) => n.id === node.id)).toEqual(node);
  expect(doc.nodes.filter((n: Node) => n.type === "videoGenerationNode")).toHaveLength(0);
}

test("真实导出短片｜蓝红各两秒，画布输出侧交付四秒成片", async ({ page }) => {
  test.setTimeout(150_000);
  const actions: string[] = [];
  page.on("request", request => {
    const route = new URL(request.url()).pathname;
    if (request.method() === "POST" && [jobs, "/api/ai/media/tasks"].includes(route)) actions.push(route);
  });
  const canvas = await prepare(page, 2);
  const first = await submit(canvas, 4000);
  const movie = await delivered(canvas, first.id);
  inspect(movie.bytes, 4, 2);
  expect(movie.result.durationMs).toBe(4000);
  await editor(page).getByRole("button", { name: "返回画布", exact: true }).click();
  const detail = await openDetail(canvas, movie, 1, "0:04");
  await detail.getByRole("button", { name: "定位到画布" }).click();
  await checkPrompt(canvas, movie.node);
  await openDetail(canvas, movie, 1, "0:04");
  expect(actions).toEqual([jobs]);
  console.log("[paired-export] located original node; edited prompt and previewed without generation");
});

// Chromium 仅在服务器已发回真实成功响应后断开本次连接。浏览器没有收到作业身份，重试必须复用原键。
async function loseReceipt({ page }: Canvas) {
  const cdp = await page.context().newCDPSession(page);
  try {
    await cdp.send("Fetch.enable", { patterns: [{ urlPattern: new URL(jobs, page.url()).href, requestStage: "Response" }] });
    const receipt = new Promise<{ id: string; replayed: boolean }>((resolve, reject) => {
      cdp.once("Fetch.requestPaused", async event => {
        try {
          expect(event.request.method).toBe("POST");
          expect(event.responseStatusCode).toBe(200);
          const { requestId } = event;
          const response = await cdp.send("Fetch.getResponseBody", { requestId });
          const body = response.base64Encoded ? Buffer.from(response.body, "base64").toString("utf8") : response.body;
          await cdp.send("Fetch.failRequest", { requestId, errorReason: "ConnectionReset" });
          resolve(JSON.parse(body).data);
        } catch (error) {
          reject(error);
        }
      });
    });
    const [lost, request] = await Promise.all([
      receipt,
      page.waitForRequest(r => new URL(r.url()).pathname === jobs && r.method() === "POST"),
      editor(page).getByRole("button", { name: "导出成片到画布", exact: true }).click(),
    ]);
    await expect(editor(page).getByRole("button", { name: "重试导出" })).toBeVisible();
    expect(lost.replayed).toBe(false);
    const payload = request.postDataJSON();
    expect(await request.headerValue("idempotency-key")).toBe(payload.idempotencyKey);
    return { id: lost.id, payload };
  } finally {
    await cdp.detach();
  }
}

async function retryAfterDelivery(canvas: Canvas, lost: Awaited<ReturnType<typeof loseReceipt>>) {
  const { page } = canvas;
  // 等作业已落到最新画布，再点重试。此时原版本必定落后。
  const query = async () => {
    const response = await page.request.get(jobs + "/" + lost.id);
    expect(response.status()).toBe(200);
    return (await response.json()).data;
  };
  await expect.poll(async () => (await query()).status, { timeout: 120_000 }).not.toMatch(/queued|running/);
  const completed = await query();
  expect(completed.status).toBe("succeeded");
  const notice = editor(page).getByRole("alert", { name: "导出结果待确认" });
  await expect(notice).toContainText("暂时无法确认导出结果");
  await expect(notice).not.toContainText(/未新增|导出失败/);
  await expect(editor(page).getByRole("button", { name: "导出成片到画布", exact: true })).toBeDisabled();
  expect(completed.result.canvasRevision).not.toBe(lost.payload.canvasRevision);
  const retry = page.waitForResponse(r => r.request().method() === "POST" && new URL(r.url()).pathname === jobs);
  await editor(page).getByRole("button", { name: "重试导出", exact: true }).click();
  const replay = await retry;
  expect(replay.status()).toBe(200);
  expect(await replay.request().headerValue("idempotency-key")).toBe(lost.payload.idempotencyKey);
  expect(replay.request().postDataJSON()).toEqual(lost.payload);
  expect((await replay.json()).data).toMatchObject({ id: lost.id, replayed: true, result: completed.result });
  return delivered(canvas, lost.id);
}

async function setTheme(page: Page, theme: "浅色" | "深色") {
  await page.getByRole("button", { name: "设置", exact: true }).click();
  const settings = page.getByRole("dialog", { name: "设置", exact: true });
  await settings.getByText(theme, { exact: true }).click();
  await expect(page.locator("body")).toHaveCSS("color-scheme", theme === "浅色" ? "light" : "dark");
  await page.keyboard.press("Escape");
  await expect(settings).toBeHidden();
}

test("真实导出长片｜60 秒剪至 45 秒，第二次丢失回包后原键重试只留两份", async ({ page }) => {
  test.setTimeout(300_000);
  const canvas = await prepare(page, 30);
  const modal = editor(page);
  await expect(modal).toContainText("草稿 1:00");
  const first = await submit(canvas, 60_000);
  const original = await delivered(canvas, first.id);
  expect(original.result.durationMs).toBe(60_000);
  inspect(original.bytes, 60, 30, true);
  expect(first.payload.audio).toMatchObject([
    { startMs: 31_000, durationMs: 4000, volume: 0.8, fadeInMs: 250, fadeOutMs: 250 },
    { startMs: 29_000, durationMs: 4000, volume: 0.4, fadeInMs: 250, fadeOutMs: 250 },
  ]);
  expect(first.payload.subtitles).toMatchObject([{ startMs: 31_000, durationMs: 2000, text: "晚霞 24" }]);

  await modal.getByRole("button", { name: "视频片段 晚霞", exact: true }).click();
  const trim = modal.getByRole("slider", { name: "出点裁剪" });
  for (let i = 0; i < 5; i++) await trim.press("PageDown");
  await expect(modal).toContainText("草稿 0:45");
  const lost = await loseReceipt(canvas);
  expect(lost.id).not.toBe(first.id);
  expect(lost.payload.idempotencyKey).not.toBe(first.payload.idempotencyKey);
  expect(lost.payload).toMatchObject({ durationMs: 45_000, output, canvasFileId: first.payload.canvasFileId });
  expect(lost.payload.clips).toMatchObject([{ durationMs: 30_000 }, { startMs: 30_000, durationMs: 15_000 }]);
  const edited = await retryAfterDelivery(canvas, lost);
  expect(edited.result.durationMs).toBe(45_000);
  inspect(edited.bytes, 45, 30, true);

  const doc = JSON.parse((await read(canvas)).text);
  const movies = doc.nodes.filter((node: Node) => node.data.origin === "composed");
  expect(movies).toEqual([original.node, edited.node]);
  expect(original.node.id).not.toBe(edited.node.id);
  expect(original.result.assetId).not.toBe(edited.result.assetId);
  const params = { projectId: canvas.projectId, mediaType: "video" };
  const generated = await page.request.get(history, { params: { ...params, origin: "generated" } });
  expect(generated.status()).toBe(200);
  expect((await generated.json()).data).toMatchObject({ total: 0, items: [] });
  const listed = await page.request.get(history, { params: { ...params, origin: "composed" } });
  expect(listed.status()).toBe(200);
  const { total, items } = (await listed.json()).data;
  expect(total).toBe(2);
  expect(items).toMatchObject([
    { id: edited.result.assetId, durationMs: 45_000, origin: "composed" },
    { id: original.result.assetId, durationMs: 60_000, origin: "composed" },
  ]);
  console.log("[paired-export] 2 jobs, 2 nodes, 2 histories, second receipt lost then replayed");
  await modal.getByRole("button", { name: "查看画布成片" }).click();
  await expect(page.locator('.react-flow__node[data-id="' + edited.node.id + '"]')).toHaveClass(/selected/);
  const initial = await page.locator("body").evaluate(body => getComputedStyle(body).colorScheme);
  expect(initial).toBe("dark");
  const current = await openDetail(canvas, edited, 2, "0:45");
  await current.getByRole("button", { name: "关闭详情" }).click();
  await page.getByRole("button", { name: "关闭素材库" }).click();
  try {
    await setTheme(page, "浅色");
    const detail = await openDetail(canvas, original, 2, "1:00");
    await detail.getByRole("button", { name: "打开剪辑器" }).click();
    await expect(modal).toContainText("草稿 0:45");
  } finally {
    await page.reload();
    await setTheme(page, "深色");
    await expect(page.locator("body")).toHaveCSS("color-scheme", initial);
  }
});
