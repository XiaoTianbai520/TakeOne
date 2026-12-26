import { createServer } from "node:http";
import { expect, test, type Page } from "@playwright/test";
import { configuredMember } from "./account";

const button = (page: Page, name: string) => page.getByRole("button", { name, exact: true });
const panel = (page: Page) => page.getByRole("complementary", { name: "AI 对话" });

async function workspace(page: Page, username: string) {
  await configuredMember(page, username);
  const response = await page.request.post("/api/workspaces/projects", { data: { name: "分镜" } });
  await expect(response).toBeOK();
  const projectId: number = (await response.json()).data.id;
  await page.goto("/#/workspace?projectId=" + projectId);
  await expect(button(page, "打开助手")).toBeVisible();
  return projectId;
}

test("右侧助手默认收起，调宽时保留画布可用区域，键盘可收起", async ({ page }) => {
  await workspace(page, "assistant_layout_77");
  await expect(panel(page)).toBeHidden();
  for (const width of [1280, 2560]) {
    await page.setViewportSize({ width, height: 720 });
    await button(page, "打开助手").click();
    await expect(panel(page)).toBeVisible();
    const start = (await panel(page).boundingBox())!;
    expect(start.x + start.width).toBe(width);
    const handle = page.getByRole("separator", { name: "调整助手宽度" });
    await handle.press("ArrowLeft");
    await expect.poll(async () => (await panel(page).boundingBox())!.width).toBeGreaterThan(start.width);
    const box = (await handle.boundingBox())!;
    await page.mouse.move(box.x + box.width / 2, 100);
    await page.mouse.down();
    await page.mouse.move(start.x - 90, 100);
    await page.mouse.up();
    await expect.poll(async () => (await panel(page).boundingBox())!.width).toBeGreaterThan(start.width + 70);
    expect((await page.getByLabel("画布", { exact: true }).boundingBox())!.width).toBe((await panel(page).boundingBox())!.x);
    await page.keyboard.press("Escape");
    await expect(button(page, "打开助手")).toBeFocused();
  }
});

async function controlledModel(page: Page, ask = false) {
  let finish!: () => void;
  const gate = new Promise<void>(resolve => { finish = resolve; });
  const calls: string[] = [];
  const model = createServer(async (req, res) => {
    let body = "";
    req.setEncoding("utf8");
    for await (const chunk of req) body += chunk;
    calls.push(body);
    res.writeHead(200, { "Content-Type": "text/event-stream" });
    function write(content: string) {
      const event = {
        id: "chatcmpl-local", object: "chat.completion.chunk", created: Math.floor(Date.now() / 1000),
        model: "studio", choices: [{ index: 0, delta: { role: "assistant", content }, finish_reason: content ? null : "stop" }],
      };
      res.write("data: " + JSON.stringify(event) + "\n\n");
    }
    if (ask && calls.length === 1) {
      const fields = [
        { field: "actor", type: "input", title: "角色名", required: true },
        { field: "count", type: "inputNumber", title: "镜头数", required: true },
        { field: "night", type: "switch", title: "夜景" },
        { field: "mood", type: "checkbox", title: "风格", required: true, options: ["宁静", "浪漫"] },
      ];
      const args = { title: "补充角色", question: "谁在码头等船？", fields };
      const tool = { index: 0, id: "call_" + Date.now(), type: "function", function: { name: "askUser", arguments: JSON.stringify(args) } };
      for (const choice of [
        { delta: { role: "assistant", tool_calls: [tool] }, finish_reason: null },
        { delta: {}, finish_reason: "tool_calls" },
      ]) {
        res.write("data: " + JSON.stringify({
          id: "chatcmpl-ask", object: "chat.completion.chunk", created: Math.floor(Date.now() / 1000),
          model: "studio", choices: [{ index: 0, ...choice }],
        }) + "\n\n");
      }
      res.end("data: [DONE]\n\n");
      return;
    }
    write("码头的落日");
    await gate;
    write("映着**渔船**。");
    write("");
    res.end("data: [DONE]\n\n");
  });
  await new Promise<void>(resolve => model.listen(0, "127.0.0.1", resolve));
  const address = model.address();
  if (!address || typeof address === "string") throw new Error("模拟供应商启动失败");
  const saved = await page.request.put("/api/settings/save", { data: { settings: { providers: [{
    id: "local", label: "测试模型", protocol: "openai-completions", apiUrl: "http://127.0.0.1:" + address.port + "/v1",
    apiKey: "local-only", enabled: true, models: [{ id: "studio", label: "测试助手" }],
  }] } } });
  await expect(saved).toBeOK();
  return { calls, finish, close() { finish(); model.close(); } };
}

test("右侧助手流式对话跨画布与历史切换，打开项目文件保持运行，刷新只恢复本人会话", async ({ page, browser }) => {
  test.setTimeout(90000);
  const projectId = await workspace(page, "assistant_stream_77");
  const model = await controlledModel(page);
  const member = await browser.newPage();
  try {
    await page.reload();
    await button(page, "打开助手").click();
    const prompt = "私聊写一个海边镜头";
    await page.getByRole("textbox", { name: "消息", exact: true }).fill(prompt);
    await button(page, "发送消息").click();
    const messages = page.getByRole("region", { name: "对话消息" });
    await expect(messages).toContainText("码头的落日");
    for (const path of ["分镜.md","道具.md"]) {
      await expect(await page.request.put("/api/workspaces/files/write", {
        params:{projectId,path,exclusive:true}, headers:{"Content-Type":"application/octet-stream"}, data:Buffer.from(path),
      })).toBeOK();
      await button(page,"快速打开").click();
      await button(page,"打开 " + path).click();
      await expect(page.getByRole("textbox",{name:"编辑文本内容"})).toHaveText(path);
      await button(page,"关闭编辑器").click();
      await expect(messages).toContainText("码头的落日");
      await expect(button(page, "停止回复")).toBeVisible();
    }
    await button(page, "收起助手").click();
    await button(page, "切换画布").click();
    await page.getByRole("menuitem", { name: "新建画布" }).click();
    await page.getByLabel("画布名称").fill("第二幕");
    await button(page, "创建画布").click();
    await expect(button(page, "切换画布")).toContainText("第二幕");
    await button(page, "打开助手").click();
    await expect(messages).toContainText("码头的落日");
    await button(page, "新建对话").click();
    await expect(messages).not.toContainText(prompt);
    model.finish();
    await button(page, "历史对话").click();
    await page.getByRole("menuitem", { name: new RegExp(prompt) }).click();
    await expect(messages).toContainText("码头的落日映着渔船。");
    await expect(messages.locator("strong")).toHaveText("渔船");
    await expect(button(page, "停止回复")).toBeHidden();
    await page.reload();
    await button(page, "打开助手").click();
    await expect(messages.getByRole("article")).toHaveText([prompt, "码头的落日映着渔船。"]);
    const { data } = await (await page.request.get("/api/agent/list", { params: { projectId } })).json();
    const sessionFile = data.find((item: { name: string }) => item.name === prompt).file;
    const other = await configuredMember(member, "assistant_member_77");
    await expect(await page.request.post("/api/workspaces/projects/" + projectId + "/members", {
      data: { username: other.username },
    })).toBeOK();
    const params = { projectId, sessionFile };
    expect((await member.request.get("/api/agent/get", { params })).status()).toBe(404);
    expect((await (await member.request.get("/api/agent/list", { params: { projectId } })).json()).data).toEqual([]);
    await member.goto(page.url());
    await button(member, "打开助手").click();
    await expect(member.getByRole("textbox", { name: "消息", exact: true })).toBeEnabled();
    await expect(panel(member)).not.toContainText(prompt);
    expect(model.calls).toHaveLength(1);
    expect(model.calls[0]).toContain(prompt);
  } finally {
    model.close();
    await member.close();
  }
});

test("右侧助手断流后只读恢复，刷新等待真实终态，不重发提示词", async ({ page }) => {
  test.setTimeout(60000);
  const projectId = await workspace(page, "assistant_recover_77");
  const model = await controlledModel(page);
  try {
    // 代理只转发首帧，服务端仍在等待模型完成。首次读回也丢失，之后允许重连。
    let upstream: Promise<unknown> | undefined;
    let submissions = 0;
    await page.route("**/api/agent", async route => {
      submissions++;
      const data = route.request().postDataJSON();
      upstream = page.request.post("/api/agent", { data, timeout: 30000 });
      await expect.poll(() => model.calls.length).toBe(1);
      const params = { projectId, sessionFile: data.sessionFile };
      const response = await page.request.get("/api/agent/get", { params });
      const { data: detail } = await response.json();
      expect(detail.running).toBe(true);
      await page.route("**/api/agent/get?*", next => next.abort(), { times: 1 });
      await route.fulfill({ contentType: "application/x-ndjson", body: [
        { type: "session", file: data.sessionFile }, { type: "accepted" },
        { type: "userMessage", id: detail.messages[0].id, content: data.prompt },
        { type: "text", blockId: "first", delta: "码头" },
      ].map(row => JSON.stringify(row)).join("\n") + "\n" });
    });
    await button(page, "打开助手").click();
    await page.getByRole("textbox", { name: "消息", exact: true }).fill("镜头一");
    await button(page, "发送消息").click();
    await expect(panel(page)).toContainText("正在恢复");
    await expect(panel(page)).toContainText("等待回复完成");
    await page.reload();
    await button(page, "打开助手").click();
    await expect(panel(page)).toContainText("等待回复完成");
    model.finish();
    await upstream;
    const messages = page.getByRole("region", { name: "对话消息" });
    await expect(messages.getByRole("article")).toHaveText(["镜头一", "码头的落日映着渔船。"]);
    await expect(panel(page)).not.toContainText("等待回复完成");
    expect(model.calls).toHaveLength(1);
    expect(submissions).toBe(1);
  } finally {
    model.close();
  }
});

test("右侧助手追问使用结构化字段，确认后继续原回复，取消保留中断", async ({ page }) => {
  test.setTimeout(60000);
  await workspace(page, "assistant_question_77");
  const model = await controlledModel(page, true);
  try {
    await button(page, "打开助手").click();
    await page.getByRole("textbox", { name: "消息", exact: true }).fill("先确认角色");
    await button(page, "发送消息").click();
    await expect(panel(page)).toContainText("谁在码头等船？");
    await button(page, "收起助手").click();
    await button(page, "打开助手").click();
    await button(page, "提交回答").click();
    await expect(panel(page)).toContainText("请填写角色名");
    await page.getByLabel("角色名", { exact: true }).fill("夏禾");
    await page.getByLabel("镜头数", { exact: true }).fill("3");
    await page.getByText("宁静", { exact: true }).click();
    model.finish();
    const answer = page.waitForRequest(req => req.url().endsWith("/api/agent/answer"));
    await button(page, "提交回答").click();
    expect((await answer).postDataJSON().values).toEqual({ actor: "夏禾", count: 3, night: false, mood: ["宁静"] });
    await expect(panel(page)).toContainText("码头的落日映着渔船。");
    expect(model.calls).toHaveLength(2);
    expect(model.calls[1]).toContain("夏禾");
    await expect(button(page, "停止回复")).toBeHidden();
    model.calls.length = 0;
    await page.getByRole("textbox", { name: "消息", exact: true }).fill("再确认一次");
    await button(page, "发送消息").click();
    await button(page, "取消提问").click();
    await expect(button(page, "停止回复")).toBeHidden();
    await page.reload();
    await button(page, "打开助手").click();
    await expect(panel(page)).toContainText("回复已中断");
    expect(model.calls).toHaveLength(1);
  } finally {
    model.close();
  }
});

test("右侧助手长对话按顺序显示，流错误保留原文，深浅主题能回看首尾", async ({ page }) => {
  test.setTimeout(60000);
  await workspace(page, "assistant_long_77");
  const file = "long_77.jsonl";
  const messages = Array.from({ length: 300 }, (_, i) => ({
    id: "message" + i, role: i % 2 ? "assistant" : "user", content: "历史镜头 " + i,
    parts: i % 2 ? [{ id: "block" + i, type: "text", content: "历史镜头 " + i }] : [],
  }));
  await page.route("**/api/agent/list?*", route => route.fulfill({ json: { code: 200, data: [
    { file, name: "海边分镜", modified: new Date().toISOString(), messageCount: messages.length },
  ] } }));
  await page.route("**/api/agent/get?*", route => route.fulfill({ json: { code: 200, data: {
    file, name: "海边分镜", messages, running: false,
  } } }));
  await page.route("**/api/agent", route => route.fulfill({ contentType: "application/x-ndjson", body: [
    { type: "session", file }, { type: "accepted" }, { type: "userMessage", id: "test", content: "续写" },
    { type: "thinking", blockId: "a", delta: "思考中" }, { type: "text", blockId: "b", delta: "已知" },
    { type: "tool", blockId: "c", tool: { name: "workspace", id: "c", status: "running" } },
    { type: "tool", blockId: "c", tool: { name: "workspace", id: "c", status: "error", result: "没有文件" } },
    { type: "text", blockId: "d", content: "尚未找到", done: true },
    { type: "error", message: "模型服务已离线" }, { type: "done" },
  ].map(row => JSON.stringify(row)).join("\n") }));
  await button(page, "打开助手").click();
  const region = page.getByRole("region", { name: "对话消息" });
  await expect(region.getByText("历史镜头 299", { exact: true })).toBeInViewport();
  for (const theme of ["dark", "light"]) {
    if (theme === "light") {
      await button(page, "设置").click();
      await page.getByText("浅色", { exact: true }).click();
      await expect(page.locator("body")).toHaveCSS("color-scheme", "light");
      await page.keyboard.press("Escape");
    }
    await region.evaluate(node => { node.scrollTop = 0; });
    await expect(region.getByText("历史镜头 0", { exact: true })).toBeInViewport();
    await region.evaluate(node => { node.scrollTop = node.scrollHeight; });
    await expect(region.getByText("历史镜头 299", { exact: true })).toBeInViewport();
    await page.screenshot({ path: ".tmp/react/assistant-" + theme + ".png", animations: "disabled" });
  }
  await page.getByRole("textbox", { name: "消息", exact: true }).fill("续写");
  await button(page, "发送消息").click();
  await expect(region.getByRole("alert")).toBeInViewport();
  await expect(region).toContainText(/续写.*已知.*workspace.*失败.*没有文件.*尚未找到.*模型服务已离线/s);
  await expect(region.getByText("workspace · 失败")).toHaveCount(1);
});

test("右侧助手拒绝发送时草稿可修正，子助手内容独立，回复不串线", async ({ page }) => {
  await workspace(page, "assistant_child_77");
  const child = "child-77.jsonl";
  await page.route("**/api/agent", route => {
    const { sessionFile: file, prompt } = route.request().postDataJSON();
    if (prompt === "第一稿") return route.fulfill({ status: 409, json: { code: 409, message: "会话被占用" } });
    const agent = { file: child, parentFile: file, name: "编剧", status: "running", task: "补充人物" };
    return route.fulfill({ contentType: "application/x-ndjson", body: [
      { type: "session", file }, { type: "accepted" }, { type: "userMessage", id: "first", content: prompt },
      { type: "text", blockId: "a", delta: "开始准备" },
      { type: "subAgent", agent },
      { type: "subAgentEvent", file: child, event: { type: "text", blockId: "a", delta: "子对话内容" } },
      { type: "subAgentEvent", file: child, event: { type: "done" } },
      { type: "subAgent", agent: { ...agent, status: "completed", result: "人物已就绪" } },
      { type: "text", blockId: "b", delta: "准备就绪" }, { type: "done" },
    ].map(row => JSON.stringify(row)).join("\n") });
  });
  await button(page, "打开助手").click();
  const input = page.getByRole("textbox", { name: "消息", exact: true });
  await input.fill("第一稿");
  await button(page, "发送消息").click();
  await expect(panel(page).getByRole("alert")).toHaveText("会话被占用");
  await expect(input).toHaveValue("第一稿");
  await input.fill("修改稿");
  await button(page, "发送消息").click();
  const region = page.getByRole("region", { name: "对话消息" });
  await expect(region).toContainText("准备就绪");
  await expect(region).not.toContainText("子对话内容");
  await button(page, "查看子对话 编剧").click();
  await expect(region).toContainText("子对话内容");
  await button(page, "返回主对话").click();
  await expect(region).toContainText("修改稿");
});
