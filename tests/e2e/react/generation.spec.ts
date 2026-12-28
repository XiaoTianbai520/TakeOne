import { chooseOption } from "./selection";
import { createServer, type ServerResponse } from "node:http";
import { expect, test, type Page } from "@playwright/test";
import { configuredMember } from "./account";

const pixel = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=";

test("批量生成 16、17、100 张均保留全部候选与历史", async ({ page }) => {
  test.setTimeout(180000);
  const counts: number[] = [];
  const provider = createServer(async (req, res) => {
    let raw = "";
    for await (const chunk of req) raw += chunk;
    const { n } = JSON.parse(raw);
    counts.push(n);
    res.setHeader("Content-Type", "application/json");
    res.end(JSON.stringify({ images: Array(n).fill(pixel) }));
  });
  await new Promise<void>(resolve => provider.listen(0, "127.0.0.1", resolve));
  try {
    const address = provider.address();
    if (!address || typeof address === "string") throw new Error("测试供应商启动失败");
    await configuredMember(page, "batch_87");
    const source = JSON.stringify({
      id: "batch", label: "批量", baseUrl: "http://127.0.0.1:" + address.port,
      endpoints: { image: { path: "/create", b64Path: "images", body: { prompt: "{{prompt}}", n: "{{n}}" } } },
      models: [{ id: "series", label: "组图", type: "image", mode: ["text"] }],
    });
    await expect(await page.request.post("/api/providers/media/add", { data: { source } })).toBeOK();
    for (const n of [16, 17, 100]) {
      const created = await page.request.post("/api/workspaces/projects", { data: { name: "组图" + n } });
      const projectId = (await created.json()).data.id;
      const idempotencyKey = crypto.randomUUID();
      const data = { projectId, idempotencyKey, mediaType: "image", providerId: "batch", modelId: "series", prompt: "海岸", n };
      await expect(await page.request.post("/api/ai/media/tasks", { data })).toBeOK();
      await expect.poll(async () => {
        const response = await page.request.get("/api/ai/media/tasks/by-key", { params: { projectId, idempotencyKey } });
        const task = (await response.json()).data;
        return [task.status, task.resultFiles?.length];
      }, { timeout: 60000 }).toEqual(["completed", n]);
      const history = await page.request.get("/api/asset-library/generation-history", { params: { projectId } });
      expect((await history.json()).data.total).toBe(n);
    }
    expect(counts).toEqual([16, 17, 100]);
  } finally {
    provider.closeAllConnections();
    provider.close();
  }
});

test("画布文生图预览、重放、刷新、候选和主动重试", async ({ page, browser }) => {
  test.setTimeout(90000);
  const calls: unknown[] = [];
  let pending: ServerResponse | undefined;
  const provider = createServer(async (req, res) => {
    let raw = "";
    for await (const chunk of req) raw += chunk;
    calls.push(JSON.parse(raw));
    res.setHeader("Content-Type", "application/json");
    if (calls.length === 1) pending = res;
    else if (calls.length === 2) res.writeHead(422).end("{}");
    else res.end(JSON.stringify({ images: [pixel] }));
  });
  await new Promise<void>(resolve => provider.listen(0, "127.0.0.1", resolve));
  try {
    const address = provider.address();
    if (!address || typeof address === "string") throw new Error("测试供应商启动失败");
    await configuredMember(page, "canvas_image_84");
    const source = JSON.stringify({
      id: "sketch", label: "场景", baseUrl: "http://127.0.0.1:" + address.port,
      endpoints: { image: { path: "/create", b64Path: "images", body: {
        prompt: "{{prompt}}", n: "{{n}}", size: "{{size}}", ratio: "{{ratio}}",
      } } },
      models: [{ id: "v1", label: "绘图", type: "image", mode: ["text"], imageSizes: ["1K", "2K"], imageRatios: ["1:1", "16:9"] }],
    });
    await expect(await page.request.post("/api/providers/media/add", { data: { source } })).toBeOK();
    const created = await page.request.post("/api/workspaces/projects", { data: { name: "分镜" } });
    const projectId = (await created.json()).data.id;
    await page.setViewportSize({ width: 1280, height: 720 });
    await page.goto("/#/workspace?projectId=" + projectId);
    let submissions = 0;
    page.on("request", req => { if (req.method() === "POST" && req.url().endsWith("/api/ai/media/tasks")) submissions++; });
    const button = (name: string) => page.getByRole("button", { name, exact: true });
    const saved = () => expect(page.getByText("已保存", { exact: true })).toBeVisible();
    await button("添加图片生成节点").click();
    await button("编辑图片生成").click();
    await chooseOption(page, "生成模型", "绘图 · 场景");
    const generate = button("生成图片");
    await expect(generate).toBeDisabled();
    const prompt = "  车站 @夏禾，\n夜色 #1 <图片 1>  ".repeat(120);
    await page.getByLabel("原始提示词").fill(prompt);
    await chooseOption(page, "分辨率", "2K");
    await chooseOption(page, "画面比例", "16:9");
    const count = page.getByLabel("请求张数");
    await count.fill("101");
    await expect(generate).toBeDisabled();
    await count.fill("4");
    await page.getByText("模型输入预览").click();
    await expect(page.getByLabel("模型收到的文字")).toHaveJSProperty("textContent", prompt);
    expect(submissions).toBe(0);
    const post = page.waitForRequest(req => req.method() === "POST" && req.url().endsWith("/api/ai/media/tasks"));
    await generate.click();
    const request = await post;
    const data = request.postDataJSON();
    await expect.poll(() => calls).toEqual([{ prompt, n: 4, ratio: "16:9", size: "2K" }]);
    const replay = await page.request.post("/api/ai/media/tasks", { data });
    await expect(replay).toBeOK();
    expect((await page.request.post("/api/ai/media/tasks", { data: { ...data, n: 3 } })).status()).toBe(409);
    await page.getByLabel("原始提示词").fill("新镜头");
    await page.keyboard.press("Escape");
    await saved();
    await page.reload();
    await expect(page.getByText(/生成中/)).toBeVisible();
    const peer = await browser.newPage();
    try {
      const colleague = await configuredMember(peer, "shared_image_84");
      await expect(await page.request.post("/api/workspaces/projects/" + projectId + "/members", {
        data: { username: colleague.username },
      })).toBeOK();
      await page.goto("about:blank");
      const { path, nodeId } = data.canvasInput;
      const snapshot = await peer.request.get("/api/workspaces/files/read", { params: { projectId, path, snapshot: true } });
      const { fileId } = (await snapshot.json()).data;
      const params = { projectId, nodeId, path, fileId };
      const endpoint = "/api/ai/media/tasks/shared-result";
      expect((await peer.request.get("/api/ai/media/tasks/by-key", {
        params: { projectId, idempotencyKey: data.idempotencyKey },
      })).status()).toBe(404);
      const running = await peer.request.get(endpoint, { params });
      await expect(running).toBeOK();
      expect((await running.json()).data).toEqual({ status: "running", mediaType:"image" });
      expect((await peer.request.get(endpoint, { params: { ...params, nodeId:"other" } })).status()).toBe(404);
      expect((await peer.request.get(endpoint, { params: { ...params, fileId:crypto.randomUUID() } })).status()).toBe(409);
      pending!.end(JSON.stringify({ images: Array(4).fill(pixel) }));
      const result = async () => (await (await peer.request.get(endpoint,{params})).json()).data;
      await expect.poll(async () => (await result()).status).toBe("completed");
      expect(Object.keys(await result()).sort()).toEqual(["mediaType","resultAssets","resultFiles","status"]);
      await peer.goto("/#/workspace?projectId=" + projectId);
      await expect(peer.getByRole("img", {name:"图片生成"})).toBeVisible();
      await expect.poll(async () => (await (await peer.request.get("/api/workspaces/files/read", {
        params:{projectId,path},
      })).json()).nodes[0].data.candidates?.length).toBe(4);
      expect((await peer.request.get(endpoint, { params })).status()).toBe(404);
    } finally { await peer.close(); }
    await page.goto("/#/workspace?projectId=" + projectId);
    await button("编辑图片生成").click();
    const candidate = button("选择候选 3");
    await expect(candidate).toBeVisible();
    await candidate.click();
    await expect(candidate).toHaveAttribute("aria-pressed", "true");
    await page.screenshot({ path: ".tmp/react/image-generation.png", animations: "disabled" });
    await page.keyboard.press("Escape");
    await saved();
    await page.reload();
    await expect.poll(() => page.getByRole("img", {name: "图片生成"}).evaluate((img: HTMLImageElement) => img.naturalWidth)).toBe(1);
    await button("素材库").click();
    await button("生成历史").click();
    const history = page.getByRole("region", { name: "生成历史" });
    await expect(history.getByRole("article")).toHaveCount(4);
    await history.getByRole("button", { name: /^查看 / }).nth(2).click();
    const detail = page.getByRole("dialog", { name: "生成详情" });
    await expect(detail.getByLabel("提示词原文")).toHaveJSProperty("textContent", prompt);
    for (const text of ["绘图", "2K", "16:9", "分镜"]) {
      await expect(detail.getByText(text, { exact: true })).toHaveCount(1);
    }
    await page.context().grantPermissions(["clipboard-read", "clipboard-write"]);
    await button("复制提示词").click();
    await expect(detail.getByRole("status")).toHaveText("已复制");
    expect(await page.evaluate(async () => (await navigator.clipboard.readText()).replaceAll("\r\n", "\n"))).toBe(prompt);
    await page.screenshot({ path: ".tmp/react/history.png", animations: "disabled" });
    await button("关闭详情").click();
    await expect(history.getByRole("article")).toHaveCount(4);
    await button("关闭素材库").click();
    await button("编辑图片生成").click();
    await expect(candidate).toHaveAttribute("aria-pressed", "true");
    await expect(page.getByLabel("原始提示词")).toHaveValue("新镜头");
    expect(calls).toHaveLength(1);
    expect(submissions).toBe(1);
    await count.fill("1");
    await generate.click();
    await expect(button("重试生成")).toBeVisible();
    expect(calls).toHaveLength(2);
    await button("重试生成").click();
    await expect(generate).toBeEnabled();
    await expect(candidate).toHaveCount(0);
    expect(calls.slice(1)).toEqual(Array(2).fill({ prompt: "新镜头", n: 1, size: "2K", ratio: "16:9" }));
    expect(submissions).toBe(3);
  } finally {
    provider.closeAllConnections();
    provider.close();
  }
});

test("画布文生图菜单创建、浅色预览、丢失响应后按项目恢复", async ({ page }) => {
  const calls: string[] = [];
  const provider = createServer(async (req, res) => {
    let raw = "";
    for await (const chunk of req) raw += chunk;
    calls.push(raw);
    res.setHeader("Content-Type", "application/json");
    res.end(JSON.stringify({ images: [pixel] }));
  });
  await new Promise<void>(resolve => provider.listen(0, "127.0.0.1", resolve));
  try {
    const address = provider.address();
    if (!address || typeof address === "string") throw new Error("测试供应商启动失败");
    await configuredMember(page, "canvas_recover_84");
    const source = JSON.stringify({
      id: "solo", label: "独幅", baseUrl: "http://127.0.0.1:" + address.port,
      endpoints: { image: { path: "/create", b64Path: "images", body: { text: "{{prompt}}", size: "{{size}}" } } },
      models: [{ id: "solo", label: "单图", type: "image", imageSizes: ["1K"] }],
    });
    await expect(await page.request.post("/api/providers/media/add", { data: { source } })).toBeOK();
    async function create(name: string) {
      const response = await page.request.post("/api/workspaces/projects", { data: { name } });
      return (await response.json()).data.id;
    }
    const projectId = await create("车站");
    const other = await create("森林");
    const url = "/api/ai/media/tasks";
    const valid = { providerId: "solo", modelId: "solo", mediaType: "image", prompt: "光", projectId };
    for (const bad of [{ size: "4K" }, { size: [] }, { n: 2 }, { n: 1.5 }, { prompt: "\n " }]) {
      expect((await page.request.post(url, { data: { ...valid, ...bad } })).status()).toBe(400);
    }
    expect(calls).toHaveLength(0);
    await page.setViewportSize({ width: 1280, height: 720 });
    await page.goto("/#/workspace?projectId=" + projectId);
    const button = (name: string) => page.getByRole("button", { name, exact: true });
    await button("设置").click();
    await page.getByText("浅色", { exact: true }).click();
    await expect(page.locator("body")).toHaveCSS("color-scheme", "light");
    await page.keyboard.press("Escape");
    await expect(page.getByRole("dialog")).toHaveCount(0);
    await page.getByLabel("画布", { exact: true }).dblclick({ position: { x: 460, y: 300 } });
    await page.getByRole("menuitem", { name: "图片生成" }).click();
    await button("编辑图片生成").click();
    await chooseOption(page, "生成模型", "单图 · 独幅");
    await expect(page.getByLabel("请求张数")).toBeDisabled();
    await page.getByLabel("原始提示词").fill("光");
    await page.getByText("模型输入预览").click();
    await expect(button("生成图片")).toBeInViewport({ ratio: 1 });
    await page.screenshot({ path: ".tmp/react/image-generation-light.png", animations: "disabled" });
    await page.route("**/api/ai/media/tasks", async route => {
      await route.fetch();
      await route.abort("connectionreset");
    });
    const submitted = page.waitForRequest(req => req.url().endsWith(url));
    await button("生成图片").click();
    const data = (await submitted).postDataJSON();
    const result = page.getByRole("img", { name: "当前结果" });
    await expect(result).toBeVisible();
    const lookup = (id: number) => page.request.get(url + "/by-key", {
      params: { projectId: id, idempotencyKey: data.idempotencyKey },
    });
    const recovered = await lookup(projectId);
    await expect(recovered).toBeOK();
    const status = (await recovered.json()).data;
    expect(status.status).toBe("completed");
    expect(status.requestPayload).toBeUndefined();
    expect(status.workflowDefinitionSnapshot).toBeUndefined();
    expect((await lookup(other)).status()).toBe(404);
    expect((await page.request.post(url, { data: { ...data, projectId: other } })).status()).toBe(409);
    expect(calls.map(raw => JSON.parse(raw))).toEqual([{ text: "光", size: "1K" }]);
  } finally {
    provider.closeAllConnections();
    provider.close();
  }
});

async function withCandidateProject(
  page: Page,
  name: string,
  verify: (fixture: { projectId: number; owner: number; path: string; fileId: string; revision: string; calls: number[] }) => Promise<void>,
) {
  const { id: owner } = await configuredMember(page, name);
  const created = await page.request.post("/api/workspaces/projects", { data: { name: "候选切换" } });
  const projectId = (await created.json()).data.id;
  const path = "候选.json";
  const scene = {
    toonflowCanvas: true,
    viewport: { x: 0, y: 0, zoom: 1 },
    nodes: [
      {
        id: "img1",
        type: "imageGenerationNode",
        position: { x: 80, y: 120 },
        data: {
          label: "镜头 01 图片",
          model: JSON.stringify(["shots", "still"]),
          prompt: "海面",
          n: 4,
          mentions: [],
          fileInputs: [],
        },
      },
      {
        id: "vid1",
        type: "videoGenerationNode",
        position: { x: 440, y: 120 },
        data: {
          label: "镜头 01 视频",
          prompt: "推镜",
          mentions: [],
          fileInputs: [{ sourceId: "img1", role: "参考图" }],
        },
      },
    ],
    edges: [
      { id: "e1", source: "img1", target: "vid1", sourceHandle: "image", targetHandle: "in" },
    ],
  };
  const createdCanvas = await page.request.put("/api/workspaces/files/write", {
    params: { projectId, path, exclusive: true },
    headers: { "Content-Type": "application/octet-stream" },
    data: Buffer.from(JSON.stringify(scene)),
  });
  expect(createdCanvas.status()).toBe(200);
  const { id: fileId, revision } = (await createdCanvas.json()).data;
  const calls: number[] = [];
  const provider = createServer(async (req, res) => {
    let raw = "";
    for await (const chunk of req) raw += chunk;
    const { n } = JSON.parse(raw);
    calls.push(n);
    res.setHeader("Content-Type", "application/json");
    res.end(JSON.stringify({ images: Array(n).fill(pixel) }));
  });
  await new Promise<void>(resolve => provider.listen(0, "127.0.0.1", resolve));
  try {
    const address = provider.address();
    if (!address || typeof address === "string") throw new Error("测试供应商启动失败");
    const source = JSON.stringify({
      id: "shots", label: "分镜", baseUrl: "http://127.0.0.1:" + address.port,
      endpoints: { image: { path: "/create", b64Path: "images", body: { prompt: "{{prompt}}", n: "{{n}}" } } },
      models: [{ id: "still", label: "底图", type: "image", mode: ["text"] }],
    });
    await expect(await page.request.post("/api/providers/media/add", { data: { source } })).toBeOK();
    await verify({ projectId, owner, path, fileId, revision, calls });
  } finally {
    provider.closeAllConnections();
    provider.close();
  }
}

async function fourCandidateResults(page: Page, projectId: number, idempotencyKey: string): Promise<string[]> {
  const lookup = async () => {
    const task = await page.request.get("/api/ai/media/tasks/by-key", { params: { projectId, idempotencyKey } });
    expect(task.status()).toBe(200);
    return (await task.json()).data;
  };
  await expect.poll(async () => (await lookup()).status).toBe("completed");
  const { resultFiles, resultAssets } = await lookup();
  expect(resultFiles).toHaveLength(4);
  expect(new Set(resultFiles).size).toBe(4);
  const history = await page.request.get("/api/asset-library/generation-history", { params: { projectId } });
  expect(history.status()).toBe(200);
  const { items, total } = (await history.json()).data;
  expect(total).toBe(4);
  expect(items.map((item: { id: string }) => item.id).sort()).toEqual(
    resultAssets.map((asset: { assetId: string }) => asset.assetId).sort(),
  );
  return resultFiles;
}

test("四份候选默认第一份，卡片切换第三份后剪辑器保留原版并提示可替换", async ({ page }) => {
  await withCandidateProject(page, "candidate_switch_116", async ({ projectId, path, fileId, revision, calls }) => {
    await page.setViewportSize({ width: 1280, height: 720 });
    await page.goto("/#/workspace?projectId=" + projectId);
    // 手动发起一次真实的四图任务，用任务回执独立核对默认输出及切换后的文件。
    const preview = page.waitForResponse(r => r.request().method() === "POST" && r.url().endsWith("/api/ai/media/preview"));
    await page.getByRole("button", { name: "编辑图片生成", exact: true }).click();
    const checked = await preview;
    expect(checked.request().postDataJSON().canvasInput).toEqual({ path, fileId, revision, nodeId: "img1" });
    expect(checked.status()).toBe(200);
    const taskUrl = "/api/ai/media/tasks";
    const [submitted] = await Promise.all([
      page.waitForRequest(req => req.method() === "POST" && req.url().endsWith(taskUrl)),
      page.getByRole("button", { name: "生成图片", exact: true }).click(),
    ]);
    const { idempotencyKey, canvasInput } = submitted.postDataJSON();
    expect(canvasInput).toMatchObject({ path, fileId, nodeId: "img1" });
    expect(Number(canvasInput.revision)).toBeGreaterThan(Number(revision));
    await expect(page.getByRole("button", { name: "选择候选 1", exact: true })).toHaveAttribute("aria-pressed", "true");
    await page.keyboard.press("Escape");
    await expect(page.getByText("已保存", { exact: true })).toBeVisible();
    const resultFiles = await fourCandidateResults(page, projectId, idempotencyKey);
    const read = async () => (await page.request.get("/api/workspaces/files/read", { params: { projectId, path } })).json();
    expect((await read()).nodes[0].data.outputs.image.value.url).toBe(resultFiles[0]);

    let submissions = 0;
    page.on("request", req => { if (req.method() === "POST" && req.url().endsWith(taskUrl)) submissions++; });
    await page.reload();
    await expect(page.getByText("候选 1/4")).toBeVisible();
    await page.getByRole("button", { name: "切换至候选 3", exact: true }).click();
    await expect(page.getByText("候选 3/4")).toBeVisible();
    await expect(page.getByText("已保存", { exact: true })).toBeVisible();

    await page.reload();
    await expect(page.getByText("候选 3/4")).toBeVisible();
    const saved = await read();
    expect(saved.nodes[0].data.outputs.image.value.url).toBe(resultFiles[2]);
    expect(submissions).toBe(0);
    expect(calls).toEqual([4]);
  });
});

test("四图生成接口按画布身份校验预览和提交，单次生成的四份候选全部入历史", async ({ page }) => {
  await withCandidateProject(page, "candidate_api_116", async ({ projectId, owner, path, fileId, revision, calls }) => {
    const previewURL = "/api/ai/media/preview";
    const taskURL = "/api/ai/media/tasks";
    const media = { projectId, mediaType: "image", providerId: "shots", modelId: "still", n: 4 };
    const nodeId = "img1";
    const input = { path, revision, nodeId };
    const preview = (canvasInput: object) => page.request.post(previewURL, { data: { ...media, canvasInput } });
    expect((await preview(input)).status()).toBe(400);
    expect((await preview({ ...input, fileId: crypto.randomUUID() })).status()).toBe(409);
    const accepted = await preview({ ...input, fileId });
    expect(accepted.status()).toBe(200);
    const { fields } = (await accepted.json()).data;
    expect(fields).toMatchObject({ mode: "text", prompt: "海面" });

    // 和画布客户端一样，先持久化本次任务的恢复键，再按新画布版本提交。
    const snapshot = await page.request.get("/api/workspaces/files/read", {
      params: { projectId, path, expectedFileId: fileId, expectedRevision: revision },
    });
    expect(snapshot.status()).toBe(200);
    const canvas = await snapshot.json();
    const idempotencyKey = crypto.randomUUID();
    expect(canvas.nodes[0].id).toBe(nodeId);
    canvas.nodes[0].data.generation = { owner, key: idempotencyKey };
    const commit = await page.request.put("/api/workspaces/files/write", {
      params: { projectId, path, expectedFileId: fileId, expectedRevision: revision },
      data: Buffer.from(JSON.stringify(canvas)),
    });
    expect(commit.status()).toBe(200);
    const saved = (await commit.json()).data;
    expect(saved.id).toBe(fileId);
    expect(saved.revision).not.toBe(revision);
    const bound = { path, nodeId, revision: saved.revision };
    const submit = (canvasInput: object) => page.request.post(taskURL, {
      data: { ...media, ...fields, idempotencyKey, canvasInput },
    });
    expect((await submit(bound)).status()).toBe(400);
    expect((await submit({ ...input, fileId })).status()).toBe(409);
    expect((await submit({ ...bound, fileId: crypto.randomUUID() })).status()).toBe(409);
    expect(calls).toHaveLength(0);
    expect((await submit({ ...bound, fileId })).status()).toBe(200);
    await fourCandidateResults(page, projectId, idempotencyKey);
    expect(calls).toEqual([4]);
  });
});
