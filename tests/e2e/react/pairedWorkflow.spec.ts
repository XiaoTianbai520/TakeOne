import { execFileSync } from "node:child_process";
import { readFileSync, unlinkSync, writeFileSync } from "node:fs";
import { createServer } from "node:http";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { expect, test, type Page } from "../browserTest";
type Locator = import("@playwright/test").Locator;
type Response = import("@playwright/test").Response;
import { editableCanvas } from "./canvasFixture";
import { completed } from "./spliceFixture";
import { configuredMember } from "./account";
import { switchApprovalMode } from "./modelInput";
import { placeFixtures, uploadFixture } from "./placement";
import { chooseOption } from "./selection";

const path = "画布1.json";
const markdown = "/api/workspaces/text/";
const history = "/api/asset-library/generation-history";
const jobs = "/api/compositions";
const placements = "/api/asset-library/placements";
const projectName = "潮汐 · 第一集";
const script = "# 海岸\n01 蓝色海面\n02 帆影远去\n03 晚霞落下\n";
const hidden = "# 初稿\n留待下一集 🌊\n";
const chapter = "# 终章\n远帆驶入晚霞。\n";
const button = (scope: Page | Locator, name: string) => scope.getByRole("button", { name, exact: true });
const dialog = (page: Page, name: string) => page.getByRole("dialog", { name, exact: true });
const shots = ["01", "02", "03"].map((shotNumber, i) => ({
  shotNumber,
  image: { providerId: "studio", modelId: "photo", prompt: ["蓝色海面", "帆影远去", "晚霞落下"][i], parameters: { size: "2K" } },
  video: { providerId: "studio", modelId: "clip", prompt: ["推进海面", "跟拍帆影", "拉远晚霞"][i], parameters: { duration: 5, resolution: "720p" } },
}));

type Member = { page: Page; projectId: number };
type Media = { url: string; resultId: string; version: number; mimeType: string; assetId?: string; durationMs?: number };
type Clip = {nodeId: string; resultId: string; version: number; label: string};
type CanvasNode = {
  id: string;
  type: string;
  data: {
    label: string;
    prompt?: string;
    textPath?: string;
    originalPath?: string;
    outputs?: Record<string, { value: Media }>;
    origin?: string;
  };
};
type Scene = {
  viewport: { x: number; y: number; zoom: number };
  nodes: CanvasNode[];
  edges: { source: string; target: string; id: string }[];
};
type Tool = { name: string; args: object };

async function witness(target: Locator, name: string) {
  if (process.env.PAIRED_WITNESS) await target.screenshot({
    path: join(process.env.PAIRED_WITNESS, name + ".png"), animations: "disabled",
  });
}

function postResponse(page: Page, url: string) {
  return page.waitForResponse(r => r.request().method() === "POST" && new URL(r.url()).pathname === url);
}

async function data(response: Response) {
  expect(response.status(), new URL(response.url()).pathname).toBe(200);
  return (await response.json()).data;
}

async function read({ page, projectId }: Member) {
  const result = await page.request.get("/api/workspaces/files/read", { params: { projectId, path, snapshot: true } });
  expect(result.status()).toBe(200);
  const snapshot: { fileId: string; revision: string; text: string } = (await result.json()).data;
  const doc: Scene = JSON.parse(snapshot.text);
  return { fileId: snapshot.fileId, revision: snapshot.revision, doc };
}

async function bytes({ page, projectId }: Member, path: string) {
  const response = await page.request.get("/api/workspaces/files/read", { params: { projectId, path } });
  expect(response.status()).toBe(200);
  return response.body();
}

async function list({ page, projectId }: Member, origin?: "generated" | "composed") {
  const response = await page.request.get(history, { params: { projectId, ...(origin && { origin }) } });
  expect(response.status()).toBe(200);
  return (await response.json()).data;
}

function find(doc: Scene, id: string) {
  const node = doc.nodes.find(node => node.id === id);
  if (!node) throw new Error("保存的画布缺少预期节点");
  return node;
}

async function theme(page: Page, color: "浅色" | "深色") {
  await button(page, "设置").click();
  const panel = dialog(page, "设置");
  await panel.getByText(color, { exact: true }).click();
  await expect(page.locator("body")).toHaveCSS("color-scheme", color === "浅色" ? "light" : "dark");
  await page.keyboard.press("Escape");
  await expect(panel).toBeHidden();
}

// 仅声明本机供应商。工具由真实对话流调用，所有应用请求都由 BrowserIT 的服务器处理。
async function controlledProvider() {
  const png = execFileSync("ffmpeg", ["-loglevel", "error", "-f", "lavfi", "-i", "color=blue:s=160x90",
    "-frames:v", "1", "-c:v", "png", "-f", "image2pipe", "pipe:1"]);
  const media: object[] = [];
  const writing: string[] = [];
  const chatModels: string[] = [];
  let emptyNextReply = false;
  const received = { script: false, chapter: false, hidden: false };
  let pending: Tool[] = [];
  let serial = 0;
  const server = createServer(async (req, res) => {
    let raw = "";
    req.setEncoding("utf8");
    for await (const chunk of req) raw += chunk;
    if (req.url !== "/v1/chat/completions") {
      media.push({ url: req.url, ...JSON.parse(raw) });
      res.writeHead(req.url === "/draw" ? 200 : 400, { "Content-Type": "application/json" });
      res.end(JSON.stringify({ images: [png.toString("base64")] }));
      return;
    }
    const { model, messages } = JSON.parse(raw);
    chatModels.push(model);
    const last = messages.at(-1);
    if (last.role === "tool") {
      const content = JSON.stringify(last.content);
      received.script ||= content.includes("01 蓝色海面") && content.includes("03 晚霞落下");
      received.chapter ||= content.includes("远帆驶入晚霞。");
    }
    received.hidden ||= raw.includes("留待下一集");
    const request = last.role === "user" || last.role === "tool" ? pending.shift() : undefined;
    if (raw.includes("指定正文")) writing.push(JSON.stringify(last.content));
    const action = request ? {
      tool_calls: [{ index: 0, id: "workflow_" + ++serial, type: "function",
        function: { name: request.name, arguments: JSON.stringify(request.args) } }],
    } : { content: raw.includes("指定正文") ? writing.length === 1 ? "海🌙夜归" : "月夜" : "本轮处理结束。" };
    if (emptyNextReply && "content" in action) {
      action.content = " ";
      emptyNextReply = false;
    }
    res.writeHead(200, { "Content-Type": "text/event-stream" });
    for (const choice of [
      { delta: { role: "assistant", ...action }, finish_reason: null },
      { delta: {}, finish_reason: request ? "tool_calls" : "stop" },
    ]) res.write("data: " + JSON.stringify({
      id: "chatcmpl-workflow", object: "chat.completion.chunk", created: Math.floor(Date.now() / 1000),
      model, choices: [{ index: 0, ...choice }],
    }) + "\n\n");
    res.end("data: [DONE]\n\n");
  });
  await new Promise<void>(resolve => server.listen(0, "127.0.0.1", resolve));
  const address = server.address();
  if (!address || typeof address === "string") throw new Error("未能启动受控供应商");
  const baseUrl = "http://127.0.0.1:" + address.port;
  const source = JSON.stringify({
    id: "studio", label: "片场", baseUrl, endpoints: {
      image: { path: "/draw", b64Path: "images", body: { prompt: "{{prompt}}", n: "{{n}}", size: "{{size}}" } },
      video: { path: "/clip", b64Path: "video", inputFormat: "mediaContent",
        body: { content: "{{mediaContent}}", duration: "{{duration}}", resolution: "{{resolution}}" } },
    },
    models: [
      { id: "photo", label: "底图", type: "image", imageSizes: ["2K"] },
      { id: "clip", label: "短片", type: "video", mode: ["text", ["imageReference:2"]],
        durationResolutionMap: [{ duration: [5, 8], resolution: ["720p"] }] },
    ],
  });
  return {
    media, png, received, writing, chatModels,
    failNextWrite() { emptyNextReply = true; },
    async setup(page: Page, models = [{ id: "studio", label: "测试助手" }]) {
      const settings = { providers: [{
        id: "local", label: "本机受控模型", protocol: "openai-completions", apiUrl: baseUrl + "/v1",
        apiKey: "local-only", enabled: true, models,
      }] };
      expect((await page.request.put("/api/settings/save", { data: { settings } })).status()).toBe(200);
      expect((await page.request.post("/api/providers/media/add", { data: { source } })).status()).toBe(200);
    },
    async send({ page, projectId }: Member, prompt: string, mode: "required" | "autonomous", ...tools: Tool[]) {
      expect(pending).toHaveLength(0);
      if (tools.some(tool => tool.name === "readCanvasText")) {
        received.script = false;
        received.chapter = false;
      }
      pending = tools;
      await page.getByRole("textbox", { name: "消息", exact: true }).fill(prompt);
      const sent = page.waitForRequest(r => r.method() === "POST" && new URL(r.url()).pathname === "/api/agent");
      await button(page, "发送消息").click();
      const body = (await sent).postDataJSON();
      expect(body).toMatchObject({ projectId, approvalMode: mode, canvas: { id: path } });
      expect(body.attachments ?? []).toHaveLength(0);
      if (prompt.includes("只编排")) {
        console.log("[workflow] arrangement", JSON.stringify({ mode, operation: body.operation ?? "omitted" }));
      }
    },
    close() { server.closeAllConnections(); server.close(); },
  };
}
type Provider = Awaited<ReturnType<typeof controlledProvider>>;

async function chooseMarkdown(page: Page, action: string, name: string, text: string) {
  const [chooser] = await Promise.all([page.waitForEvent("filechooser"), button(page, action).click()]);
  await chooser.setFiles({ name, mimeType: "text/markdown", buffer: Buffer.from(text) });
}

async function share(owner: Member, peer: Member) {
  const { page, projectId } = owner;
  await page.goto("/#/workspace?projectId=" + projectId);
  await expect(page.locator("body")).toHaveCSS("color-scheme", "dark");
  const imported = postResponse(page, markdown + "import");
  await chooseMarkdown(page, "上传到画布", "海岸.md", script);
  const { source, original } = await data(await imported);
  await expect(page.getByRole("group", { name: "海岸", exact: true })).toContainText("蓝色海面");
  const before = await read(peer);
  expect(before.fileId).toBe(source.canvas.fileId);
  expect(before.doc.nodes).toHaveLength(1);
  expect(find(before.doc, source.nodeId).data.originalPath).toBe(original.path);
  expect((await bytes(peer, original.path)).toString()).toBe(script);
  await button(page, "打开助手").click();
  await chooseMarkdown(page, "添加附件", "尾声.md", hidden + chapter);
  await expect(page.getByText("仅本人与助手可读")).toBeVisible();
  const preview = async () => {
    await button(page, "分享 尾声.md 到画布").click();
    const select = dialog(page, "分享私人 Markdown 到画布");
    await button(select, "终章").click();
    await button(select, "画布1").click();
    const plan = postResponse(page, markdown + "share/prepare");
    await button(select, "下一步").click();
    const choice = await data(await plan);
    expect(choice.text).toBe(chapter);
    expect(choice.source.range).toEqual({ start: hidden.length, end: (hidden + chapter).length });
    expect(choice.members).toHaveLength(2);
    expect(choice.canvas).toMatchObject({ fileId: before.fileId, path, projectId });
    return choice;
  };
  const confirm = dialog(page, "确认分享到画布");
  const cancelled = await preview();
  const cancel = postResponse(page, markdown + "share/cancel");
  await button(confirm, "取消").click();
  expect((await cancel).status()).toBe(200);
  await expect(confirm).toBeHidden();
  const confirmUrl = markdown + "share/confirm";
  expect((await page.request.post(confirmUrl, { data: { token: cancelled.token, confirm: true } })).status()).toBe(409);
  expect((await read(peer)).doc.nodes).toEqual(before.doc.nodes);
  const plan = await preview();
  for (const field of [projectName, "画布1", "可见成员（2 人）", "选段", "远帆驶入晚霞。"]) {
    await expect(confirm).toContainText(field);
  }
  await expect(confirm).not.toContainText("留待下一集");
  const knownMembers = plan.members.map((member: { username: string }) => member.username);
  expect(knownMembers.sort()).toEqual(["demo_director_121", "demo_editor_121"]);
  for (const name of knownMembers) await expect(confirm).toContainText(name);
  await witness(confirm, "01-dark-share");
  const { range, ...privateSource } = plan.source;
  expect(privateSource.kind).toBe("privateMarkdown");
  const privateRead = () => peer.page.request.post(markdown + "read", { data: privateSource });
  expect((await privateRead()).status()).toBe(404);
  expect((await peer.page.request.post(confirmUrl, { data: { token: plan.token, confirm: true } })).status()).toBe(409);
  expect((await read(peer)).doc.nodes).toEqual(before.doc.nodes);
  const granted = postResponse(page, confirmUrl);
  await button(confirm, "确认分享到画布").click();
  const copy = await data(await granted);
  await expect(confirm).toBeHidden();
  expect((await privateRead()).status()).toBe(404);
  const own = await page.request.post(markdown + "read", { data: privateSource });
  expect((await own.json()).data.text).toBe(hidden + chapter);
  const shared = await read(peer);
  expect(shared.doc.nodes).toHaveLength(2);
  expect(find(shared.doc, copy.nodeId).data.originalPath).toBeUndefined();
  const text = await peer.page.request.post(markdown + "read", { data: copy });
  expect((await text.json()).data.text).toBe(chapter);
  await peer.page.goto(page.url());
  await expect(peer.page.getByRole("group", { name: "尾声", exact: true })).toContainText("远帆驶入晚霞。");
  await theme(peer.page, "浅色");
  await page.reload();
  await expect(page.getByRole("group", { name: "尾声", exact: true })).toContainText("远帆驶入晚霞。");
  return { fileId: before.fileId, source, original, copy };
}

function storyboard(doc: Scene) {
  const pairs = shots.map(({ shotNumber, image, video }) => {
    const [still, motion] = ["图片", "视频"].map(kind => {
      const group = doc.nodes.filter(node => node.data.label === "镜头 " + shotNumber + " " + kind);
      expect(group).toHaveLength(1);
      return group[0];
    });
    expect(still).toMatchObject({ type: "imageNode", data: { ...image, mentions: [] } });
    const prompt = video.prompt + " @" + still.data.label;
    expect(motion).toMatchObject({ type: "videoNode", data: {
      ...video, prompt, mentions: [{ sourceId: still.id, start: video.prompt.length + 1, end: prompt.length }],
    } });
    expect(doc.edges).toContainEqual({ id: expect.any(String), source: still.id, target: motion.id });
    return { image: still.id, video: motion.id };
  });
  expect(doc.nodes.some(n => !["textNode", "imageNode", "videoNode", "audioNode"].includes(n.type))).toBe(false);
  expect(doc.edges).toHaveLength(3);
  return { pairs };
}

async function assistant(page: Page) {
  const panel = page.getByRole("complementary", { name: "AI 对话" });
  if (!await panel.isVisible()) await button(page, "打开助手").click();
  await expect(panel).toBeVisible();
}

async function arrange(owner: Member, provider: Provider, requests: string[], texts: Awaited<ReturnType<typeof share>>) {
  const { page } = owner;
  await assistant(page);
  await expect(button(page, "切换审批模式")).toContainText("需审批");
  let board: ReturnType<typeof storyboard> | undefined;
  for (const mode of ["required", "autonomous"] as const) {
    if (mode === "autonomous") await switchApprovalMode(page, "自主模式");
    const before = await read(owner);
    const prompt = "先读海岸和尾声的正文，只编排三个镜头，每镜一组图片和视频节点，视频引用同镜图片。" +
      (board ? "沿用原节点和原镜号。" : "");
    const reads = [texts.source, texts.copy].map(({ nodeId }) => ({
      name: "readCanvasText", args: { path, canvasFileId: texts.fileId, nodeId },
    }));
    await provider.send(owner, prompt, mode, ...reads, { name: "listMediaModels", args: {} },
      { name: "arrangeStoryboard", args: { shots: board ? board.pairs.map(({ image, video }, index) => ({
        shotNumber: shots[index].shotNumber, imageNodeId: image, videoNodeId: video, image: shots[index].image,
      })) : shots } });
    await expect(button(page, "停止执行")).toBeHidden({ timeout: 30_000 });
    await expect(page.getByRole("region", { name: "生成确认" })).toHaveCount(0);
    const saved = await read(owner);
    expect(saved.revision).not.toBe(before.revision);
    expect(provider.received).toEqual({ script: true, chapter: true, hidden: false });
    expect(saved.doc.nodes).toHaveLength(8);
    expect(saved.doc.edges).toHaveLength(3);
    expect(saved.doc.nodes.filter(n => n.data.outputs)).toHaveLength(0);
    const current = storyboard(saved.doc);
    if (board) expect(current).toEqual(board);
    board = current;
    expect(provider.media).toEqual([]);
    expect(requests).toEqual([]);
    expect((await list(owner)).total).toBe(0);
  }
  await switchApprovalMode(page, "需审批");
  await button(page, "收起助手").click();
  await page.reload();
  await button(page, "适应画布").click();
  for (const shot of shots) for (const kind of ["图片", "视频"]) {
    await expect(page.getByRole("heading", { name: "镜头 " + shot.shotNumber + " " + kind, exact: true })).toBeVisible();
  }
  await expect(page.getByText("等待输入").first()).toBeVisible();
  await expect(page.getByText("生成中")).toHaveCount(0);
  await expect(page.getByText("已保存", { exact: true })).toBeVisible();
  await witness(page.locator("body"), "02-dark-storyboard");
  expect(storyboard((await read(owner)).doc)).toEqual(board);
  expect(requests).toEqual([]);
  expect(provider.media).toEqual([]);
  return board!;
}

type Board = ReturnType<typeof storyboard>;

async function generate(owner: Member, peer: Member, provider: Provider, requests: string[], board: Board) {
  const { image, video } = board.pairs[0];
  const { page, projectId } = owner;
  await assistant(page);
  await expect(button(page, "切换审批模式")).toContainText("需审批");
  const approvedFile = await read(owner);
  await provider.send(owner, "请只生成第 1 镜的图片一张。", "required",
    { name: "generateStoryboard", args: { nodeIds: [image] } });
  const card = page.getByRole("region", { name: "生成确认" });
  await expect(card).toContainText("1 张");
  await expect(card).toContainText("底图");
  await expect(card).toContainText("2K");
  await expect(card.getByLabel("提示词原文")).toHaveJSProperty("textContent", shots[0].image.prompt);
  await witness(card, "03-dark-approval");
  expect(provider.media).toEqual([]);
  expect(requests).toEqual([]);
  expect((await list(peer)).total).toBe(0);
  const answer = postResponse(page, "/api/agent/answer");
  const writes: string[] = [];
  page.on("request", request => {
    if (request.method()==="PUT" && new URL(request.url()).pathname==="/api/workspaces/files/write"
        && request.postData()?.includes('"generation"')) writes.push(request.url());
  });
  const saving = page.waitForResponse(async response => {
    const url = new URL(response.url());
    if (url.pathname!=="/api/workspaces/files/read" || url.searchParams.get("path")!==path ||
        !url.searchParams.has("snapshot") || !response.ok()) return false;
    const snapshot = (await response.json()).data;
    return snapshot.fileId===approvedFile.fileId && snapshot.revision===String(Number(approvedFile.revision)+1);
  });
  await button(card, "确认生成").click();
  const receipt = await answer;
  expect(receipt.status()).toBe(200);
  const decision = receipt.request().postDataJSON();
  expect(decision).toMatchObject({ projectId, decision: "approve" });
  await expect(button(page, "停止执行")).toBeHidden({ timeout: 30_000 });
  expect((await page.request.post("/api/agent/answer", { data: decision })).status()).toBe(404);
  expect(provider.media).toEqual([{ url: "/draw", prompt: "蓝色海面", n: 1, size: "2K" }]);
  const persist = (await (await saving).json()).data;
  expect(writes).toEqual([]);
  const starting = JSON.parse(persist.text).nodes.filter((n: CanvasNode) => "generation" in n.data);
  expect(starting.map((n: CanvasNode) => n.id)).toEqual([image]);
  const idempotencyKey = starting[0].data.generation.key;
  const task = await page.request.get("/api/ai/media/tasks/by-key", { params: { projectId, idempotencyKey } });
  expect(task.status()).toBe(200);
  const { id, status, resultFiles, resultAssets } = (await task.json()).data;
  const requestUrl = "/api/ai/media/requests/"+encodeURIComponent(idempotencyKey);
  const registered = await page.request.get(requestUrl,{params:{projectId}});
  expect((await registered.json()).data).toMatchObject({state:"accepted",taskId:id,fileId:approvedFile.fileId,nodeId:image});
  expect((await peer.page.request.get(requestUrl,{params:{projectId}})).status()).toBe(404);
  expect(status).toBe("completed");
  expect(resultAssets).toHaveLength(1);
  expect(resultFiles).toHaveLength(1);
  const result = { url: resultFiles[0], resultId: resultAssets[0].resultId, version: resultAssets[0].version, mimeType: "image/png" };
  const assetId = resultAssets[0].assetId;
  const saved = await read(peer);
  expect(find(saved.doc, image).data.outputs?.image.value).toMatchObject(result);
  expect(storyboard(saved.doc)).toEqual(board);
  expect(saved.doc.nodes.filter(n => n.data.outputs).map(n => n.id)).toEqual([image]);
  expect(await list(peer, "generated")).toMatchObject({ total: 1, items: [{ id: assetId, mediaType: "image" }] });
  const preview = await page.request.post("/api/ai/media/preview", { data: {
    projectId, mediaType: "video", providerId: "studio", modelId: "clip", duration: 5, resolution: "720p",
    canvasInput: { path, fileId: saved.fileId, revision: saved.revision, nodeId: video },
  } });
  expect(preview.status()).toBe(200);
  expect((await preview.json()).data.fields.images[0].path).toBe(result.url);
  const still = await bytes(peer, result.url);
  expect(still.equals(provider.png)).toBe(true);
  expect(requests).toEqual(["/api/agent/answer"]);
  return { still, result, assetId };
}

// 从成员读回的首镜图片制成静帧短片，第二段独立红片。两段均为普通视频上传。
function clip(still?: Buffer, frames = 720) {
  const input = still
    ? ["-f", "image2pipe", "-framerate", "24", "-i", "pipe:0", "-vf", "loop=loop=-1:size=1:start=0"]
    : ["-f", "lavfi", "-i", "color=red:s=160x90:r=24"];
  return execFileSync("ffmpeg", [
    "-loglevel", "error", ...input, "-frames:v", String(frames), "-c:v", "libx264", "-pix_fmt", "yuv420p",
    "-bf", "0", "-movflags", "+frag_keyframe+empty_moov", "-f", "mp4", "pipe:1",
  ], { input: still });
}

async function roughCut(owner: Member, peer: Member, still: Buffer) {
  const { page, projectId } = owner;
  const footage = [clip(still), clip()];
  const sources = [
    await uploadFixture(page, projectId, "海面定格.mp4", footage[0], "video/mp4"),
    await uploadFixture(page, projectId, "晚霞.mp4", footage[1], "video/mp4"),
  ];
  const current = await read(owner);
  const plan = await page.request.post(placements + "/prepare", { data: {
    projectId, path, expectedFileId: current.fileId, expectedRevision: current.revision,
    sources, idempotencyKey: crypto.randomUUID(),
  } });
  expect(plan.status()).toBe(200);
  const { sharing, token } = (await plan.json()).data;
  expect(sharing).toBe(true);
  const result = await page.request.post(placements, { data: { token, confirm: true } });
  expect(result.status()).toBe(200);
  const ids: string[] = (await result.json()).data.nodeIds;
  expect(ids).toHaveLength(2);
  const { doc, write } = await editableCanvas(page, projectId, path);
  const clips: Clip[] = [];
  for (const [i, id] of ids.entries()) {
    const node = doc.nodes.find((n: CanvasNode) => n.id === id);
    node.position = { x: 100 + i * 380, y: 1100 };
    const { resultId, version, durationMs, url } = node.data.outputs.video.value;
    expect(durationMs).toBe(30_000);
    expect((await bytes(peer, url)).equals(footage[i])).toBe(true);
    clips.push({ nodeId: id, resultId, version, label: node.data.label });
  }
  await write(doc);
  const input = await read(peer);
  expect(input.doc.nodes).toEqual(doc.nodes);
  expect(input.doc.edges).toEqual(current.doc.edges);
  expect((await list(peer, "composed")).total).toBe(0);
  return clips;
}

async function workspace(peer: Member, clips: Clip[], previous?: CanvasNode) {
  const { page } = peer;
  await expect(page.getByRole("heading", { name: clips[0].label, exact: true })).toBeVisible();
  const initial = await read(peer);
  if (previous) expect(find(initial.doc, previous.id)).toEqual(previous);
  // 适应画布会保存视口。以这一次条件写入的回执为准，避免导出时才刷入视口而使预读版本过期。
  const fitted = page.waitForResponse(response => {
    const { pathname, searchParams } = new URL(response.url());
    return response.request().method() === "PUT" && pathname === "/api/workspaces/files/write"
      && searchParams.get("projectId") === String(peer.projectId) && searchParams.get("path") === path;
  });
  await button(page, "适应画布").click();
  const fit = await fitted;
  const guard = new URL(fit.url()).searchParams;
  expect(guard.get("expectedFileId")).toBe(initial.fileId);
  expect(guard.get("expectedRevision")).toBe(initial.revision);
  const saved = await data(fit);
  expect(saved.id).toBe(initial.fileId);
  expect(saved.revision).not.toBe(initial.revision);
  const ready = await read(peer);
  expect(ready).toMatchObject({ fileId: initial.fileId, revision: saved.revision });
  expect(ready.doc.nodes).toEqual(initial.doc.nodes);
  expect(ready.doc.edges).toEqual(initial.doc.edges);
  expect(ready.doc.viewport).not.toEqual(initial.doc.viewport);
  await expect(page.getByText("已保存", { exact: true })).toBeVisible();
  for (const { label } of clips) {
    await page.getByRole("heading", { name: label, exact: true }).click({ modifiers: ["Control"] });
  }
  await button(page, "拼接视频").click();
  const modal = dialog(page, "拼接视频");
  await expect(modal).toContainText("00:00 / 01:00");
  return { modal, receipt: { fileId: saved.id, revision: saved.revision } };
}
const output = { width: 1920, height: 1080, format: "mp4", fps: 30 };

function inspectMovie(content: Buffer, seconds: number) {
  const file = join(tmpdir(), crypto.randomUUID() + ".mp4");
  writeFileSync(file, content, { flag: "wx" });
  try {
    const probe = execFileSync("ffprobe", [
      "-v", "error", "-select_streams", "v:0", "-show_entries", "stream=width,height,avg_frame_rate,duration,nb_frames",
      "-of", "json", file,
    ], { encoding: "utf8" });
    const stream = JSON.parse(probe).streams[0];
    expect(stream).toMatchObject({ width: 1920, height: 1080, avg_frame_rate: "30/1", nb_frames: String(30 * seconds) });
    expect(Number(stream.duration)).toBe(seconds);
    const colors = [0.25, 29.75, 30.25, seconds - 0.25].map(time => {
      const [r, g, b] = execFileSync("ffmpeg", [
        "-loglevel", "error", "-ss", String(time), "-i", file, "-frames:v", "1", "-vf", "crop=4:4:40:40",
        "-pix_fmt", "rgb24", "-f", "rawvideo", "pipe:1",
      ]);
      return b > 200 && r < 40 && g < 40 ? "blue" : r > 200 && b < 40 && g < 40 ? "red" : "other";
    });
    expect(colors).toEqual(["blue", "blue", "red", "red"]);
    console.log("[workflow] export", JSON.stringify({ seconds, colors, frames: stream.nb_frames }));
  } finally {
    unlinkSync(file);
  }
}

async function render(peer: Member, clips: Clip[], seconds: 45 | 60, receipt: { fileId: string; revision: string }) {
  const { page, projectId } = peer;
  const modal = dialog(page, "拼接视频");
  const durationMs = seconds * 1000;
  const before = await read(peer);
  expect({ fileId: before.fileId, revision: before.revision }).toEqual(receipt);
  const posted = postResponse(page, jobs);
  await button(modal, "开始拼接").click();
  const response = await posted;
  const submission = await data(response);
  const payload = response.request().postDataJSON();
  expect(payload).toEqual({
    projectId, canvasPath: path, canvasFileId: before.fileId, canvasRevision: before.revision,
    aspectRatio: "16:9", keepOriginalAudio: true,
    clips: clips.map(({ nodeId, resultId, version }, i) => ({
      nodeId, resultId, version, startMs: 0, endMs: i ? durationMs - 30_000 : 30_000,
    })),
  });
  const key = (await response.request().headerValue("idempotency-key"))!;
  expect(key).toMatch(/^[\w.:-]{8,128}$/);
  expect(submission.replayed).toBe(false);
  const { result, outputAssetId } = await completed(peer, submission.id);
  await expect(modal).toBeHidden({ timeout: 15_000 });
  await expect(page.getByLabel("创作提示词")).toBeVisible();
  await expect(page.getByText("已保存", { exact: true })).toBeVisible();
  const saved = await read(peer);
  expect(BigInt(saved.revision)).toBeGreaterThanOrEqual(BigInt(result.canvasRevision));
  expect(saved.doc.edges).toEqual(before.doc.edges);
  expect(result).toMatchObject({
    ...output, durationMs, canvasPath: path, canvasFileId: before.fileId, canvasRevision: expect.stringMatching(/^\d+$/), assetId: outputAssetId,
    exportedNodeId: expect.any(String),
  });
  const node = find(saved.doc, result.exportedNodeId);
  expect(node).toMatchObject({
    type: "videoNode", data: { origin: "composed", exportJobId: submission.id },
  });
  expect(saved.doc.edges.some(edge => [edge.source, edge.target].includes(node.id))).toBe(false);
  const media = node.data.outputs!.video.value;
  expect(media).toMatchObject({ durationMs, mimeType: "video/mp4", url: expect.stringMatching(/^assets\/canvas-media\//) });
  expect(media).not.toHaveProperty("assetId");
  const content = await bytes(peer, media.url);
  inspectMovie(content, seconds);
  if (seconds === 45) {
    const replay = await page.request.post(jobs, { headers: { "Idempotency-Key": key }, data: payload });
    expect(replay.status()).toBe(200);
    expect((await replay.json()).data).toMatchObject({ id: submission.id, replayed: true, outputAssetId, result });
  }
  return { node, content, id: outputAssetId as string, seconds, key, jobId: submission.id as string };
}

type Movie = Awaited<ReturnType<typeof render>>;

async function prompt(member: Member, node: CanvasNode, value: string, screenshot: string) {
  const { page } = member;
  const panel = page.getByRole("region", { name: node.data.label + " 视频提示词面板", exact: true });
  expect(node.data.origin).toBe("composed");
  const input = panel.getByRole("textbox", { name: "创作提示词", exact: true });
  await expect(input).toHaveValue("");
  await input.fill(value);
  await chooseOption(page, "模型", "短片");
  await chooseOption(page, "时长", "8 秒");
  await button(panel, "更多设置").click();
  await panel.getByText("模型输入预览", { exact: true }).click();
  await expect(panel.getByLabel("模型收到的文字")).toContainText(value);
  await expect.poll(async () => find((await read(member)).doc, node.id).data).toMatchObject({
    prompt: value, providerId: "studio", modelId: "clip", parameters: { duration: 8 }, outputs: node.data.outputs, origin: "composed",
  });
  await witness(panel, screenshot);
}

async function handover(peer: Member, clips: Clip[]) {
  const { page } = peer;
  await page.reload();
  await expect(page.locator("body")).toHaveCSS("color-scheme", "light");
  const { modal, receipt } = await workspace(peer, clips);
  const player = modal.getByLabel("拼接预览");
  await expect.poll(() => player.evaluate((video: HTMLVideoElement) => {
    if (video.readyState < 2) return;
    const context = document.createElement("canvas").getContext("2d")!;
    context.drawImage(video, 0, 0);
    const [r, g, b] = context.getImageData(40, 40, 1, 1).data;
    return { blue: b > 200 && r < 40 && g < 40, seconds: video.duration };
  })).toEqual({ blue: true, seconds: 30 });
  await button(modal, "播放预览").click();
  await expect.poll(() => player.evaluate((video: HTMLVideoElement) => video.currentTime)).toBeGreaterThan(0);
  await button(modal, "暂停预览").click();
  await witness(modal, "04-light-splice");
  expect((await list(peer, "composed")).total).toBe(0);
  await chooseOption(page, "画幅", "16:9");
  const first = await render(peer, clips, 60, receipt);
  await page.reload();
  const { receipt: nextReceipt } = await workspace(peer, clips, first.node);
  await button(modal, clips[1].label).click();
  await modal.getByRole("spinbutton", { name: /终点/ }).fill("15");
  await expect(modal).toContainText("00:45");
  await chooseOption(page, "画幅", "16:9");
  const second = await render(peer, clips, 45, nextReceipt);
  expect(second.id).not.toBe(first.id);
  expect(second.node.id).not.toBe(first.node.id);
  expect(second.jobId).not.toBe(first.jobId);
  expect(second.key).not.toBe(first.key);
  await witness(page.locator("body"), "05-light-export");
  await prompt(peer, second.node, "天色渐暗，灯塔亮起。", "06-light-direct");
  return { first, second };
}

async function openHistory(member: Member, movie: Movie, snapshotId: string) {
  const { page, projectId } = member;
  // 卡片可能先预载 /raw，详情播放器随后直接使用同一份媒体。
  const raw = "/api/asset-library/assets/" + movie.id + "/raw";
  const playback = page.waitForResponse(r => r.request().resourceType() === "media" && new URL(r.url()).pathname === raw);
  await button(page.getByRole("complementary", { name: "节点工具" }), "素材库").click();
  const library = dialog(page, "素材库");
  await button(library, "生成历史").click();
  await button(library, "视频").click();
  await expect(library.getByLabel("来源：合成")).toHaveCount(2);
  const clock = movie.seconds === 60 ? "1:00" : "0:45";
  const lookup = page.waitForResponse(r => new URL(r.url()).pathname === history + "/" + movie.id);
  await library.getByRole("button", { name: /^查看 拼接视频/ }).filter({ has: page.getByText(clock, { exact: true }) }).click();
  const item = await data(await lookup);
  expect(item).toMatchObject({
    id: movie.id, projectId, ...output, origin: "composed", mediaType: "video", durationMs: movie.seconds * 1000,
    canvasFileId: snapshotId, canvasPath: path, exportedNodeId: movie.node.id,  canLocateOnCanvas: true, canRestore: false,
  });
  expect(item.originalPrompt ?? null).toBeNull();
  expect(JSON.stringify(item)).not.toMatch(/"(objectKey|videoClips|audioClips|trimStartMs|inputs)"/);
  const detail = dialog(page, "生成详情");
  for (const field of [clock, "1920 × 1080", "30 fps", "MP4", "视频拼接"]) await expect(detail).toContainText(field);
  await expect(button(detail, "去画布编辑")).toHaveCount(0);
  await expect(button(detail, "定位到画布")).toBeVisible();
  await expect(button(detail, "打开剪辑器")).toHaveCount(0);
  const player = detail.locator("video");
  await expect.poll(() => player.evaluate((video: HTMLVideoElement) => Math.round(video.duration))).toBe(movie.seconds);
  expect(await player.evaluate((video: HTMLVideoElement) => new URL(video.currentSrc).pathname)).toBe(raw);
  await expect.poll(() => player.evaluate((video: HTMLVideoElement) => video.readyState)).toBeGreaterThanOrEqual(2);
  const response = await playback;
  const range = await response.request().headerValue("range");
  const status = response.status();
  const accepts = await response.headerValue("accept-ranges");
  const partial = !!await response.headerValue("content-range");
  console.log("[workflow] player", JSON.stringify({ seconds: movie.seconds, range, status, accepts, partial }));
  expect(range).toMatch(/^bytes=\d+-/);
  expect(status).toBe(206);
  expect(accepts).toBe("bytes");
  expect(partial).toBe(true);
  return { detail, version: item.version as number };
}

async function checkDownload(detail: Locator, movie: Movie) {
  const [download] = await Promise.all([
    detail.page().waitForEvent("download"),
    detail.getByRole("link", { name: "下载", exact: true }).click(),
  ]);
  expect(readFileSync(await download.path()).equals(movie.content)).toBe(true);
}

async function reuse(owner: Member, board: Board, fileId: string, films: { first: Movie; second: Movie }) {
  const { page, projectId } = owner;
  await page.reload();
  await expect(page.locator("body")).toHaveCSS("color-scheme", "dark");
  await expect(button(page, "打开剪辑器")).toHaveCount(0);
  await expect(button(page, "切换画布")).toContainText("画布1");
  const scene = await read(owner);
  expect(scene.fileId).toBe(fileId);
  expect(storyboard(scene.doc)).toEqual(board);
  expect(scene.doc.nodes.filter(n => n.data.origin === "composed").map(n => n.id)).toEqual([
    films.first.node.id, films.second.node.id,
  ]);
  const open = (movie: Movie) => openHistory(owner, movie, fileId);
  const latest = await open(films.second);
  await checkDownload(latest.detail, films.second);
  await button(latest.detail, "定位到画布").click();
  const originalPrompt = page.getByRole("region", { name: films.second.node.data.label + " 视频提示词面板", exact: true });
  await expect(originalPrompt.getByRole("textbox", { name: "创作提示词", exact: true })).toHaveValue("天色渐暗，灯塔亮起。");
  const early = await open(films.first);
  await checkDownload(early.detail, films.first);
  const video = early.detail.locator("video");
  await video.evaluate((v: HTMLVideoElement) => v.play());
  await expect.poll(() => video.evaluate((v: HTMLVideoElement) => v.currentTime)).toBeGreaterThan(0.1);
  await video.evaluate((v: HTMLVideoElement) => v.pause());
  const range = await video.evaluate((v: HTMLVideoElement) => ({
    buffered: v.buffered.length ? v.buffered.end(0) : 0,
    seekable: v.seekable.length ? v.seekable.end(0) : 0,
  }));
  console.log("[workflow] history playback", JSON.stringify(range));
  expect(range.seekable).toBeGreaterThan(31.5);
  // 在历史详情内点击播放器进度条。播放秒数与画面必须同时命中第二镜。
  const seek = early.detail.getByRole("slider", { name: "定位", exact: true });
  await expect(seek).toBeVisible();
  const track = (await seek.boundingBox())!;
  await seek.click({ position: { x: track.width * 31.5 / films.first.seconds, y: track.height / 2 } });
  await expect.poll(() => video.evaluate((v: HTMLVideoElement) => {
    if (v.seeking || v.readyState < 2) return "loading";
    const ctx = document.createElement("canvas").getContext("2d")!;
    ctx.drawImage(v, 0, 0);
    const [r, g, b] = ctx.getImageData(40, 40, 1, 1).data;
    return { second: Math.floor(v.currentTime), red: r > 200 && g < 40 && b < 40 };
  }), { timeout: 5000 }).toEqual({ second: 31, red: true });
  await witness(early.detail, "07-dark-history");
  await button(early.detail, "定位到画布").click();
  await expect(early.detail).toBeHidden();
  await expect(page.getByLabel("创作提示词")).toHaveValue("");
  await witness(page.locator("body"), "08-dark-reopen");
  const before = await read(owner);
  expect(before.doc.nodes).toEqual(scene.doc.nodes);
  // 重开项目再复用历史，要求新文档内重新取得视频分段，不沿用前一个播放器的缓冲。
  await page.reload();
  await expect(button(page, "打开剪辑器")).toHaveCount(0);
  await expect(button(page, "切换画布")).toContainText("画布1");
  const selected = await open(films.first);
  const verifying = postResponse(page, placements + "/prepare");
  const commit = postResponse(page, placements);
  await expect(selected.detail).toContainText("添加后项目成员可见");
  await button(selected.detail, "添加到画布").click();
  const request = await verifying;
  expect(request.request().postDataJSON()).toMatchObject({
    projectId, path, expectedFileId: fileId, sources: [{ id: films.first.id, version: selected.version }],
  });
  expect(request.request().postDataJSON()).not.toHaveProperty("draft");
  const plan = await data(request);
  const submitted = await commit;
  expect(submitted.request().postDataJSON()).toEqual({token:plan.token,confirm:true});
  const placement = await data(submitted);
  expect(placement.nodeIds).toHaveLength(1);
  await expect(selected.detail).toBeHidden();
  const saved = await read(owner);
  const copy = find(saved.doc, placement.nodeIds[0]);
  expect(copy).toMatchObject({ type: "videoNode", data: { origin: "composed" } });
  expect(saved.doc.nodes.filter(n => n.id !== copy.id)).toEqual(before.doc.nodes);
  expect(saved.doc.edges).toEqual(before.doc.edges);
  const media = copy.data.outputs!.video.value;
  expect(media.durationMs).toBe(60_000);
  expect(copy.id).not.toBe(films.first.node.id);
  expect(copy.data).not.toHaveProperty("exportJobId");
  expect(media).toMatchObject(films.first.node.data.outputs!.video.value);
  expect((await bytes(owner, media.url)).equals(films.first.content)).toBe(true);
  await button(page, "画布管理").click();
  await button(page, "定位 " + copy.data.label).click();
  await button(page, "关闭画布管理").click();
  await prompt(owner, copy, "海鸟飞向落日。", "09-dark-copy");
  return copy;
}

async function finalRead(peer: Member, texts: Awaited<ReturnType<typeof share>>, board: Board,
  generated: Awaited<ReturnType<typeof generate>>, films: { first: Movie; second: Movie }, copy: CanvasNode) {
  const { page } = peer;
  await page.reload();
  await expect(button(page, "打开剪辑器")).toHaveCount(0);
  await expect(button(page, "切换画布")).toContainText("画布1");
  await expect(page.getByRole("heading", { name: copy.data.label, exact: true })).toBeVisible();
  const saved = await read(peer);
  expect(saved.fileId).toBe(texts.fileId);
  expect(storyboard(saved.doc)).toEqual(board);
  expect(saved.doc.nodes).toHaveLength(13);
  expect(find(saved.doc, board.pairs[0].image).data.outputs?.image.value).toMatchObject(generated.result);
  expect((await bytes(peer, texts.original.path)).toString()).toBe(script);
  for (const [ref, expected] of [[texts.source, script], [texts.copy, chapter]] as const) {
    const current = { ...ref, canvas: { ...ref.canvas, revision: saved.revision } };
    const readText = await page.request.post(markdown + "read", { data: current });
    expect(readText.status()).toBe(200);
    expect((await readText.json()).data.text).toBe(expected);
  }
  expect(find(saved.doc, copy.id).data).toMatchObject({ prompt: "海鸟飞向落日。", outputs: copy.data.outputs });
  expect((await bytes(peer, copy.data.outputs!.video.value.url)).equals(films.first.content)).toBe(true);
  for (const movie of [films.first, films.second]) {
    expect((await bytes(peer, find(saved.doc, movie.node.id).data.outputs!.video.value.url)).equals(movie.content)).toBe(true);
  }
  expect(await list(peer, "composed")).toMatchObject({
    total: 2, items: [{ id: films.second.id, durationMs: 45_000 }, { id: films.first.id, durationMs: 60_000 }],
  });
  expect(await list(peer, "generated")).toMatchObject({ total: 1, items: [{ id: generated.assetId }] });
  expect((await list(peer)).total).toBe(3);
}

test("同项目双人全链路｜私人选段、分镜审批、接续拼接、成片与历史复用", async ({ page, browser }) => {
  test.setTimeout(240_000);
  const other = await browser.newPage();
  const provider = await controlledProvider();
  const requests: string[] = [];
  try {
    for (const person of [page, other]) person.on("request", request => {
      const route = new URL(request.url()).pathname;
      if (request.method() === "POST" && [jobs, "/api/ai/media/tasks", "/api/agent/answer"].includes(route)) requests.push(route);
    });
    await configuredMember(page, "demo_director_121");
    const editor = await configuredMember(other, "demo_editor_121");
    await provider.setup(page);
    await provider.setup(other);
    const created = await page.request.post("/api/workspaces/projects", { data: { name: projectName } });
    expect(created.status()).toBe(200);
    const projectId: number = (await created.json()).data.id;
    expect((await page.request.post("/api/workspaces/projects/" + projectId + "/members", {
      data: { username: editor.username, role: "editor" },
    })).status()).toBe(200);
    const owner = { page, projectId };
    const peer = { page: other, projectId };
    const texts = await test.step("本人确认私人章节，成员只能读到公开副本", () => share(owner, peer));
    const board = await test.step("两种模式分别只编排三镜头", () => arrange(owner, provider, requests, texts));
    const generated = await test.step("本人授权第一镜一张图，检查下游引用", () => generate(owner, peer, provider, requests, board));
    const clips = await test.step("成员共享两段有独立结果身份的视频", () => roughCut(owner, peer, generated.still));
    const films = await test.step("另一成员接续拼接、导出两版并重放第二次请求", () => handover(peer, clips));
    const copy = await test.step("历史定位、重开、下载与重新添加成片", () => reuse(owner, board, texts.fileId, films));
    await test.step("编辑成员重开后核对同一项目的所有交付", () => finalRead(peer, texts, board, generated, films, copy));
    expect(provider.received.hidden).toBe(false);
    expect(requests).toEqual(["/api/agent/answer", jobs, jobs]);
    expect(provider.media).toEqual([{ url: "/draw", prompt: "蓝色海面", n: 1, size: "2K" }]);
  } finally {
    await other.close();
    provider.close();
  }
});

test("空稿写作先放弃再接受选段建议，重开正文只修改所选 UTF-16 范围", async ({page}) => {
  const provider = await controlledProvider();
  try {
    await configuredMember(page, "author_130");
    await provider.setup(page);
    const created = await page.request.post("/api/workspaces/projects", { data: { name: "写作" } });
    await expect(created).toBeOK();
    const projectId = (await created.json()).data.id;
    await page.goto("/#/workspace?projectId=" + projectId);
    const saves: unknown[] = [];
    page.on("request", request => {
      if (new URL(request.url()).pathname === markdown + "save") saves.push(request.postDataJSON());
    });
    await button(page, "添加文本节点").click();
    await chooseOption(page, "模型", "测试助手");
    await page.getByLabel("创作提示词").fill("写一个开场");
    const first = postResponse(page, markdown + "save");
    const write = button(page, "写作");
    await write.click();
    const source = await data(await first);
    expect(source).toMatchObject({ kind: "canvasText", canvas: { projectId, path }, revision: "1" });
    const body = page.getByText("海🌙夜归", { exact: true });
    await expect(body).toBeVisible();
    const proposal = dialog(page, "修改建议");
    await expect(proposal).toHaveCount(0);
    await page.getByLabel("创作提示词").fill("把月亮换成文字");
    const range = { start: 1, end: 4 };
    for (const action of ["放弃", "接受"]) {
      await expect(write).toBeEnabled();
      const point = await body.evaluate(el => {
        const range = document.createRange();
        range.setStart(el.firstChild!, 1);
        range.setEnd(el.firstChild!, 4);
        const rect = range.getBoundingClientRect();
        return { left: rect.left + 1, right: rect.right - 1, y: rect.top + rect.height / 2 };
      });
      await page.mouse.move(point.left, point.y);
      await page.mouse.down();
      await page.mouse.move(point.right, point.y, { steps: 8 });
      await page.mouse.up();
      expect(await page.evaluate(() => getSelection()?.toString())).toBe("🌙夜");
      const review = postResponse(page, markdown + "suggest");
      await write.click();
      const suggested = (await data(await review)).source;
      expect(suggested).toMatchObject({ range, nodeId: source.nodeId, fileId: source.fileId, revision: source.revision });
      await expect(proposal).toContainText("选段修改");
      await expect(proposal).toContainText("海月夜归");
      expect(saves).toHaveLength(1);
      await witness(proposal, "suggestion-" + action);
      const save = action === "接受" ? postResponse(page, markdown + "save") : undefined;
      await button(proposal, action).click();
      await expect(proposal).toHaveCount(0);
      expect(await page.evaluate(() => getSelection()?.toString())).toBe("");
      if (save) {
        const accepted = await data(await save);
        expect(accepted).toMatchObject({ fileId: source.fileId, revision: "2" });
        const {kind, ...expected} = suggested;
        expect(kind).toBe("canvasText");
        expect(saves[1]).toEqual({ ...expected, text: "月夜" });
      } else {
        await expect(body).toBeVisible();
        expect(saves).toHaveLength(1);
      }
    }
    expect(provider.writing).toHaveLength(3);
    for (const input of provider.writing.slice(1)) {
      expect(input).toContain("🌙夜");
      expect(input).not.toContain("海🌙夜归");
    }
    await page.reload();
    await expect(page.getByText("海月夜归", { exact: true })).toBeVisible();
    expect(saves).toHaveLength(2);
    // 在摘要范围之外选择含代理对的末尾两字，返回后仍按已保存的正文版本发起写作。
    await button(page.getByRole("article"), "编辑正文").click();
    const script = page.getByRole("textbox", { name: "编辑文本内容" });
    await expect(script).toBeFocused();
    await script.press("Control+a");
    const prefix = "岸".repeat(4100) + "海";
    await page.keyboard.insertText(prefix + "🌙夜");
    await script.press("Control+End");
    await script.press("Shift+ArrowLeft");
    await script.press("Shift+ArrowLeft");
    await button(page, "选段写作").click();
    await expect(button(page, "清除写作选段")).toBeVisible();
    const request = postResponse(page, markdown + "suggest");
    await write.click();
    const selected = (await data(await request)).source;
    expect(selected).toMatchObject({ fileId:source.fileId, revision:"3", range:{start:4101,end:4104} });
    expect(provider.writing.at(-1)).toContain("🌙夜");
    expect(provider.writing.at(-1)).not.toContain(prefix);
    await expect(proposal.getByText("月夜",{exact:true})).toBeInViewport({ratio:1});
    const edited = postResponse(page, markdown + "save");
    await button(proposal, "接受").click();
    const latest = await data(await edited);
    const read = await page.request.post(markdown + "read", {data:latest});
    await expect(read).toBeOK();
    expect((await read.json()).data.text).toBe(prefix+"月夜");
    expect(provider.media).toEqual([]);
  } finally { provider.close(); }
});

async function configureWriting(page: Page) {
  const open = async () => {
    await button(page, "设置").click();
    await button(page, "文本模型").click();
    await button(page, "编辑 本机受控模型").click();
  };
  const check = (id: string, name: string) => page.getByRole("group", { name: "写作参考 " + id, exact: true })
    .getByRole("checkbox", { name, exact: true });
  await open();
  for (const type of ["图片", "视频"]) {
    await expect(check("write", type)).not.toBeChecked();
    await check("write", type).press("Space");
  }
  const save = page.waitForResponse(r => r.request().method() === "PUT" && new URL(r.url()).pathname === "/api/settings/save");
  await button(page, "保存修改").click();
  expect((await data(await save)).models).toContainEqual(expect.objectContaining({
    providerId: "local", modelId: "write", writingInputs: ["image", "video"],
  }));
  await page.reload();
  await open();
  for (const type of ["图片", "视频"]) {
    await expect(check("write", type)).toBeChecked();
    await expect(check("plain", type)).not.toBeChecked();
  }
  await dialog(page, "设置").getByText("取消", { exact: true }).click();
  await page.keyboard.press("Escape");
  await expect(dialog(page, "设置")).toBeHidden();
}

async function editEmptyText(page: Page) {
  await button(page, "添加文本节点").click();
  const editor = dialog(page, "编辑正文").getByRole("textbox", { name: "编辑文本内容" });
  const first = postResponse(page, markdown + "save");
  await page.getByText("双击编辑正文，或使用 AI 写作", { exact: true }).dblclick();
  await expect(editor).toBeFocused();
  const empty = await data(await first);
  await button(page, "关闭编辑器").click();
  await expect(editor).toBeHidden();
  await button(page.getByRole("article"), "编辑正文").click();
  await expect(editor).toBeFocused();
  const saved = postResponse(page, markdown + "save");
  await page.keyboard.insertText("海岸入夜");
  await button(page, "关闭编辑器").click();
  const source = await data(await saved);
  expect(source).toMatchObject({ nodeId: empty.nodeId, fileId: empty.fileId, revision: "2" });
  await expect(page.getByText("海岸入夜", { exact: true })).toBeVisible();
  return source;
}

test("图文视频写作按首次提及发送去重原件，切换模型保留输入", async ({ page }) => {
  const provider = await controlledProvider();
  try {
    await configuredMember(page, "vision_130");
    await provider.setup(page, [{ id: "plain", label: "纯文本" }, { id: "write", label: "看图写作" }]);
    const project = await page.request.post("/api/workspaces/projects", { data: { name: "海的夜色" } });
    await expect(project).toBeOK();
    const projectId = (await project.json()).data.id;
    const red = clip(undefined, 24), blue = clip(provider.png, 24);
    const [image, one, two] = await placeFixtures(page, projectId, path, [
      await uploadFixture(page, projectId, "海.png", provider.png),
      await uploadFixture(page, projectId, "镜头1.mp4", red, "video/mp4"),
      await uploadFixture(page, projectId, "镜头2.mp4", blue, "video/mp4"),
    ], true);
    await page.goto("/#/workspace?projectId=" + projectId);
    await configureWriting(page);
    const source = await editEmptyText(page);

    const calls: string[] = [];
    page.on("request", req => {
      const url = new URL(req.url()).pathname;
      if (url === markdown + "suggest" || url === markdown + "save") calls.push(url);
    });
    const panel = page.getByRole("region", { name: /文本提示词面板/ });
    const input = panel.getByRole("textbox", { name: "创作提示词" });
    const submit = button(panel, "写作");
    await chooseOption(page, "模型", "纯文本");
    await input.focus();
    for (const [word, choice] of [["结合", "图片 · 海"], ["、", "视频 · 镜头2"], ["和", "视频 · 镜头1"], ["，写出", "图片 · 海"]]) {
      await page.keyboard.insertText(word);
      await input.press("@");
      await button(panel, choice).click();
    }
    await page.keyboard.insertText("的夜色");
    const prompt = "结合@海、@镜头2和@镜头1，写出@海的夜色";
    await expect(input).toHaveValue(prompt);
    await expect(submit).toBeDisabled();
    for (const name of ["海", "镜头2", "镜头1", "切换模型", "移除"]) {
      await expect(panel.getByRole("alert")).toContainText(name);
    }
    await input.press("Control+Enter");
    await witness(panel, "vision-blocked");
    const preview = postResponse(page, markdown + "preview");
    await chooseOption(page, "模型", "看图写作");
    await expect(input).toHaveValue(prompt);
    await expect(panel.getByRole("button", { name: /移除参考/ })).toHaveCount(3);
    await expect(panel.getByRole("alert")).toHaveCount(0);
    await expect(submit).toBeEnabled();
    await expect(page.getByText("已保存", { exact: true })).toBeVisible();
    const { fileId, revision, doc } = await read({ page, projectId });
    expect(find(doc, source.nodeId).data).toMatchObject({
      providerId: "local", modelId: "write", prompt, mentions: [
        { sourceId: image, start: 2, end: 4 }, { sourceId: two, start: 5, end: 9 },
        { sourceId: one, start: 10, end: 14 }, { sourceId: image, start: 17, end: 19 },
      ],
    });
    expect(calls).toEqual([]);
    expect(provider.chatModels).toEqual([]);
    expect(provider.media).toEqual([]);
    const checked = await preview;
    const expanded = "结合图1、视频1和视频2，写出图1的夜色";
    expect(await data(checked)).toEqual({ prompt:expanded, text:"海岸入夜", media:[
      {sourceId:image,kind:"image",label:"海",number:1},
      {sourceId:two,kind:"video",label:"镜头2",number:1},
      {sourceId:one,kind:"video",label:"镜头1",number:2},
    ] });
    await witness(panel, "vision-ready");
    await button(panel,"更多设置").click();
    await panel.getByText("模型输入预览").press("Enter");
    await expect(panel.getByLabel("写作要求")).toHaveText(expanded);
    await expect(panel.getByLabel("指定正文")).toHaveText("海岸入夜");
    await expect(panel.getByText(/^(图|视频)[12] · /)).toHaveText(["图1 · 海","视频1 · 镜头2","视频2 · 镜头1"]);
    expect(provider.chatModels).toEqual([]);
    await witness(panel,"vision-preview");
    await panel.getByText("模型输入预览").press("Escape");
    const request = postResponse(page, markdown + "suggest");
    await submit.click();
    const response = await request;
    const current = { ...source, canvas: { projectId, path, fileId, revision } };
    expect(checked.request().postDataJSON()).toEqual(response.request().postDataJSON());
    expect(response.request().postDataJSON()).toEqual({ source: current, providerId: "local", modelId: "write", prompt });
    expect(await data(response)).toEqual({ source: current, text: "海🌙夜归" });
    const proposal = dialog(page, "修改建议");
    await expect(proposal).toContainText("海🌙夜归");
    await button(proposal, "放弃").click();
    await expect(proposal).toBeHidden();
    await expect(page.getByText("海岸入夜", { exact: true })).toBeVisible();
    const originalBody = await page.request.post(markdown + "read", { data: current });
    await expect(originalBody).toBeOK();
    expect((await originalBody.json()).data).toMatchObject({ source: current, text: "海岸入夜" });
    expect(calls).toEqual([markdown + "suggest"]);
    expect(provider.chatModels).toEqual(["write"]);
    expect(provider.media).toEqual([]);
    const parts = JSON.parse(provider.writing[0]);
    expect(parts.map((part: { type: string }) => part.type)).toEqual(["text", "image_url", "video_url", "video_url"]);
    expect(parts[0].text).toContain("结合图1、视频1和视频2，写出图1的夜色");
    expect(parts[0].text).toContain("海岸入夜");
    // 上传顺序是红、蓝。两处 @海 共用一张图片，镜头按首次提及倒序送达。
    const media = [provider.png, blue, red].map((original, index) => {
      const part = parts[index + 1];
      const mime = index === 0 ? "image/png" : "video/mp4";
      const url: string = part[part.type].url;
      const prefix = "data:" + mime + ";base64,";
      expect(url.startsWith(prefix)).toBe(true);
      const received = Buffer.from(url.slice(prefix.length), "base64");
      const name = ["海", "镜头2", "镜头1"][index];
      const matches = received.equals(original);
      expect(matches, name + "原件与上传字节一致").toBe(true);
      return { name, mime, bytes: received.length, matches };
    });
    if (process.env.PAIRED_WITNESS) writeFileSync(join(process.env.PAIRED_WITNESS, "vision.json"), JSON.stringify({
      canvasRevision: revision, textRevision: current.revision, calls, models: provider.chatModels,
      prompt, receivedText: parts[0].text, media,
    }, null, 2));

    // 编辑器选段遇到模型失败，调整直接参考后只重试原片段。所有 API 仍由真实服务处理。
    await button(page.getByRole("article").filter({ hasText:"海岸入夜" }),"编辑正文").click();
    const editor = dialog(page,"编辑正文").getByRole("textbox",{ name:"编辑文本内容" });
    await expect(editor).toBeFocused();
    await editor.press("Control+End");
    await editor.press("Shift+ArrowLeft");
    await editor.press("Shift+ArrowLeft");
    await button(page,"选段写作").click();
    await expect(button(page,"清除写作选段")).toBeVisible();
    await expect(submit).toBeEnabled();
    const failed = postResponse(page,markdown+"suggest");
    provider.failNextWrite();
    await submit.click();
    const rejection = await failed;
    expect(rejection.status()).toBe(502);
    const range = { start:2, end:4 };
    expect(rejection.request().postDataJSON().source).toEqual({ ...current, range });
    await expect(panel.getByRole("alert")).toContainText("模型未返回正文");
    const recheck = postResponse(page,markdown+"preview");
    await button(panel,"移除参考 镜头1").click();
    await expect(submit).toBeEnabled();
    const updated = await recheck;
    const revised = await data(updated);
    expect(revised.text).toBe("入夜");
    expect(revised.media.map((item:{sourceId:string}) => item.sourceId)).toEqual([image,two]);
    const next = postResponse(page,markdown+"suggest");
    await submit.click();
    const retry = await next;
    expect(retry.request().postDataJSON()).toEqual(updated.request().postDataJSON());
    const suggestion = await data(retry);
    expect(suggestion.source).toMatchObject({ fileId:current.fileId, revision:current.revision, range });
    expect(provider.writing).toHaveLength(3);
    for (const [index,expected] of [expanded, revised.prompt].entries()) {
      const received = JSON.parse(provider.writing[index+1]);
      expect(received[0].text).toBe("写作要求\n" + expected + "\n指定正文\n入夜");
      expect(received).toHaveLength(index === 0 ? 4 : 3);
    }
    await expect(proposal).toContainText("海岸月夜");
    const saved = postResponse(page,markdown+"save");
    await button(proposal,"接受").click();
    const accepted = await saved;
    const {kind, ...expected} = suggestion.source;
    expect(kind).toBe("canvasText");
    expect(accepted.request().postDataJSON()).toEqual({ ...expected, text:"月夜" });
    const latest = await page.request.post(markdown+"read", { data:await data(accepted) });
    expect((await latest.json()).data.text).toBe("海岸月夜");
    expect(calls).toEqual([markdown+"suggest",markdown+"suggest",markdown+"suggest",markdown+"save"]);
    expect(provider.media).toEqual([]);
  } finally { provider.close(); }
});
