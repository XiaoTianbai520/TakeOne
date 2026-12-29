import { createServer } from "node:http";
import { expect, test } from "../browserTest";
import { configuredMember } from "./account";
import { switchApprovalMode } from "./modelInput";
import { placeFixtures, uploadFixture } from "./placement";

const pixel = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=";

test("对话内审批切换跨消息保留、新对话复位，停止与关页阻断后续步骤且重开仅恢复已提交项", async ({ browser }) => {
  test.setTimeout(120000);
  const sent: string[] = [];
  const releases: (() => void)[] = [];
  let chats = 0;
  let batchMode: "three" | "single" = "three";
  const model = createServer(async (req, res) => {
    let raw = "";
    req.setEncoding("utf8");
    for await (const chunk of req) raw += chunk;
    const body = JSON.parse(raw);
    if (req.url === "/draw") {
      sent.push(body.prompt);
      await new Promise<void>(resolve => releases.push(resolve));
      res.writeHead(200, { "Content-Type": "application/json" });
      res.end(JSON.stringify({ images: [pixel] }));
      return;
    }
    chats++;
    // 将剩余两镜作为后续批次，首批在途停止后不允许继续，独立同批并发由分镜场景验证。
    const prompts = batchMode === "three" ? ["月台"] : ["雨巷"];
    const shots = prompts.map(prompt => ({ mediaType: "image", providerId: "ink", modelId: "v1", prompt }));
    const initial = body.messages.at(-1).role === "user";
    const invoke = initial || batchMode === "three" && body.messages.filter((m:{role:string}) => m.role === "tool").length === 1;
    if (!initial && invoke) shots.splice(0,1,...["站牌","末班车"].map(prompt => ({mediaType:"image",providerId:"ink",modelId:"v1",prompt})));
    const tool = {
      index: 0,
      id: "series_" + chats,
      type: "function",
      function: { name: "generateMediaBatch", arguments: JSON.stringify({ shots }) },
    };
    res.writeHead(200, { "Content-Type": "text/event-stream" });
    for (const choice of [
      { delta: { role: "assistant", ...(invoke ? { tool_calls: [tool] } : { content: "本轮完成" }) }, finish_reason: null },
      { delta: {}, finish_reason: invoke ? "tool_calls" : "stop" },
    ]) res.write("data: " + JSON.stringify({
      id: "chatcmpl-series", object: "chat.completion.chunk", created: Math.floor(Date.now() / 1000),
      model: "studio", choices: [{ index: 0, ...choice }],
    }) + "\n\n");
    res.end("data: [DONE]\n\n");
  });
  await new Promise<void>(resolve => model.listen(0, "127.0.0.1", resolve));
  let page = await browser.newPage();
  const peer = await browser.newPage();
  try {
    const address = model.address();
    if (!address || typeof address === "string") throw new Error("测试模型启动失败");
    const baseUrl = "http://127.0.0.1:" + address.port;
    const { username, password } = await configuredMember(page, "creator_approval_114");
    const colleague = await configuredMember(peer, "creator_peer_114");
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
    const response = await page.request.post("/api/workspaces/projects", { data: { name: "对话审批分镜" } });
    const projectId = (await response.json()).data.id as number;
    await expect(await page.request.post("/api/workspaces/projects/" + projectId + "/members", {
      data: { username: colleague.username },
    })).toBeOK();
    const path = "镜头.json";
    const [originalId] = await placeFixtures(page, projectId, path, [await uploadFixture(page, projectId)], true);
    const url = "/#/workspace?projectId=" + projectId;
    const button = (name: string) => page.getByRole("button", { name, exact: true });

    // 旧独立自主任务接口已按 ADR 0013 移除。
    expect((await page.request.get("/api/agent/tasks", { params: { projectId } })).status()).toBeGreaterThanOrEqual(400);

    await page.setViewportSize({ width: 1280, height: 720 });
    await page.goto(url);
    await button("打开助手").click();
    const panel = page.getByRole("complementary", { name: "AI 对话" });

    // 无旧自主任务栏或次数输入框
    await expect(page.getByRole("region", { name: "自主任务" })).toHaveCount(0);
    await expect(page.getByLabel("图片次数")).toHaveCount(0);
    await expect(button("切换审批模式")).toContainText("需审批");

    // 1. 切换自主模式：提示费用，不发起任何生成请求；新建对话复位为需审批；切回原对话恢复自主模式。
    await switchApprovalMode(page, "自主模式");
    await expect(panel).toContainText(/费用/);
    expect(sent).toHaveLength(0);

    await page.getByRole("textbox", { name: "消息", exact: true }).fill("自主生成三个镜头");
    const stopRequested = page.waitForRequest(req => req.url().endsWith("/api/agent/stop") && req.method() === "POST");
    await button("发送消息").click();
    await expect.poll(() => sent, { timeout: 20000 }).toEqual(["月台"]);
    await expect(button("停止执行")).toBeVisible();

    // 2. 点击「停止执行」携带 runId 调用 /api/agent/stop；释放已提交首项后后续镜头零提交。
    await button("停止执行").click();
    const stopBody = (await stopRequested).postDataJSON();
    expect(stopBody).toMatchObject({ projectId, sessionFile: expect.any(String), runId: expect.any(String) });
    expect((await peer.request.patch("/api/agent/approval-mode", {
      data: { projectId, sessionFile: stopBody.sessionFile, approvalMode: "required" },
    })).status()).toBeGreaterThanOrEqual(400);

    releases.shift()!();
    await expect(button("停止执行")).toBeHidden({ timeout: 30000 });
    expect(sent).toEqual(["月台"]);

    // 3. 新建对话默认需审批，切回历史对话保留自主模式。
    await button("新建对话").click();
    await expect(button("切换审批模式")).toContainText("需审批");
    await button("历史对话").click();
    await page.getByRole("menuitem", { name: /自主生成三个镜头/ }).click();
    await expect(button("切换审批模式")).toContainText("自主模式");

    // 4. 浅色主题下验证切回需审批后，下一次生成等待确认卡且切换模式不会自动批准。
    await button("设置").click();
    await page.getByText("浅色", { exact: true }).click();
    await expect(page.locator("html")).toHaveAttribute("data-theme", "light");
    await page.keyboard.press("Escape");

    await switchApprovalMode(page, "需审批");
    batchMode = "single";
    await page.getByRole("textbox", { name: "消息", exact: true }).fill("再来一镜雨巷");
    await button("发送消息").click();
    const card = page.getByRole("region", { name: "生成确认" });
    await expect(card).toBeVisible({ timeout: 20000 });
    await switchApprovalMode(page, "自主模式");
    expect(sent).toEqual(["月台"]);
    await expect(card).toBeVisible();
    await card.getByRole("button", { name: "拒绝", exact: true }).click();
    await expect(button("停止执行")).toBeHidden({ timeout: 20000 });
    expect(sent).toEqual(["月台"]);

    // 5. 关页（pagehide）阻断后续步骤；重开画布仅恢复已提交项结果，不重放也不续跑。
    batchMode = "three";
    await page.getByRole("textbox", { name: "消息", exact: true }).fill("关页前再试一次");
    await button("发送消息").click();
    await expect.poll(() => sent.length, { timeout: 20000 }).toBe(2);
    await page.context().close();
    releases.shift()!();

    page = await browser.newPage();
    await expect(await page.request.post("/api/auth/login", { data: { username, password } })).toBeOK();
    await page.goto(url);
    await expect.poll(async () => {
      const doc = await (await page.request.get("/api/workspaces/files/read", { params: { projectId, path } })).json();
      expect(doc.nodes[0]).toMatchObject({ id:originalId, type:"imageNode", data:{outputs:{image:{value:{url:expect.any(String)}}}} });
      return doc.nodes.filter((node: { id:string; type: string; data?: { outputs?: { image?: { value?: { url?: string } } } } }) =>
        node.id !== originalId && node.type === "imageNode" && node.data?.outputs?.image?.value?.url).length;
    }, { timeout: 20000 }).toBe(2);
    expect(sent).toEqual(["月台", "月台"]);
  } finally {
    for (const release of releases) release();
    await peer.close();
    await page.context().close();
    model.closeAllConnections();
    model.close();
  }
});
