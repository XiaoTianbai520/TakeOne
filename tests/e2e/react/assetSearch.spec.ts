import { createServer } from "node:http";
import { expect, test } from "../browserTest";
import { configuredMember } from "./account";
import { switchApprovalMode } from "./modelInput";
import { placeFixtures, uploadFixture } from "./placement";

test("两种审批模式下主助手和子助手只看当前画布，手动放入的节点可被引用", async ({ page }) => {
  test.setTimeout(90000);
  const results: string[] = [];
  const catalogs: string[][] = [];
  let calls = 0;
  const model = createServer(async (req, res) => {
    let raw = "";
    req.setEncoding("utf8");
    for await (const chunk of req) raw += chunk;
    const body = JSON.parse(raw);
    const last = body.messages.at(-1);
    const content = JSON.stringify(last.content);
    const sub = content.includes("委派查找");
    const invoke = last.role === "user";
    if (invoke) catalogs.push(body.tools.map((tool: { function: { name: string } }) => tool.function.name));
    if (last.tool_call_id?.startsWith("nodes_")) results.push(content);
    const tool = { index: 0, id: (sub ? "delegate_" : "nodes_") + (++calls), type: "function", function: sub
      ? { name: "subAgent", arguments: JSON.stringify({ tasks: [{ name: "核对画布", task: "查看当前节点", role: content.includes("列车") ? "scriptwriter" : "prompt_designer" }] }) }
      : { name: "findCanvasNodes", arguments: "{}" } };
    res.writeHead(200, { "Content-Type": "text/event-stream" });
    for (const choice of [
      { delta: { role: "assistant", ...(invoke ? { tool_calls: [tool] } : { content: "完成选材" }) }, finish_reason: null },
      { delta: {}, finish_reason: invoke ? "tool_calls" : "stop" },
    ]) res.write("data: " + JSON.stringify({
      id: "chatcmpl-search", object: "chat.completion.chunk", created: Math.floor(Date.now() / 1000),
      model: "studio", choices: [{ index: 0, ...choice }],
    }) + "\n\n");
    res.end("data: [DONE]\n\n");
  });
  await new Promise<void>(resolve => model.listen(0, "127.0.0.1", resolve));
  try {
    const address = model.address();
    if (!address || typeof address === "string") throw new Error("测试模型启动失败");
    await configuredMember(page, "materials_100");
    await expect(await page.request.put("/api/settings/save", { data: { settings: { providers: [{
      id: "local", label: "测试模型", protocol: "openai-completions", apiUrl: "http://127.0.0.1:" + address.port + "/v1",
      apiKey: "local-only", enabled: true, models: [{ id: "studio", label: "测试助手" }],
    }] } } })).toBeOK();
    const button = (name: string) => page.getByRole("button", { name, exact: true });
    await page.goto("/");
    await button("设置").click();
    await expect(button("外观")).toBeVisible();
    await expect(button("个性化")).toHaveCount(0);
    await button("关闭设置").click();
    async function project(name: string) {
      const response = await page.request.post("/api/workspaces/projects", { data: { name } });
      return (await response.json()).data.id as number;
    }
    const id = await project("主项目");
    const local = await uploadFixture(page, id, "月台.png");
    const [currentId] = await placeFixtures(page, id, "场景.json", [local], true);
    const pending = await uploadFixture(page, id, "列车.png");
    const extra = await uploadFixture(page, await project("外项目"), "列车.png");
    await page.goto("/#/workspace?projectId=" + id);
    await button("打开助手").click();
    await expect(button("切换审批模式")).toBeVisible();
    await expect(button("本次选材")).toHaveCount(0);
    const message = page.getByRole("textbox", { name: "消息", exact: true });
    for (const [index, prompt] of ["查找列车", "委派查找列车", "查找画布", "委派查找画布"].entries()) {
      if (index === 2) {
        await button("素材库").click();
        await button("我上传的").click();
        await button("查看 列车.png").click();
        await button("添加到画布").click();
        await expect(page.getByRole("img", { name: "列车", exact: true })).toBeVisible();
        await switchApprovalMode(page, "自主模式");
      }
      await message.fill(prompt);
      const sending = page.waitForRequest(req => req.url().endsWith("/api/agent") && req.method() === "POST");
      await button("发送消息").click();
      expect((await sending).postDataJSON()).not.toHaveProperty("searchGrant");
      await expect.poll(() => results.length, { timeout: 20000 }).toBe(index + 1);
      expect(results[index]).toContain(currentId);
      expect(results[index]).toContain("月台");
      if (index < 2) expect(results[index]).not.toContain("列车");
      else expect(results[index]).toContain("列车");
      for (const item of [local, pending, extra]) expect(results[index]).not.toContain(item.id);
      await expect(button("停止执行")).toBeHidden();
    }
    expect(catalogs).toHaveLength(6);
    for (const index of [2, 5]) {
      expect(catalogs[index]).not.toContain("addNode");
      expect(catalogs[index]).not.toContain("generateImage");
    }
    for (const names of catalogs) {
      expect(names).toContain("findCanvasNodes");
      for (const name of ["searchLibraryAssets", "placeCanvasMedia", "listLibraryFolders", "copyLibraryAssetToProject",
        "organizeLibraryAsset", "deleteLibraryAsset", "downloadImage", "ffprobe", "ffmpeg"]) {
        expect(names).not.toContain(name);
      }
    }
  } finally {
    model.close();
  }
});
