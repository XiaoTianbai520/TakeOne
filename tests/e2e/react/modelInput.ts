import { editableCanvas } from "./canvasFixture";
import { readFileSync } from "node:fs";
import { createServer } from "node:http";
import { expect, type Page } from "@playwright/test";
import { configuredMember } from "./account";
import { placeFixtures, uploadFixture } from "./placement";

const pixel = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=";

export async function recordingProvider(waitForOutput?: Promise<void>) {
  const requests: Record<string, unknown>[] = [];
  const shots: object[] = [];
  let sequence = 0;
  const searches: string[] = [];
  type Item = {assetId:string;name:string};
  const tools: {args:object; select?:(items:Item[]) => object[]}[] = [];
  const server = createServer(async (req, res) => {
    let raw = "";
    for await (const chunk of req) raw += chunk;
    if (req.url?.endsWith("/chat/completions")) {
      const last = JSON.parse(raw).messages.at(-1);
      const search = last.role === "user" && tools[0];
      const selected = last.tool_call_id?.startsWith("select_materials_");
      if (selected) {
        // AgentScope 将 String 工具返回值作为 JSON 字符串写入 tool 消息。
        const content = JSON.parse(typeof last.content === "string" ? last.content : last.content[0].text);
        searches.push(content);
        const select = tools.shift()?.select;
        if (select) shots.push(...select(JSON.parse(content).items));
      }
      const invoke = last.role === "user" || selected;
      const tool = { index:0, id:(search ? "select_materials_" : "generation_call_") + ++sequence, type:"function",
        function:search ? {name:"searchLibraryAssets",arguments:JSON.stringify(search.args)}
          : {name:"generateMediaBatch",arguments:JSON.stringify({shots})} };
      res.writeHead(200, {"Content-Type":"text/event-stream"});
      for (const choice of [
        { delta:{role:"assistant",...(invoke ? {tool_calls:[tool]} : {content:"已处理"})},finish_reason:null },
        { delta:{},finish_reason:invoke ? "tool_calls":"stop" },
      ]) res.write("data: " + JSON.stringify({
        id:"chatcmpl-atelier",object:"chat.completion.chunk",created:Math.floor(Date.now()/1000),
        model:"studio",choices:[{index:0,...choice}],
      }) + "\n\n");
      res.end("data: [DONE]\n\n");
      return;
    }
    requests.push(JSON.parse(raw));
    await waitForOutput;
    res.setHeader("Content-Type", "application/json");
    res.end(JSON.stringify(req.url === "/video"
      ? { videos: [readFileSync("tests/e2e/react/fixtures/blue.mp4").toString("base64")] }
      : { images: [pixel] }));
  });
  await new Promise<void>(resolve => server.listen(0, "127.0.0.1", resolve));
  const address = server.address();
  if (!address || typeof address === "string") throw new Error("测试供应商未就绪");
  return { requests, shots, searches, tools, baseUrl: "http://127.0.0.1:" + address.port,
    close() { server.closeAllConnections(); server.close(); } };
}

export async function dressScene(page: Page, account: string, baseUrl: string, assistant = false, withColor = true) {
  await configuredMember(page, account);
  if (assistant) await expect(await page.request.put("/api/settings/save",{data:{settings:{providers:[{
    id:"local",label:"测试模型",protocol:"openai-completions",apiUrl:baseUrl+"/v1",
    apiKey:"local-only",enabled:true,models:[{id:"studio",label:"测试助手"}],
  }]}}})).toBeOK();
  const source = JSON.stringify({
    id: "atelier", label: "画室", baseUrl,
    endpoints: { image: { path: "/create", b64Path: "images", inputFormat: "modelVerseImage",
      body: { prompt: "插画 {{prompt}} · {{ratio}}", ratio: "{{ratio}}", n: "{{n}}",
        ...(assistant ? {model:"{{modelId}}"} : {}) } } },
    models: [
      { id: "sketch", label: "速写", mode: [["imageReference:3"]] },
      ...(withColor ? [{ id: "color", label: "水彩", mode: ["multiReference"] }] : []),
      { id: "plain", label: "素描", mode: ["text"] },
    ].map(model => ({ ...model, type: "image", imageRatios: ["1:1", "4:3"] })),
  });
  await expect(await page.request.post("/api/providers/media/add", { data: { source } })).toBeOK();
  const projectId = (await (await page.request.post("/api/workspaces/projects", {data: {name: "造型"}})).json()).data.id;
  const path = "造型.json";
  const params = { projectId, path };
  await placeFixtures(page, projectId, path, [
    await uploadFixture(page, projectId, "正面.png"),
    await uploadFixture(page, projectId, "侧面.png", Buffer.from(pixel, "base64")),
    await uploadFixture(page, projectId, "站台.png", Buffer.from(pixel, "base64")),
    await uploadFixture(page, projectId, "雨伞.png"),
    await uploadFixture(page, projectId, "声音.ogg", readFileSync("tests/e2e/react/fixtures/tone-2.ogg"), "audio/ogg"),
  ], true);
  const read = async () => (await page.request.get("/api/workspaces/files/read", {params})).json();
  const { doc, write } = await editableCanvas(page, projectId, path);
  const names = ["夏禾","青衣","站台","雨伞","声音"];
  const ids = names.map((name,i) => {
    const node = doc.nodes[i];
    node.position = {x:100+(i%2)*340,y:105+Math.floor(i/2)*360};
    node.data.label = name;
    return node.id as string;
  });
  const prompt = "@夏禾穿@青衣，@夏禾回眸@站台@雨伞";
  const mentions = [{sourceId:ids[0],start:0,end:3},{sourceId:ids[1],start:4,end:7},{sourceId:ids[0],start:8,end:11},
    {sourceId:ids[2],start:13,end:16},{sourceId:ids[3],start:16,end:19}];
  doc.nodes.push({id:"shot",type:"imageNode",width:304,height:178,position:{x:840,y:120},
    data:{label:"造型",prompt,mentions,parameters:{}}});
  for (const source of ids.slice(0,4)) doc.edges.push({id:source+"-shot",source,target:"shot"});
  await write(doc);
  await page.goto("/#/workspace?projectId=" + projectId);
  return {projectId, path, read, write, prompt, mentions,ids};
}

export async function switchApprovalMode(page: Page, mode: "需审批" | "自主模式") {
  const trigger = page.getByRole("button", { name: "切换审批模式", exact: true });
  await expect(trigger).toBeVisible();
  if ((await trigger.textContent())?.includes(mode)) return;
  await trigger.click();
  await page.getByRole("menuitemradio", { name: new RegExp(`^${mode}(?:\\s|$)`) }).click();
  await expect(trigger).toContainText(mode);
}

export async function autonomousScene(
  page: Page,
  _projectId: number,
  _path: string,
  searchGrant?: { canvas?: string; uploads?: string; history?: string; saved?: string },
) {
  const button = (name: string) => page.getByRole("button", { name, exact: true });
  const panel = page.getByRole("complementary", { name: "AI 对话" });
  if (!(await panel.isVisible())) {
    await button("打开助手").click();
    await expect(panel).toBeVisible();
  }
  await switchApprovalMode(page, "自主模式");
  if (searchGrant) {
    const scopeLabels: Record<string, string> = {
      canvas: "本次当前画布",
      history: "本次生成历史",
      uploads: "本次我上传的",
      saved: "本次我保存的",
    };
    const choiceLabels: Record<string, string> = {
      allow: "本次允许",
      project: "本项目",
      all: "全项目",
    };
    await button("本次选材").click();
    for (const [key, value] of Object.entries(searchGrant)) {
      const fieldLabel = scopeLabels[key];
      const optionLabel = value ? choiceLabels[value] : undefined;
      if (!fieldLabel || !optionLabel) continue;
      await page.getByRole("button", { name: new RegExp(fieldLabel) }).click();
      await page.getByRole("option", { name: optionLabel }).click();
    }
    await button("完成选择").click();
  }
  await page.getByRole("textbox", { name: "消息", exact: true }).fill("选择素材，生成镜头");
  const stream = page.waitForResponse(r => r.url().endsWith("/api/agent") && r.request().method() === "POST");
  await button("发送消息").click();
  const response = await stream;
  expect(response.status()).toBe(200);
  await expect(page.getByRole("region", { name:"对话消息" }).getByRole("article").last()).toContainText("已处理",{timeout:30000});
  await expect(button("停止执行")).toBeHidden({ timeout: 30000 });
  return {
    text: (await page.getByRole("region", { name: "对话消息" }).textContent()) ?? "",
  };
}

/** 与真实工作台相同的条件保存、预览和单件提交。仅用于没有打开工作台的契约场景。 */
export async function submitImage(page:Page, projectId:number, path:string, nodeId="shot", replay=false) {
  const { doc, write } = await editableCanvas(page,projectId,path);
  const target = doc.nodes.find((node:{id:string})=>node.id===nodeId);
  const {providerId,modelId,parameters} = target.data;
  const owner = (await (await page.request.get("/api/auth/me")).json()).data.id;
  const snapshot = (await (await page.request.get("/api/workspaces/files/read",{params:{projectId,path,snapshot:true}})).json()).data;
  expect(JSON.parse(snapshot.text)).toEqual(doc);
  const canvasInput = {path,nodeId,fileId:snapshot.fileId,revision:snapshot.revision};
  const input = {projectId,mediaType:"image",providerId,modelId,...parameters,canvasInput};
  const preview = await page.request.post("/api/ai/media/preview",{data:input});
  await expect(preview).toBeOK();
  const idempotencyKey = crypto.randomUUID();
  target.data.generation = {owner,key:idempotencyKey};
  const saved = await write(doc);
  expect(saved.fileId).toBe(canvasInput.fileId);
  const data = {...input,...(await preview.json()).data.fields,idempotencyKey,
    canvasInput:{...canvasInput,revision:saved.revision}};
  const post = () => page.request.post("/api/ai/media/tasks",{data});
  const tasks = await Promise.all(replay ? [post(),post()] : [post()]);
  for (const response of tasks) await expect(response).toBeOK();
  if (replay) expect((await tasks[1]!.json()).data.id).toBe((await tasks[0].json()).data.id);
  return {projectId,idempotencyKey};
}
