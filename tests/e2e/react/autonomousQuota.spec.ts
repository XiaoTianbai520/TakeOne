import { selection } from "./selection";
import { createServer, type ServerResponse } from "node:http";
import { expect, test, type Page } from "@playwright/test";
import { configuredMember } from "./account";
import { placeFixtures, uploadFixture } from "./placement";

const shot = (mediaType: string, prompt: string, n?: number) =>
  ({ mediaType, prompt, providerId: "ink", modelId: mediaType, n });

type Tool = { name: string; args: object };
async function studio(page: Page, user: string, tool: (prompt: string) => Tool, generate: (res: ServerResponse) => void,
  afterFirst?: Tool) {
  const sent: {prompt:string; n?:number}[] = [];
  const chats: string[] = [];
  const server = createServer(async (req, res) => {
    let raw = "";
    req.setEncoding("utf8");
    for await (const chunk of req) raw += chunk;
    const body = JSON.parse(raw);
    if (req.url === "/create") {
      sent.push(body);
      generate(res);
      return;
    }
    const last = body.messages.at(-1);
    chats.push(JSON.stringify(last.content));
    const invoke = last.role === "user" ? tool(chats.at(-1)!) : chats.length === 2 ? afterFirst : null;
    const call = invoke && { index: 0, id: "task_" + chats.length, type: "function",
      function: { name: invoke.name, arguments: JSON.stringify(invoke.args) } };
    res.writeHead(200, { "Content-Type": "text/event-stream" });
    for (const choice of [
      { delta: { role: "assistant", ...(invoke ? { tool_calls: [call] } : { content: "已处理" }) }, finish_reason: null },
      { delta: {}, finish_reason: invoke ? "tool_calls" : "stop" },
    ]) res.write("data: " + JSON.stringify({
      id: "chatcmpl-studio", object: "chat.completion.chunk", created: Math.floor(Date.now() / 1000),
      model: "studio", choices: [{ index: 0, ...choice }],
    }) + "\n\n");
    res.end("data: [DONE]\n\n");
  });
  await new Promise<void>(resolve => server.listen(0, "127.0.0.1", resolve));
  const address = server.address();
  if (!address || typeof address === "string") throw new Error("测试模型启动失败");
  const baseUrl = "http://127.0.0.1:" + address.port;
  await configuredMember(page, user);
  await expect(await page.request.put("/api/settings/save", { data: { settings: { providers: [{
    id: "local", label: "测试模型", protocol: "openai-completions", apiUrl: baseUrl + "/v1",
    apiKey: "local-only", enabled: true, models: [{ id: "studio", label: "测试助手" }],
  }] } } })).toBeOK();
  const source = JSON.stringify({
    id: "ink", label: "测试", baseUrl,
    endpoints: { image: { path: "/create", b64Path: "images", body: { prompt: "{{prompt}}", n: "{{n}}" } },
      video: { path: "/create", body: { prompt: "{{prompt}}" } }, audio: { path: "/create", body: { prompt: "{{prompt}}" } } },
    models: ["image","video","audio"].map(type => ({id:type, label:type, type, mode:["text"]})),
  });
  await expect(await page.request.post("/api/providers/media/add", { data: { source } })).toBeOK();
  const projectId = (await (await page.request.post("/api/workspaces/projects", { data: { name: "分镜" } })).json()).data.id;
  await placeFixtures(page, projectId, "镜头.json", [await uploadFixture(page, projectId)], true);
  await page.goto("/#/workspace?projectId=" + projectId);
  const button = (name: string) => page.getByRole("button", { name, exact: true });
  await button("打开助手").click();
  await page.getByRole("textbox", { name: "消息", exact: true }).fill("分镜任务");
  await button("自主模式").click();
  async function launch(images: number) {
    await page.getByLabel("图片次数").fill(String(images));
    await page.getByLabel("视频次数").fill("1");
    await page.getByRole("checkbox", { name: "音频不限" }).press("Space");
    await expect(page.getByRole("checkbox", { name: "音频不限" })).toBeChecked();
    const response = page.waitForResponse(r => r.url().endsWith("/api/agent/tasks") && r.request().method() === "POST");
    await button("启动自主任务").click();
    return (await (await response).json()).data as string;
  }
  const progress = page.getByRole("region", { name: "自主任务" });
  return { sent, chats, projectId, launch, button, progress, close() { server.closeAllConnections(); server.close(); } };
}

test("自主任务按实际提交份数计次，失败重试需追加，重放追加不重复授权", async ({ page }) => {
  test.setTimeout(90000);
  const shots = [shot("image", "校验失败", -1), shot("image", "远景", 4), shot("image", "远景", 4),
    shot("video", "镜头"), shot("audio", "旁白")];
  const app = await studio(page, "quota104", () => ({name:"generateMediaBatch", args:{shots}}),
    res => res.writeHead(422).end("{}"));
  try {
    const { sent, launch, progress, button, projectId } = app;
    const id = await launch(4);
    await expect(progress).toContainText("图片 4/4", {timeout:15000});
    await expect(progress).toContainText("视频 1/1");
    await expect(progress).toContainText("音频 1/不限");
    expect(sent).toEqual([{prompt:"远景", n:4}, {prompt:"镜头"}, {prompt:"旁白"}]);
    await expect(progress).toContainText("等待追加");
    await page.reload();
    await button("打开助手").click();
    const url = "/api/agent/tasks/" + id + "/extend";
    const data = { projectId, mediaType:"image", amount:3, idempotencyKey:crypto.randomUUID() };
    for (const amount of [0, -1, null, 1.5, 2147483647, "unlimited"]) {
      expect((await page.request.post(url,{data:{...data, amount}})).status()).toBe(400);
    }
    const repeated = await Promise.all(Array.from({length:5},()=>page.request.post(url,{data})));
    for(const r of repeated) await expect(r).toBeOK();
    expect((await page.request.post(url,{data:{...data,amount:1}})).status()).toBe(409);
    await page.reload();
    await button("打开助手").click();
    await expect(progress).toContainText("图片 4/7");
    expect(sent).toHaveLength(3);
    await expect(button("追加并继续")).toBeDisabled();
    await expect(selection(page, "追加类型")).toContainText("图片");
    await page.getByLabel("追加次数").fill("1");
    await page.screenshot({ path: ".tmp/extend104.png" });
    await button("追加并继续").click();
    await expect(progress).toContainText("任务结束");
    await expect(progress).toContainText("图片 8/8");
    expect(sent.slice(3)).toEqual([{prompt:"远景",n:4}]);
    await expect(await page.request.post(url,{data})).toBeOK();
    expect(app.chats).toHaveLength(2);
  } finally { app.close(); }
});

test("自主任务并行子助手共用最后一次，追加后保留已完成和在途请求，停止阻断全部分支", async ({ page, browser }) => {
  test.setTimeout(90000);
  const pending: ServerResponse[] = [];
  const pixel = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=";
  function complete(res: ServerResponse) {
    res.writeHead(200, { "Content-Type": "application/json" }).end(JSON.stringify({ images: [pixel] }));
  }
  let first = true;
  const names = ["东站", "西站"];
  const app = await studio(page, "parallel104", prompt => ({
    name:"generateMediaBatch", args:{shots:[shot("image", names.find(name => prompt.includes(name)) ?? "主镜头", 1)]},
  }), res => {
    if (first) complete(res);
    else pending.push(res);
    first = false;
  }, {name:"subAgent", args:{tasks:names.map(name=>({name,task:name}))}});
  try {
    const { sent, launch, progress, button, projectId, chats } = app;
    const id = await launch(2);
    await expect(progress).toContainText("已完成 1/3", {timeout:15000});
    await expect(progress).toContainText("图片 2/2");
    await expect(progress).toContainText("剩余次数不足");
    expect(sent).toHaveLength(2);
    const url = "/api/agent/tasks/" + id + "/extend";
    const data = { projectId, mediaType:"image", amount:1, idempotencyKey:crypto.randomUUID() };
    const peer = await browser.newPage();
    try {
      const { username } = await configuredMember(peer, "peer104");
      await expect(await page.request.post("/api/workspaces/projects/" + projectId + "/members", {data:{username}})).toBeOK();
      expect((await peer.request.post(url,{data})).status()).toBe(404);
    } finally { await peer.close(); }
    const repeated = await Promise.all(Array.from({length:6},()=>page.request.post(url,{data})));
    for(const r of repeated) await expect(r).toBeOK();
    await expect(progress).toContainText("图片 3/3");
    expect(sent.map(s=>s.prompt).sort()).toEqual(["主镜头", ...names].sort());
    await expect.poll(()=>pending.length).toBe(2);
    await expect.poll(()=>chats.length).toBe(5);
    await button("停止自主任务").click();
    await expect(progress).toContainText("已停止");
    expect((await page.request.post(url,{data:{...data,idempotencyKey:crypto.randomUUID()}})).status()).toBe(409);
    for (const res of pending) complete(res);
    await expect(progress).toContainText("已完成 3/3");
    await expect(progress).not.toContainText("未写回");
    expect(sent).toHaveLength(3);
    expect(chats).toHaveLength(5);
  } finally { app.close(); }
});
