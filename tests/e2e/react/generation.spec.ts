import { chooseOption } from "./selection";
import { createServer, type ServerResponse } from "node:http";
import { expect, test } from "../browserTest";
import { configuredMember } from "./account";

const pixel = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=";

test("画布文生图单件交付、拒绝批量、重放、刷新和主动重试", async ({ page, browser }) => {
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
    await button("添加图片节点").click();
    await chooseOption(page, "模型", "绘图");
    const generate = button("生成");
    await expect(generate).toBeDisabled();
    const prompt = "  车站 @夏禾，\n夜色 #1 <图片 1>  ".repeat(120);
    await page.getByLabel("创作提示词").fill(prompt);
    await chooseOption(page, "分辨率", "2K");
    await chooseOption(page, "画面比例", "16:9");
    await expect(page.getByLabel("请求张数")).toHaveCount(0);
    await button("更多设置").click();
    await page.getByText("模型输入预览").click();
    await expect(page.getByLabel("模型收到的文字")).toHaveJSProperty("textContent", prompt);
    expect(submissions).toBe(0);
    const post = page.waitForRequest(req => req.method() === "POST" && req.url().endsWith("/api/ai/media/tasks"));
    await generate.click();
    const request = await post;
    const data = request.postDataJSON();
    await expect.poll(() => calls).toEqual([{ prompt, n: 1, ratio: "16:9", size: "2K" }]);
    expect(data).not.toHaveProperty("n");
    for (const extra of [{n:1},{n:16},{n:17},{n:100},{batch:1},{selectedCandidateIndex:0}]) {
      const rejected = await page.request.post("/api/ai/media/tasks",{data:{...data,...extra,idempotencyKey:crypto.randomUUID()}});
      expect(rejected.status()).toBe(400);
      expect((await rejected.json()).data.code).toBe("UNSUPPORTED_FIELD");
    }
    const replay = await page.request.post("/api/ai/media/tasks", { data });
    await expect(replay).toBeOK();
    expect((await page.request.post("/api/ai/media/tasks", { data: { ...data, size:"1K" } })).status()).toBe(409);
    await page.getByLabel("创作提示词").fill("新镜头");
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
      const wrongFile = await peer.request.get(endpoint, { params: { ...params, fileId:crypto.randomUUID() } });
      expect(wrongFile.status()).toBe(404);
      expect((await wrongFile.json()).data).toEqual({ code:"NOT_FOUND" });
      pending!.end(JSON.stringify({ images: [pixel] }));
      const result = async () => (await (await peer.request.get(endpoint,{params})).json()).data;
      await expect.poll(async () => (await result()).status).toBe("completed");
      expect(Object.keys(await result()).sort()).toEqual(["mediaType","resultAssets","resultFiles","status"]);
      await peer.goto("/#/workspace?projectId=" + projectId);
      await expect(peer.getByRole("img", {name:"图片",exact:true})).toBeVisible();
      const read = async () => (await (await peer.request.get("/api/workspaces/files/read", {params:{projectId,path}})).json()).nodes[0].data;
      const item = await read();
      expect(item.outputs.image.value.resultId).toBe((await result()).resultAssets[0].resultId);
      expect(item).not.toHaveProperty("generation");
      expect(item).not.toHaveProperty("candidates");
      expect(item.prompt).toBe("新镜头");
      expect((await peer.request.get(endpoint,{params})).status()).toBe(200);
    } finally { await peer.close(); }
    await page.goto("/#/workspace?projectId=" + projectId);
    const select = () => page.getByRole("heading",{name:"图片",exact:true}).click();
    await select();
    await expect(button("重新生成")).toBeEnabled();
    await page.screenshot({ path: ".tmp/react/image-generation.png", animations: "disabled" });
    await page.keyboard.press("Escape");
    await saved();
    await page.reload();
    await expect.poll(() => page.getByRole("img", {name:"图片",exact:true}).evaluate((img: HTMLImageElement) => img.naturalWidth)).toBe(1);
    await button("素材库").click();
    await button("生成历史").click();
    const history = page.getByRole("region", { name: "生成历史" });
    await expect(history.getByRole("article")).toHaveCount(1);
    await history.getByRole("button", { name: /^查看 / }).click();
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
    await expect(history.getByRole("article")).toHaveCount(1);
    await button("关闭素材库").click();
    await select();
    await expect(page.getByLabel("创作提示词")).toHaveValue("新镜头");
    expect(calls).toHaveLength(1);
    expect(submissions).toBe(1);
    const old = page.getByRole("img",{name:"图片",exact:true});
    const original = await old.getAttribute("src");
    await button("重新生成").click();
    await expect.poll(()=>calls.length).toBe(2);
    await expect(button("重新生成")).toBeEnabled();
    await expect(old).toHaveAttribute("src",original!);
    await button("重新生成").click();
    await expect.poll(()=>calls.length).toBe(3);
    await expect(old).not.toHaveAttribute("src",original!);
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
    await page.getByRole("menuitem", { name: "图片",exact:true }).click();
    await chooseOption(page, "模型", "单图");
    await button("更多设置").click();
    await expect(page.getByLabel("请求张数")).toHaveCount(0);
    await page.getByLabel("创作提示词").fill("光");
    await page.getByText("模型输入预览").click();
    await expect(button("生成")).toBeInViewport({ ratio: 1 });
    await page.screenshot({ path: ".tmp/react/image-generation-light.png", animations: "disabled" });
    // 第一次未送达，刷新后核对原请求并显式重试。第二次已受理但响应丢失，只能查原任务。
    const attempts: object[] = [];
    await page.route("**/api/ai/media/tasks", async route => {
      attempts.push(route.request().postDataJSON());
      if (attempts.length === 2) await expect(await route.fetch()).toBeOK();
      await route.abort("connectionreset");
    });
    const submitted = page.waitForRequest(req => req.url().endsWith(url));
    await button("生成").click();
    const data = (await submitted).postDataJSON();
    await expect(button("按原请求重试")).toBeEnabled();
    await page.reload();
    await page.getByRole("heading",{name:"图片",exact:true}).click();
    await expect(button("按原请求重试")).toBeEnabled();
    expect(attempts).toEqual([data]);
    expect(calls).toHaveLength(0);
    await button("按原请求重试").click();
    const result = page.getByRole("img", {name:"图片",exact:true});
    await expect(result).toBeVisible();
    const lookup = (id: number) => page.request.get(url + "/by-key", {
      params: { projectId: id, idempotencyKey: data.idempotencyKey },
    });
    const recovered = await lookup(projectId);
    await expect(recovered).toBeOK();
    const status = (await recovered.json()).data;
    expect(status.status).toBe("completed");
    expect(attempts).toEqual([data,data]);
    expect(status.requestPayload).toBeUndefined();
    expect(status.workflowDefinitionSnapshot).toBeUndefined();
    expect((await lookup(other)).status()).toBe(404);
    expect((await page.request.post(url, { data: { ...data, projectId: other } })).status()).toBe(409);
    expect(calls.map(raw => JSON.parse(raw))).toEqual([{ text: "光", size: "1K" }]);
    // 再生成首包未送达。更改提示词后，原包被真实服务拒绝，只允许明确撤回未入队标记。
    await page.unroute("**/api/ai/media/tasks");
    const read = async () => {
      const response = await page.request.get("/api/workspaces/files/read", {
        params:{projectId,path:data.canvasInput.path},
      });
      await expect(response).toBeOK();
      return (await response.json()).nodes[0].data;
    };
    const previous = (await read()).outputs;
    const regenerate = button("重新生成");
    const lost = page.waitForRequest(req => req.url().endsWith(url));
    await page.route("**/api/ai/media/tasks", route => route.abort("connectionreset"), {times:1});
    await regenerate.click();
    const original = (await lost).postDataJSON();
    expect(original.idempotencyKey).not.toBe(data.idempotencyKey);
    await expect(button("按原请求重试")).toBeEnabled();
    await page.getByLabel("创作提示词").fill("保留新提示");
    await expect.poll(async () => (await read()).prompt).toBe("保留新提示");
    const replay = page.waitForResponse(response => response.url().endsWith(url));
    await button("按原请求重试").click();
    const rejected = await replay;
    expect(rejected.request().postDataJSON()).toEqual(original);
    expect(rejected.status()).toBe(409);
    expect((await rejected.json()).data.code).toBe("FILE_VERSION_CONFLICT");
    await expect(regenerate).toBeDisabled();
    const withdrawal = page.waitForResponse(response => response.url().endsWith(url + "/withdraw-draft"));
    await button("撤回未受理请求").click();
    expect((await withdrawal).status()).toBe(200);
    await expect(regenerate).toBeEnabled();
    const latest = await read();
    expect(latest).toMatchObject({prompt:"保留新提示",outputs:previous});
    expect(latest).not.toHaveProperty("generation");
    expect(calls).toHaveLength(1);
  } finally {
    provider.closeAllConnections();
    provider.close();
  }
});
