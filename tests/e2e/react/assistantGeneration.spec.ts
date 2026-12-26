import { createServer } from "node:http";
import { expect, test } from "@playwright/test";
import { configuredMember } from "./account";

const pixel = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=";
const prompt = "  @夏禾，停在月台前。\n远景  ".repeat(18);

test("助手普通模式确认完整原文，拒绝和取消不提交，同意和重放共提交一次", async ({ page }) => {
  test.setTimeout(120000);
  const sent: unknown[] = [];
  let sequence = 0;
  const model = createServer(async (req, res) => {
    let raw = "";
    req.setEncoding("utf8");
    for await (const chunk of req) raw += chunk;
    if (req.url === "/draw") {
      sent.push(JSON.parse(raw));
      res.writeHead(200, { "Content-Type": "application/json" });
      res.end(JSON.stringify({ images: [pixel, pixel] }));
      return;
    }
    const invoke = JSON.parse(raw).messages.at(-1).role === "user";
    const args = { providerId: "sketch", modelId: "v1", prompt, n: 2, ratio: "16:9", size: "2K" };
    const tool = { index: 0, id: "gen_" + (++sequence), type: "function", function: { name: "generateImage", arguments: JSON.stringify(args) } };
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
      } } },
      models: [{ id: "v1", label: "绘图", type: "image", mode: ["text"], imageSizes: ["2K"], imageRatios: ["16:9"] }],
    });
    await expect(await page.request.post("/api/providers/media/add", { data: { source } })).toBeOK();
    const created = await page.request.post("/api/workspaces/projects", { data: { name: "分镜" } });
    const projectId = (await created.json()).data.id;
    await page.goto("/#/workspace?projectId=" + projectId);
    const button = (name: string) => page.getByRole("button", { name, exact: true });
    await button("打开助手").click();
    for (const action of ["拒绝", "取消", "确认生成"]) {
      await page.getByRole("textbox", { name: "消息", exact: true }).fill("私人指令不要公开，画月台");
      await button("发送消息").click();
      const card = page.getByRole("region", { name: "生成确认" });
      for (const label of ["图片", "2 张", "绘图", "16:9", "2K"]) await expect(card).toContainText(label);
      await expect(card).not.toContainText(/报价|预计消耗|CNY/);
      await expect(card.getByLabel("提示词原文")).toHaveJSProperty("textContent", prompt);
      expect(sent).toHaveLength(0);
      const answer = page.waitForRequest(req => req.url().endsWith("/api/agent/answer"));
      await card.getByRole("button", { name: action, exact: true }).click();
      const payload = (await answer).postDataJSON();
      await expect(button("停止回复")).toBeHidden({ timeout: 30000 });
      if (action === "确认生成") {
        expect((await page.request.post("/api/agent/answer", { data: payload })).status()).toBe(404);
      } else expect(sent).toHaveLength(0);
      if (action !== "确认生成") await button("新建对话").click();
    }
    expect(sent).toEqual([{ prompt, n: 2, size: "2K", ratio: "16:9" }]);
    await button("收起助手").click();
    await expect(page.getByRole("img", { name: /^图片生成/ })).toBeVisible();
    await page.reload();
    await page.getByRole("button", { name: "编辑图片生成" }).last().click();
    await expect(page.getByLabel("原始提示词")).toHaveValue(prompt);
    await expect(button("选择候选 2")).toBeVisible();
    expect(sent).toHaveLength(1);
  } finally {
    model.close();
  }
});
