import { createServer } from "node:http";
import { expect, test } from "../browserTest";
import { placeFixtures, uploadFixture } from "./placement";
import { configuredMember } from "./account";
import { switchApprovalMode } from "./modelInput";

const pixel = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=";
const prompt = "  @夏禾，停在月台前。\n远景  ".repeat(18);

test("助手需审批模式确认完整原文，切换模式不自动批准，拒绝和取消不提交，同意和重放共提交一次", async ({ page, browser }) => {
  test.setTimeout(120000);
  const peer = await browser.newPage();
  const sent: unknown[] = [];
  let sequence = 0;
  let requested: { name: string; args: Record<string, unknown> } | undefined;
  const model = createServer(async (req, res) => {
    let raw = "";
    req.setEncoding("utf8");
    for await (const chunk of req) raw += chunk;
    if (req.url === "/draw" || req.url === "/trace") {
      sent.push(JSON.parse(raw));
      res.writeHead(200, { "Content-Type": "application/json" });
      res.end(JSON.stringify({ images: [pixel] }));
      return;
    }
    const invoke = JSON.parse(raw).messages.at(-1).role === "user";
    const args = { providerId: "sketch", modelId: "v1", prompt, ratio: "16:9", size: "2K" };
    const tool = { index: 0, id: "gen_" + (++sequence), type: "function", function: { name: requested?.name ?? "generateImage", arguments: JSON.stringify(requested?.args ?? args) } };
    res.writeHead(200, { "Content-Type": "text/event-stream" });
    for (const choice of [
      { delta: { role: "assistant", ...(invoke ? { tool_calls: [tool] } : { content: "收到结果" }) }, finish_reason: null },
      { delta: {}, finish_reason: invoke ? "tool_calls" : "stop" },
    ]) res.write("data: " + JSON.stringify({
      id: "chatcmpl-gen", object: "chat.completion.chunk", created: Math.floor(Date.now() / 1000),
      model: "studio", choices: [{ index: 0, ...choice }],
    }) + "\n\n");
    res.end("data: [DONE]\n\n");
  });
  await new Promise<void>(resolve => model.listen(0, "127.0.0.1", resolve));
  try {
    const address = model.address();
    if (!address || typeof address === "string") throw new Error("测试模型启动失败");
    const baseUrl = "http://127.0.0.1:" + address.port;
    await configuredMember(page, "assistant_generation_101");
    await expect(await page.request.put("/api/settings/save", { data: { settings: { providers: [{
      id: "local", label: "测试模型", protocol: "openai-completions", apiUrl: baseUrl + "/v1",
      apiKey: "local-only", enabled: true, models: [{ id: "studio", label: "测试助手" }],
    }] } } })).toBeOK();
    const source = JSON.stringify({
      id: "sketch", label: "场景", baseUrl,
      endpoints: { image: { path: "/draw", b64Path: "images", body: {
        prompt: "{{prompt}}", n: "{{n}}", size: "{{size}}", ratio: "{{ratio}}",
      } }, video: { path: "/draw", body: { prompt: "{{prompt}}" } }, audio: { path: "/draw", body: { prompt: "{{prompt}}" } } },
      modelEndpoints: { trace: { path: "/trace", b64Path: "images", inputFormat: "modelVerseImage", body: { prompt: "{{prompt}}" } } },
      models: [
        { id: "trace", label: "描摹", type: "image", mode: ["singleImage"] },
        { id: "clip", label: "镜头", type: "video", mode: ["text"] },
        { id: "voice", label: "旁白", type: "audio", mode: ["text"] },
        { id: "v1", label: "绘图", type: "image", mode: ["text"], imageSizes: ["2K"], imageRatios: ["16:9"] }],
    });
    await expect(await page.request.post("/api/providers/media/add", { data: { source } })).toBeOK();
    const created = await page.request.post("/api/workspaces/projects", { data: { name: "分镜" } });
    const projectId = (await created.json()).data.id;
    const colleague = await configuredMember(peer, "assistant_peer_101");
    await expect(await page.request.post("/api/workspaces/projects/" + projectId + "/members", {
      data: { username: colleague.username },
    })).toBeOK();
    const [sourceId] = await placeFixtures(page, projectId, "镜头.json", [await uploadFixture(page, projectId)], true);
    // 打开助手可以早于画布加载，输入的第一条指令也必须绑定到当前画布。
    let release!: () => void;
    const loaded = new Promise<void>(resolve => { release = resolve; });
    await page.route("**/api/workspaces/files/list?*", async route => {
      await loaded;
      await route.continue();
    }, { times: 1 });
    await page.goto("/#/workspace?projectId=" + projectId);
    const button = (name: string) => page.getByRole("button", { name, exact: true });
    await button("打开助手").click();
    let peerStatus = 0;
    await page.route("**/api/agent/answer", async route => {
      const { projectId, sessionFile, callId } = route.request().postDataJSON();
      peerStatus = (await peer.request.post("/api/agent/answer", {
        data: { projectId, sessionFile, callId, decision: "approve" },
      })).status();
      await route.continue();
    }, { times: 1 });
    for (const [action, decision] of [["拒绝", "reject"], ["取消", "cancel"], ["确认生成", "approve"]] as const) {
      await page.getByRole("textbox", { name: "消息", exact: true }).fill("私人指令不要公开，画月台");
      if (action === "拒绝") {
        await expect(button("选择文本模型")).toContainText("测试助手");
        try {
          await expect(button("发送消息")).toBeDisabled({ timeout: 1500 });
        } finally {
          release();
        }
      }
      await button("发送消息").click();
      const card = page.getByRole("region", { name: "生成确认" });
      for (const label of ["图片", "1 张", "绘图", "16:9", "2K"]) await expect(card).toContainText(label);
      await expect(card).not.toContainText(/报价|预计消耗|CNY/);
      await expect(card.getByLabel("提示词原文")).toHaveJSProperty("textContent", prompt);
      if (action === "拒绝") {
        // 切换审批模式绝不自动批准待确认卡，也不发起生成。
        await switchApprovalMode(page, "自主模式");
        await switchApprovalMode(page, "需审批");
      }
      expect(sent).toHaveLength(0);
      const answer = page.waitForRequest(req => req.url().endsWith("/api/agent/answer"));
      await card.getByRole("button", { name: action, exact: true }).click();
      const payload = (await answer).postDataJSON();
      expect(payload).toMatchObject({ projectId, sessionFile: expect.any(String), callId: expect.any(String), decision });
      if (action === "拒绝") await expect.poll(() => peerStatus).toBe(404);
      await expect(button("停止执行")).toBeHidden({ timeout: 30000 });
      if (action === "确认生成") {
        expect((await page.request.post("/api/agent/answer", { data: payload })).status()).toBe(404);
      } else expect(sent).toHaveLength(0);
      if (action !== "确认生成") await button("新建对话").click();
    }
    expect(sent).toEqual([{ prompt, n: 1, size: "2K", ratio: "16:9" }]);
    await button("收起助手").click();
    await expect(page.getByRole("img", { name: /^图片/ })).toBeVisible();
    await expect(page.getByText("已保存", { exact: true })).toBeVisible();
    await page.reload();
    await page.getByRole("heading", { name: /^图片/ }).last().click();
    await expect(page.getByLabel("创作提示词")).toHaveValue(prompt);
    await expect(button("重新生成")).toBeEnabled();
    await expect(button("选择候选 2")).toHaveCount(0);
    expect(sent).toHaveLength(1);
    await page.getByLabel("创作提示词").press("Escape");
    await expect(page.getByText("已保存", { exact: true })).toBeVisible();
    await button("打开助手").click();
    const send = async () => {
      await button("新建对话").click();
      await page.getByRole("textbox", { name: "消息", exact: true }).fill("新任务");
      await button("发送消息").click();
      const card = page.getByRole("region", { name: "生成确认" });
      await expect(card).toBeVisible();
      return card;
    };
    requested = { name: "generateMediaBatch", args: { shots: [
      { mediaType: "image", providerId: "sketch", modelId: "v1", prompt: "月台" },
      { mediaType: "video", providerId: "sketch", modelId: "clip", prompt: "推镜头" },
      { mediaType: "audio", providerId: "sketch", modelId: "voice", prompt: "请上车" },
    ] } };
    const batch = await send();
    for (const label of ["图片 · 请求 1 张", "视频 · 请求 1 段", "音频 · 请求 1 段"]) await expect(batch).toContainText(label);
    await button("添加文本节点").click();
    await button("确认生成").click();
    await expect(button("停止执行")).toBeHidden({ timeout: 30000 });
    expect(sent).toHaveLength(1);
    const original = "  @夏禾\n@夏禾";
    requested = { name: "generateImage", args: { providerId: "sketch", modelId: "trace", prompt: original,
      mentions: [{ sourceId, start: 2, end: 5 }, { sourceId, start: 6, end: 9 }] } };
    const bound = await send();
    await expect(bound.getByLabel("提示词原文")).toHaveJSProperty("textContent", original);
    await button("确认生成").click();
    await expect(button("停止执行")).toBeHidden({ timeout: 30000 });
    expect(sent).toHaveLength(2);
    expect(sent[1]).toEqual({ prompt: "  图1\n图1", image: expect.stringMatching(/^data:image\/png;base64,/) });
    const doc = await (await page.request.get("/api/workspaces/files/read", { params: { projectId, path: "镜头.json" } })).json();
    expect(doc.nodes.at(-1).data.prompt).toBe(original);
    expect(doc.edges).toHaveLength(1);
    expect(JSON.stringify(doc)).not.toContain("私人指令");
  } finally {
    await peer.close();
    model.close();
  }
});
