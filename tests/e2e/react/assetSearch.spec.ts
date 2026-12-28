import { createServer } from "node:http";
import { expect, test } from "@playwright/test";
import { configuredMember } from "./account";
import { switchApprovalMode } from "./modelInput";
import { placeFixtures, uploadFixture } from "./placement";

test("助手选材偏好由账号保存，需审批和自主模式的子助手只继承本次扩展", async ({ page }) => {
  test.setTimeout(90000);
  const results: string[] = [];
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
    if (!invoke && !body.tools?.some((tool: { function: { name: string } }) => tool.function.name === "subAgent")) {
      results.push(content);
    }
    const tool = { index: 0, id: "search_" + (++calls), type: "function", function: sub
      ? { name: "subAgent", arguments: JSON.stringify({ tasks: [{ name: "搜索", task: "选材", role: "general" }] }) }
      : { name: "searchLibraryAssets", arguments: JSON.stringify({ scope: "uploads" }) } };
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
    await button("个性化").click();
    const field = (name: string) => page.getByRole("button", { name: new RegExp(name) });
    for (const [name, value] of Object.entries({ 当前画布: "可主动搜索", 生成历史: "本项目", 我上传的: "仅在我要求时", 我保存的: "仅在我要求时" })) {
      await expect(field(name)).toContainText(value);
    }
    await field("我上传的").click();
    await page.getByRole("option", { name: "本项目" }).click();
    await expect(field("我上传的")).toContainText("本项目");
    await page.reload();
    await button("设置").click();
    await button("个性化").click();
    await expect(field("我上传的")).toContainText("本项目");
    await button("关闭设置").click();
    async function project(name: string) {
      const response = await page.request.post("/api/workspaces/projects", { data: { name } });
      return (await response.json()).data.id as number;
    }
    const id = await project("主项目");
    const local = await uploadFixture(page, id, "月台.png");
    await placeFixtures(page, id, "场景.json", [local], true);
    const extra = await uploadFixture(page, await project("外项目"), "列车.png");
    await page.goto("/#/workspace?projectId=" + id);
    await button("打开助手").click();
    for (const [index, mode] of ["需审批", "下次", "自主"].entries()) {
      await page.getByRole("textbox", { name: "消息", exact: true }).fill("委派查找" + mode);
      if (mode !== "下次") {
        await button("本次选材").click();
        await field("本次我上传的").click();
        await page.getByRole("option", { name: "全项目" }).click();
        await button("完成选择").click();
      }
      if (mode === "自主") await switchApprovalMode(page, "自主模式");
      await button("发送消息").click();
      await expect.poll(() => results.length).toBe(index + 1);
      expect(results[index]).toContain(local.id);
      if (mode === "下次") expect(results[index]).not.toContain(extra.id);
      else expect(results[index]).toContain(extra.id);
      await expect(button("停止执行")).toBeHidden();
    }
    const settings = await page.request.get("/api/settings/get");
    expect((await settings.json()).data.personalization.assetSearch.uploads).toBe("project");
  } finally {
    model.close();
  }
});
