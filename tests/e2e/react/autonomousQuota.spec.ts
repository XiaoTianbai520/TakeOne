import { createServer, type ServerResponse } from "node:http";
import { expect, test } from "@playwright/test";
import { configuredMember } from "./account";
import { switchApprovalMode } from "./modelInput";
import { placeFixtures, uploadFixture } from "./placement";

const pixel = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=";
const shot = (mediaType: string, prompt: string, n?: number) =>
  ({ mediaType, prompt, providerId: "ink", modelId: mediaType, n });

test("自主模式无次数上限与追加流程，并行子助手共享主对话审批模式且停止阻断全部分支", async ({ page }) => {
  test.setTimeout(100000);
  const sent: { prompt: string; n?: number }[] = [];
  const pending: ServerResponse[] = [];
  let first = true;
  let chats = 0;
  const names = ["东站", "西站"];
  const server = createServer(async (req, res) => {
    let raw = "";
    req.setEncoding("utf8");
    for await (const chunk of req) raw += chunk;
    const body = JSON.parse(raw);
    if (req.url === "/create") {
      sent.push(body);
      if (first) {
        first = false;
        res.writeHead(200, { "Content-Type": "application/json" }).end(JSON.stringify({ images: [pixel] }));
      } else {
        pending.push(res);
      }
      return;
    }
    chats++;
    const last = body.messages.at(-1);
    const text = JSON.stringify(last.content);
    const invoke = last.role === "user"
      ? { name: "generateMediaBatch", args: { shots: [shot("image", names.find(name => text.includes(name)) ?? "主镜头", 1)] } }
      : chats === 2
        ? { name: "subAgent", args: { tasks: names.map(name => ({ name, task: name })) } }
        : null;
    const call = invoke && {
      index: 0,
      id: "task_" + chats,
      type: "function",
      function: { name: invoke.name, arguments: JSON.stringify(invoke.args) },
    };
    res.writeHead(200, { "Content-Type": "text/event-stream" });
    for (const choice of [
      { delta: { role: "assistant", ...(invoke ? { tool_calls: [call] } : { content: "已处理" }) }, finish_reason: null },
      { delta: {}, finish_reason: invoke ? "tool_calls" : "stop" },
    ]) res.write("data: " + JSON.stringify({
      id: "chatcmpl-parallel", object: "chat.completion.chunk", created: Math.floor(Date.now() / 1000),
      model: "studio", choices: [{ index: 0, ...choice }],
    }) + "\n\n");
    res.end("data: [DONE]\n\n");
  });
  await new Promise<void>(resolve => server.listen(0, "127.0.0.1", resolve));
  try {
    const address = server.address();
    if (!address || typeof address === "string") throw new Error("测试模型启动失败");
    const baseUrl = "http://127.0.0.1:" + address.port;
    await configuredMember(page, "parallel_approval_114");
    await expect(await page.request.put("/api/settings/save", { data: { settings: { providers: [{
      id: "local", label: "测试模型", protocol: "openai-completions", apiUrl: baseUrl + "/v1",
      apiKey: "local-only", enabled: true, models: [{ id: "studio", label: "测试助手" }],
    }] } } })).toBeOK();
    const source = JSON.stringify({
      id: "ink", label: "测试", baseUrl,
      endpoints: {
        image: { path: "/create", b64Path: "images", body: { prompt: "{{prompt}}", n: "{{n}}" } },
        video: { path: "/create", body: { prompt: "{{prompt}}" } },
        audio: { path: "/create", body: { prompt: "{{prompt}}" } },
      },
      models: ["image", "video", "audio"].map(type => ({ id: type, label: type, type, mode: ["text"] })),
    });
    await expect(await page.request.post("/api/providers/media/add", { data: { source } })).toBeOK();
    const projectId = (await (await page.request.post("/api/workspaces/projects", { data: { name: "并行子助手" } })).json()).data.id as number;
    await placeFixtures(page, projectId, "镜头.json", [await uploadFixture(page, projectId)], true);
    await page.goto("/#/workspace?projectId=" + projectId);
    const button = (name: string) => page.getByRole("button", { name, exact: true });
    await button("打开助手").click();

    // 确认无额度输入框、无追加按钮、旧 /api/agent/tasks 接口不可用。
    await expect(page.getByLabel("图片次数")).toHaveCount(0);
    await expect(page.getByText(/追加并继续|仅授权本次任务/)).toHaveCount(0);
    expect((await page.request.post("/api/agent/tasks", { data: { projectId } })).status()).toBeGreaterThanOrEqual(400);

    await switchApprovalMode(page, "自主模式");
    await page.getByRole("textbox", { name: "消息", exact: true }).fill("请先生成一张主镜头图片，再交给两名子助手并行生成东站和西站的图片各一张。");
    await button("发送消息").click();

    await expect.poll(() => sent.length, { timeout: 25000 }).toBeGreaterThanOrEqual(2);
    await expect(page.getByRole("navigation", { name: "子助手进度" })).toBeVisible({ timeout: 20000 });
    await button("停止执行").click();
    const countAfterStop = sent.length;
    for (const res of pending) {
      res.writeHead(200, { "Content-Type": "application/json" }).end(JSON.stringify({ images: [pixel] }));
    }
    await expect(button("停止执行")).toBeHidden({ timeout: 20000 });
    expect(sent).toHaveLength(countAfterStop);
  } finally {
    for (const res of pending) {
      if (!res.writableEnded) res.writeHead(200, { "Content-Type": "application/json" }).end(JSON.stringify({ images: [pixel] }));
    }
    server.closeAllConnections();
    server.close();
  }
});
