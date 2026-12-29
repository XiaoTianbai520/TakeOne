import { textCanvas } from "./canvasFixture";
import { createServer } from "node:http";
import { expect, test } from "../browserTest";
import { configuredMember } from "./account";

test("助手交付正文与画布共用同一身份，不展示内部工作记录，原节点被替换时明确提示", async ({ page }) => {
  test.setTimeout(90000);
  const internalNote = ".agent/plan.md";
  let sequence = 0;
  let result = "";
  let canvasFileId = "";
  let readBack = "";
  let names: string[] = [];
  const changes: string[] = [];
  let stale: { nodeId: string; fileId: string; revision: string } | undefined;
  const model = createServer(async (req, res) => {
    let body = "";
    req.setEncoding("utf8");
    for await (const chunk of req) body += chunk;
    const { messages, tools } = JSON.parse(body);
    if (!sequence) names = tools.map((item: { function: { name: string } }) => item.function.name);
    const id = JSON.stringify(messages).replaceAll("\\", "").match(/"node":\{[^}]*?"id":"([0-9a-f-]{36})"/)?.[1];
    if (messages.at(-1).role === "tool") result = JSON.stringify(messages.at(-1).content);
    if (sequence === 11) readBack = result;
    if (sequence === 2 || (sequence >= 5 && sequence <= 8)) changes.push(result.replaceAll("\\", ""));
    const action = [
      { name: "addNode", args: { type: "textNode", label: "正文初稿", position: { x: 180, y: 140 } } },
      { name: "renameNodes", args: { renames: [{ nodeId: id, label: "夜班列车" }] } },
      { name: "getNodeTools", args: { nodeIds: [id] } },
      { name: "nodeTools", args: { nodeId: id, name: "node:setText", args: { text: "列车靠站。" } } },
      { name: "moveNodes", args: { moves: [{ nodeId: id, position: { x: 230, y: 270 } }] } },
      { name: "selectNodes", args: { nodeIds: [id] } },
      { name: "fitCanvas", args: { nodeIds: [id] } },
      { name: "arrangeCanvas", args: {} },
      { name: "write", args: { path: internalNote, content: "内部进度记录。" } },
      { name: "getCanvasNodes", args: { nodeIds: [id], fields: ["data"], dataKeys: ["textPath"] } },
      { name: "readCanvasText", args: { path: "画布1.json", canvasFileId, nodeId: id } },
      undefined,
      {
        name: "nodeTools",
        args: {
          nodeId: stale?.nodeId,
          name: "node:setText",
          args: { text: "过期修改", fileId: stale?.fileId, revision: stale?.revision },
        },
      },
    ][sequence++];
    const delta = action
      ? {
          tool_calls: [
            {
              index: 0,
              id: "call_" + sequence,
              type: "function",
              function: { name: action.name, arguments: JSON.stringify(action.args) },
            },
          ],
        }
      : { content: stale ? "修改结束" : "交付结束" };
    res.writeHead(200, { "Content-Type": "text/event-stream" });
    for (const choice of [
      { delta: { role: "assistant", ...delta }, finish_reason: null },
      { delta: {}, finish_reason: action ? "tool_calls" : "stop" },
    ]) {
      res.write(
        "data: " +
          JSON.stringify({
            id: "chatcmpl-script",
            object: "chat.completion.chunk",
            created: Math.floor(Date.now() / 1000),
            model: "studio",
            choices: [{ index: 0, ...choice }],
          }) +
          "\n\n",
      );
    }
    res.end("data: [DONE]\n\n");
  });
  await new Promise<void>(resolve => model.listen(0, "127.0.0.1", resolve));
  try {
    const address = model.address();
    if (!address || typeof address === "string") throw new Error("测试模型启动失败");
    await configuredMember(page, "assistant_delivery_112");
    await expect(
      await page.request.put("/api/settings/save", {
        data: {
          settings: {
            providers: [
              {
                id: "local",
                label: "测试模型",
                protocol: "openai-completions",
                apiUrl: "http://127.0.0.1:" + address.port + "/v1",
                apiKey: "local-only",
                enabled: true,
                models: [{ id: "studio", label: "测试助手" }],
              },
            ],
          },
        },
      }),
    ).toBeOK();
    const created = await page.request.post("/api/workspaces/projects", { data: { name: "正文交付" } });
    const projectId = (await created.json()).data.id;
    const button = (name: string) => page.getByRole("button", { name, exact: true });
    const script = button("打开正文 夜班列车");
    const editor = page.getByRole("textbox", { name: "编辑文本内容" });
    const read = async (path: string) => {
      const response = await page.request.get("/api/workspaces/files/read", { params: { projectId, path, snapshot: true } });
      await expect(response).toBeOK();
      return (await response.json()).data;
    };
    await page.goto("/#/workspace?projectId=" + projectId);
    await expect(button("切换画布")).toContainText("画布1");
    canvasFileId = (await read("画布1.json")).fileId;
    await button("打开助手").click();
    await page.getByRole("textbox", { name: "消息", exact: true }).fill("写一份正文");
    await button("发送消息").click();
    await expect(page.getByText("交付结束")).toBeVisible({ timeout: 30000 });
    expect(names).toEqual(
      expect.arrayContaining([
        "getCanvas",
        "findCanvasNodes",
        "getCanvasNodes",
        "getCanvasEdges",
        "getNodeTools",
        "nodeTools",
        "addNode",
        "moveNodes",
        "renameNodes",
        "selectNodes",
        "fitCanvas",
        "arrangeCanvas",
        "readCanvasText",
      ]),
    );
    expect(readBack).toContain("列车靠站。");
    expect(changes).toHaveLength(5);
    for (const change of changes) expect(change).toContain('"ok":true');

    // 内部工作记录不得作为项目文档按钮展示
    await expect(page.getByRole("button", { name: /打开文件/ })).toHaveCount(0);

    await expect(script).toBeVisible();
    const card = page.getByRole("group", { name: "夜班列车", exact: true });
    await expect(card).toContainText("列车靠站。");
    const currentNodes = async () => JSON.parse((await read("画布1.json")).text).nodes;
    expect((await currentNodes())[0].position).not.toEqual({ x: 230, y: 270 });
    await button("撤销").click();
    await expect.poll(async () => (await currentNodes())[0].position).toEqual({ x: 230, y: 270 });
    const nodes = await currentNodes();
    expect(nodes).toHaveLength(1);
    expect(nodes[0].data.label).toBe("夜班列车");
    const path = "assets/" + nodes[0].id + "/content.md";
    expect(nodes[0].data).toMatchObject({ textPath: path });
    const original = await read(path);
    expect(original.revision).toBe("1");

    // 交付入口与画布交替修改同一份正文，不创建副本
    await script.click();
    await expect(editor).toHaveText("列车靠站。");
    await editor.press("Control+End");
    await page.keyboard.insertText("门开了。");
    await button("关闭编辑器").click();
    await expect(card).toContainText("门开了。");
    await card.getByRole("button",{name:"编辑正文",exact:true}).click();
    await expect(editor).toHaveText("列车靠站。门开了。");
    await editor.press("Control+End");
    await page.keyboard.insertText("雨停了。");
    await button("关闭编辑器").click();
    await expect(card).toContainText("雨停了。");

    // 跨画布重开后从交付入口切回原画布打开同一正文
    await button("切换画布").click();
    await page.getByRole("menuitem", { name: "新建画布" }).click();
    await page.getByRole("textbox", { name: "画布名称" }).fill("第二集");
    await button("创建画布").click();
    await expect(button("切换画布")).toContainText("第二集");
    await page.reload();
    await button("打开助手").click();
    await script.click();
    await expect(editor).toHaveText("列车靠站。门开了。雨停了。");
    await button("关闭编辑器").click();
    expect(await read(path)).toMatchObject({ fileId: original.fileId, revision: "3", text: "列车靠站。门开了。雨停了。" });
    await expect(button("切换画布")).toContainText("画布1");
    expect(JSON.parse((await read("画布1.json")).text).nodes).toEqual(nodes);
    expect(JSON.parse((await read("第二集.json")).text).nodes).toEqual([]);

    stale = { nodeId: nodes[0].id, fileId: original.fileId, revision: original.revision };
    await page.getByRole("textbox", { name: "消息", exact: true }).fill("尝试改稿");
    await button("发送消息").click();
    await expect(page.getByText("修改结束")).toBeVisible();
    await expect(page.getByText("nodeTools · 失败")).toBeVisible();
    await expect(script).toHaveCount(1);
    expect((await read(path)).text).toBe("列车靠站。门开了。雨停了。");

    // 受绑定的正文不能通过独立文件接口替换。真实地在原画布上重建同名节点。
    expect((await page.request.delete("/api/workspaces/files/remove", {
      data: { projectId, path, expectedFileId: original.fileId, expectedRevision: "3" },
    })).status()).toBe(404);
    expect((await page.request.put("/api/workspaces/files/write", {
      params: { projectId, path, expectedFileId: original.fileId, expectedRevision: "3" },
      data: Buffer.from("不同文件"),
    })).status()).toBe(415);
    expect((await read(path)).text).toBe("列车靠站。门开了。雨停了。");
    const canvas = await read("画布1.json");
    const replacement = await textCanvas(page, projectId, {
      path: "画布1.json", nodeId: crypto.randomUUID(), label: "夜班列车", position: nodes[0].position, text: "不同文件",
    }, canvas);
    expect(replacement.fileId).not.toBe(original.fileId);
    expect(replacement.nodeId).not.toBe(nodes[0].id);
    expect((await read("assets/" + replacement.nodeId + "/content.md")).text).toBe("不同文件");
    await script.click();
    const warning = page.getByRole("dialog", { name: "编辑正文" }).getByRole("alert");
    await expect(warning).toBeVisible();
    await expect(warning).toContainText("无法按同名内容替代");
    await expect(editor).toBeHidden();
  } finally {
    model.close();
  }
});
