import { createServer } from "node:http";
import { expect, test } from "@playwright/test";
import { placeFixtures, uploadFixture } from "./placement";
import { configuredMember } from "./account";

test("自主任务在关闭浏览器会话后继续，重开可看结果并停止后续调用", async ({ browser }) => {
  test.setTimeout(100000);
  const sent: string[] = [];
  const releases: (() => void)[] = [];
  let chats = 0;
  let invalid = false;
  const availableTools = new Set<string>();
  const model = createServer(async (req, res) => {
    let raw = "";
    req.setEncoding("utf8");
    for await (const chunk of req) raw += chunk;
    const body = JSON.parse(raw);
    if (req.url === "/draw") {
      sent.push(body.prompt);
      await new Promise<void>(resolve => releases.push(resolve));
      res.writeHead(200, { "Content-Type": "application/json" });
      res.end(JSON.stringify({ images: ["iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII="] }));
      return;
    }
    chats++;
    for (const tool of body.tools ?? []) availableTools.add(tool.function.name);
    const shots = invalid ? [{ mediaType: "image", providerId: "ink", modelId: "missing", prompt: "未配置" }]
      : ["月台", "站牌", "末班车"].map(prompt => ({ mediaType: "image", providerId: "ink", modelId: "v1", prompt }));
    const invoke = body.messages.at(-1).role === "user";
    const tool = { index: 0, id: "series", type: "function", function: { name: "generateMediaBatch", arguments: JSON.stringify({ shots }) } };
    res.writeHead(200, { "Content-Type": "text/event-stream" });
    for (const choice of [
      { delta: { role: "assistant", ...(invoke ? { tool_calls: [tool] } : { content: "已处理" }) }, finish_reason: null },
      { delta: {}, finish_reason: invoke ? "tool_calls" : "stop" },
    ]) res.write("data: " + JSON.stringify({
      id: "chatcmpl-series", object: "chat.completion.chunk", created: Math.floor(Date.now() / 1000),
      model: "studio", choices: [{ index: 0, ...choice }],
    }) + "\n\n");
    res.end("data: [DONE]\n\n");
  });
  await new Promise<void>(resolve => model.listen(0, "127.0.0.1", resolve));
  let page = await browser.newPage();
  try {
    const address = model.address();
    if (!address || typeof address === "string") throw new Error("测试模型启动失败");
    const baseUrl = "http://127.0.0.1:" + address.port;
    const { username, password } = await configuredMember(page, "creator_auto_103");
    await expect(await page.request.put("/api/settings/save", { data: { settings: { providers: [{
      id: "local", label: "测试模型", protocol: "openai-completions", apiUrl: baseUrl + "/v1",
      apiKey: "local-only", enabled: true, models: [{ id: "studio", label: "测试助手" }],
    }] } } })).toBeOK();
    const source = JSON.stringify({
      id: "ink", label: "场景", baseUrl,
      endpoints: { image: { path: "/draw", b64Path: "images", body: { prompt: "{{prompt}}" } } },
      models: [{ id: "v1", label: "绘图", type: "image", mode: ["text"] }],
    });
    await expect(await page.request.post("/api/providers/media/add", { data: { source } })).toBeOK();
    const response = await page.request.post("/api/workspaces/projects", { data: { name: "自主分镜" } });
    const projectId = (await response.json()).data.id;
    const path = "镜头.json";
    await placeFixtures(page, projectId, path, [await uploadFixture(page, projectId)], true);
    const url = "/#/workspace?projectId=" + projectId;
    const button = (name: string) => page.getByRole("button", { name, exact: true });
    await page.setViewportSize({ width: 1280, height: 720 });
    await page.goto(url);
    await button("打开助手").click();
    await page.getByRole("textbox", { name: "消息", exact: true }).fill("私人指令，创建三个镜头");
    await button("自主模式").click();
    await page.getByLabel("图片次数").fill("3");
    await page.getByRole("checkbox", { name: "音频不限" }).press("Space");
    await expect(page.getByRole("checkbox", { name: "音频不限" })).toBeChecked();
    await expect(button("启动自主任务")).toBeInViewport();
    await page.screenshot({ path: ".tmp/authorization103.png" });
    const submitted = page.waitForResponse(r => r.url().endsWith("/api/agent/tasks") && r.request().method() === "POST");
    await button("启动自主任务").click();
    const accepted = await submitted;
    expect(accepted.ok()).toBe(true);
    const payload = accepted.request().postDataJSON();
    const id = (await accepted.json()).data;
    await expect.poll(() => sent).toEqual(["月台"]);
    const repeated = await page.request.post("/api/agent/tasks", { data: payload });
    expect((await repeated.json()).data).toEqual(id);
    expect((await page.request.post("/api/agent/tasks", { data: { ...payload, prompt: "更改请求" } })).status()).toBe(409);
    for (const limits of [{ image: 1, audio: 0 }, { image: -1, video: "unlimited", audio: 0 }, { image: 1, video: 1, audio: null }]) {
      expect((await page.request.post("/api/agent/tasks", { data: { ...payload, idempotencyKey: crypto.randomUUID(), limits } })).status()).toBe(400);
    }
    const peer = await browser.newPage();
    try {
      const member = await configuredMember(peer, "creator_peer_auto_103");
      await expect(await page.request.post("/api/workspaces/projects/" + projectId + "/members", {
        data: { username: member.username },
      })).toBeOK();
      expect((await (await peer.request.get("/api/agent/tasks", { params: { projectId } })).json()).data).toEqual([]);
      expect((await peer.request.post("/api/agent/tasks/" + id + "/stop", { params: { projectId } })).status()).toBe(404);
    } finally {
      await peer.close();
    }
    await page.context().close();
    releases.shift()!();
    await expect.poll(() => sent, { timeout: 20000 }).toEqual(["月台", "站牌"]);
    page = await browser.newPage();
    await expect(await page.request.post("/api/auth/login", { data: { username, password } })).toBeOK();
    await page.goto(url);
    await button("打开助手").click();
    const progress = page.getByRole("region", { name: "自主任务" });
    await expect(progress).toContainText("图片 2/3");
    await expect(progress).toContainText("音频 0/不限");
    await expect(progress).toContainText("已完成");
    await expect(button("停止自主任务")).toBeInViewport();
    await page.screenshot({ path: ".tmp/progress103.png" });
    await button("停止自主任务").click();
    await expect(progress).toContainText("已停止");
    await expect(progress).toContainText("生成中");
    releases.shift()!();
    await expect(progress).toContainText("已完成 2");
    await expect(button("发送消息")).toBeVisible();
    await page.reload();
    await button("打开助手").click();
    await expect(progress).toContainText("已完成 2");
    const canvas = await (await page.request.get("/api/workspaces/files/read", { params: { projectId, path } })).json();
    expect(canvas.nodes.filter((node: any) => node.type === "imageGenerationNode" && node.data.outputs?.image?.value.url)).toHaveLength(2);
    expect(JSON.stringify(canvas)).not.toContain("私人指令");
    expect(sent).toEqual(["月台", "站牌"]);
    expect(chats).toBe(1);
    expect([...availableTools].join()).not.toMatch(/delete|remove|copy|share|payment|setting|secret|permission/i);
    invalid = true;
    await page.getByRole("textbox", { name: "消息", exact: true }).fill("检查不兼容的模型");
    await button("自主模式").click();
    await page.getByLabel("图片次数").fill("1");
    await button("启动自主任务").click();
    await expect(progress).toContainText("模型不可用");
    await expect(progress).toContainText("图片 0/1");
    await expect(button("发送消息")).toBeVisible();
    await expect(button("停止自主任务")).toBeHidden();
    expect(sent).toEqual(["月台", "站牌"]);
  } finally {
    for (const release of releases) release();
    await page.context().close();
    model.closeAllConnections();
    model.close();
  }
});
