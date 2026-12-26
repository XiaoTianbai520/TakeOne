import { readFileSync } from "node:fs";
import { createServer } from "node:http";
import { expect, type Page } from "@playwright/test";
import { configuredMember } from "./account";
import { placeFixtures, uploadFixture } from "./placement";

const pixel = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=";

export async function recordingProvider(waitForOutput?: Promise<void>) {
  const requests: Record<string, unknown>[] = [];
  const shots: object[] = [];
  const server = createServer(async (req, res) => {
    let raw = "";
    for await (const chunk of req) raw += chunk;
    if (req.url?.endsWith("/chat/completions")) {
      const invoke = JSON.parse(raw).messages.at(-1).role === "user";
      const tool = { index:0, id:"subject_call", type:"function",
        function:{name:"generateMediaBatch",arguments:JSON.stringify({shots})} };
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
  return { requests, shots, baseUrl: "http://127.0.0.1:" + address.port,
    close() { server.closeAllConnections(); server.close(); } };
}

export async function dressScene(page: Page, account: string, baseUrl: string, assistant = false) {
  await configuredMember(page, account);
  if (assistant) await expect(await page.request.put("/api/settings/save",{data:{settings:{providers:[{
    id:"local",label:"测试模型",protocol:"openai-completions",apiUrl:baseUrl+"/v1",
    apiKey:"local-only",enabled:true,models:[{id:"studio",label:"测试助手"}],
  }]}}})).toBeOK();
  const source = JSON.stringify({
    id: "atelier", label: "画室", baseUrl,
    endpoints: { image: { path: "/create", b64Path: "images", inputFormat: "modelVerseImage",
      body: { prompt: "插画 {{prompt}} · {{ratio}}", ratio: "{{ratio}}", n: "{{n}}" } } },
    models: [
      { id: "sketch", label: "速写", mode: [["imageReference:3"]] },
      { id: "color", label: "水彩", mode: ["multiReference"] },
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
    await uploadFixture(page, projectId, "声音.ogg", readFileSync("tests/e2e/react/fixtures/tone-2.ogg"), "audio/ogg"),
  ], true);
  const read = async () => (await page.request.get("/api/workspaces/files/read", {params})).json();
  const write = async (data: object) => expect(await page.request.put("/api/workspaces/files/write", {
    params, data: Buffer.from(JSON.stringify(data)), headers: {"Content-Type":"application/octet-stream"},
  })).toBeOK();
  const doc = await read();
  const connect = (source: string, target: string, sourceHandle = "subject") =>
    doc.edges.push({id: source + "-" + target, source, target, sourceHandle, targetHandle: "in"});
  const part = (target: string, i: number, kind = "image") => {
    const node = doc.nodes[i];
    connect(node.id, target, kind);
    const { url, mimeType } = node.data.outputs[kind].value;
    return {sourceId: node.id, file: {url, mimeType}};
  };
  const prompt = "@夏禾穿@青衣，@夏禾回眸";
  const mentions = [{sourceId:"xia",start:0,end:3},{sourceId:"coat",start:4,end:7},{sourceId:"xia",start:8,end:11}];
  doc.nodes.push(
    {id:"xia",type:"subjectNode",position:{x:520,y:80},data:{label:"夏禾",subject:{
      category:"角色",description:"短发",images:[part("xia",0),part("xia",1)],voice:part("xia",2,"audio"),
    }}},
    {id:"coat",type:"subjectNode",position:{x:520,y:440},data:{label:"青衣",subject:{
      category:"服装",description:"",images:[part("coat",1),part("coat",0)],
    }}},
    {id:"shot",type:"imageGenerationNode",position:{x:900,y:120},data:{label:"造型",prompt,mentions}},
  );
  connect("xia","shot");
  connect("coat","shot");
  await write(doc);
  // 上游已换成新结果，主体中的主图仍应固定在首次选中的文件。
  doc.nodes[0].data.outputs = doc.nodes[1].data.outputs;
  await write(doc);
  await page.goto("/#/workspace?projectId=" + projectId);
  return {projectId, path, read, write, prompt, mentions};
}
