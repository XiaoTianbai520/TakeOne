import { readFileSync } from "node:fs";
import { createServer } from "node:http";
import { expect, test, type Page } from "@playwright/test";
import { configuredMember } from "./account";
import { placeFixtures, uploadFixture } from "./placement";

type Action = { name: string; args: object };
const path = "夏日.json";
const scriptPath = "assets/scenario/content.md";
const story = "夏禾身着蓝裙，向列车挥手。";

async function scene(page: Page, account: string) {
  await configuredMember(page, account);
  const projectId = (await (await page.request.post("/api/workspaces/projects", {data:{name:"夏日"}})).json()).data.id;
  const [sourceId] = await placeFixtures(page, projectId, path, [await uploadFixture(page, projectId, "侧面.png")], true);
  const read = async () => (await page.request.get("/api/workspaces/files/read", {params:{projectId,path}})).json();
  const write = (path: string, text: string) => page.request.put("/api/workspaces/files/write", {
    params:{projectId,path}, data:Buffer.from(text), headers:{"Content-Type":"application/octet-stream"},
  });
  const doc = await read();
  doc.nodes.push({id:"scenario",type:"textNode",position:{x:90,y:420},data:{label:"夏日",textPath:scriptPath}});
  await expect(await write(scriptPath, story)).toBeOK();
  await expect(await write(path, JSON.stringify(doc))).toBeOK();
  const results: string[] = [];
  const actions: (() => Action | Promise<Action>)[] = [
    () => ({name:"getCanvasNodes",args:{nodeIds:["scenario"],fields:["data"],dataKeys:["textPath"]}}),
    () => ({name:"read",args:{path:scriptPath}}),
  ];
  const assemble = (plan: object): Action => ({
    name:"assembleSubject",args:{
      scriptNodeId:"scenario", fileId:results[1]?.match(/fileId=([^ ]+)/)?.[1],
      revision:results[1]?.match(/revision=(\d+)/)?.[1], name:"夏禾", category:"角色", description:"蓝裙", ...plan,
    },
  });
  let sequence = 0;
  const sent: string[] = [];
  const delays = new Map<string, Promise<void>>();
  const errors = new Set<string>();
  const model = createServer(async (req,res) => {
    let body = "";
    req.setEncoding("utf8");
    for await (const chunk of req) body += chunk;
    if (req.url === "/audio" || req.url === "/image") {
      sent.push(req.url);
      await delays.get(req.url);
      res.writeHead(errors.has(req.url) ? 400 : 200,{"Content-Type":"application/json"});
      const result = req.url === "/audio" ? readFileSync("tests/e2e/react/fixtures/pulse.mp3").toString("base64")
        : "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=";
      res.end(JSON.stringify(errors.has(req.url) ? {error:"暂时失败"} : {result}));
      return;
    }
    const last = JSON.parse(body).messages.at(-1);
    if (last.role === "tool") results.push(JSON.stringify(last.content).replaceAll("\\", ""));
    const action = await actions[sequence++]?.();
    const delta = action ? {tool_calls:[{index:0,id:"call_"+sequence,type:"function",
      function:{name:action.name,arguments:JSON.stringify(action.args)}}]} : {content:"本轮结束"};
    res.writeHead(200, {"Content-Type":"text/event-stream"});
    for (const choice of [{delta:{role:"assistant",...delta},finish_reason:null},
      {delta:{},finish_reason:action?"tool_calls":"stop"}]) {
      res.write("data: "+JSON.stringify({id:"chatcmpl-assembly",object:"chat.completion.chunk",
        created:Math.floor(Date.now()/1000),model:"studio",choices:[{index:0,...choice}]})+"\n\n");
    }
    res.end("data: [DONE]\n\n");
  });
  await new Promise<void>(resolve => model.listen(0, "127.0.0.1", resolve));
  const address = model.address();
  if (!address || typeof address === "string") throw new Error("测试模型启动失败");
  const baseUrl = "http://127.0.0.1:" + address.port;
  const button = (name: string) => page.getByRole("button",{name,exact:true});
  const start = async () => {
    await expect(await page.request.put("/api/settings/save", {data:{settings:{providers:[{
      id:"local",label:"测试模型",protocol:"openai-completions",apiUrl:baseUrl+"/v1",
      apiKey:"local-only",enabled:true,models:[{id:"studio",label:"测试助手"}],
    }]}}})).toBeOK();
    await generate();
    await page.goto("/#/workspace?projectId="+projectId);
    await button("打开助手").click();
    await page.getByRole("textbox",{name:"消息",exact:true}).fill("按夏日剧本创建夏禾主体");
    await button("发送消息").click();
  };
  const generate = async () => {
    const source = JSON.stringify({
      id:"studio",label:"试拍",baseUrl,
      endpoints:{audio:{path:"/audio",b64Path:"result",body:{text:"{{prompt}}"}},
        image:{path:"/image",b64Path:"result",body:{prompt:"{{prompt}}"}}},
      models:[{id:"speech",label:"试音",type:"audio"},{id:"photo",label:"定妆",type:"image"}],
    });
    await expect(await page.request.post("/api/providers/media/add",{data:{source}})).toBeOK();
  };
  const ids = (index = 2) => [...(results[index] ?? "").matchAll(/"nodeId":"([^"]+)"/g)].map(match => match[1]);
  return {sent, delays, errors, ids, read, start, actions, assemble, results, sourceId, button, projectId, close:()=>model.close()};
}

test("助手按剧本复用当前画布选中的素材，按节点身份绑定",async ({page})=>{
  const s = await scene(page,"subject_reuse102");
  try {
    s.actions.push(()=>s.assemble({imageNodeIds:[s.sourceId]}));
    await s.start();
    await expect(page.getByText("本轮结束")).toBeVisible({timeout:30000});
    expect(s.results[0]).toContain(scriptPath);
    expect(s.results[1]).toContain(story);
    const doc = await s.read();
    expect(s.results[2]).toContain("assembled");
    const target = doc.nodes.at(-1);
    expect(target).toMatchObject({type:"subjectNode",data:{label:"夏禾",subject:{
      category:"角色",description:"蓝裙",images:[{sourceId:s.sourceId,file:doc.nodes[0].data.outputs.image.value}],
    }}});
    expect(doc.edges).toEqual([expect.objectContaining({source:s.sourceId,sourceHandle:"image",target:target.id,targetHandle:"in"})]);
    await expect(page.getByRole("group",{name:"夏禾",exact:true})).toContainText("1 张图片");
  } finally { s.close(); }
});

const image = {mediaType:"image",providerId:"studio",modelId:"photo",prompt:"夏禾，蓝裙"};
const voice = {mediaType:"audio",providerId:"studio",modelId:"speech",prompt:"一路平安"};
const batch = (...shots: object[]) => ({name:"generateMediaBatch",args:{shots}});

for (const late of ["/image", "/audio"]) test("助手按剧本并行确认生成，最后等待 " + late, async ({page})=>{
  test.setTimeout(90000);
  const s = await scene(page, late === "/image" ? "subject_img102" : "subject_au102");
  let release!: () => void;
  s.delays.set(late, new Promise<void>(resolve=>release=resolve));
  try {
    s.actions.push(()=>batch(image,voice),()=>s.assemble({imageNodeIds:[s.ids()[0],s.sourceId],voiceNodeId:s.ids()[1]}));
    await s.start();
    await expect(s.button("确认生成")).toBeVisible();
    expect(s.sent).toHaveLength(0);
    await s.button("确认生成").click();
    await expect.poll(()=>s.sent.length,{timeout:20000}).toBe(2);
    const early = late === "/image" ? "audio" : "image";
    await expect.poll(async ()=>(await s.read()).nodes.find((n:{type:string})=>n.type===early+"GenerationNode")
      ?.data.outputs?.[early]?.value.assetId,{timeout:20000}).toBeTruthy();
    expect((await s.read()).nodes.map((n:{type:string})=>n.type)).toEqual(["imageNode","textNode","imageGenerationNode","audioGenerationNode"]);
    release();
    await expect(page.getByText("本轮结束")).toBeVisible({timeout:30000});
    expect(s.results[3],s.results[2]).toContain("assembled");
    const doc = await s.read();
    const [side, , photo, audio, target] = doc.nodes;
    expect(target.data.subject).toMatchObject({images:[{sourceId:photo.id},{sourceId:side.id}],voice:{sourceId:audio.id}});
    expect(target.data.subject.voice.file.url).toBe("assets/canvas-media/"+audio.data.outputs.audio.value.assetId);
    expect(target.data.subject.images[0].file.url).toBe("assets/canvas-media/"+photo.data.outputs.image.value.assetId);
    expect(doc.edges.map((edge:{source:string})=>edge.source)).toEqual([photo.id,side.id,audio.id]);
    expect(s.sent).toHaveLength(2);
    const history = await page.request.get("/api/asset-library/generation-history",{params:{projectId:s.projectId}});
    expect((await history.json()).data.total).toBe(2);
  } finally { release(); s.close(); }
});

test("助手按剧本缺必要图片时保留音色，重试后仍缺音色时可标注待补", async ({page})=>{
  test.setTimeout(90000);
  const s = await scene(page,"subject_fail102");
  try {
    s.errors.add("/image");
    s.actions.push(()=>batch(image,voice),
      ()=>s.assemble({imageNodeIds:[s.ids()[0]],voiceNodeId:s.ids()[1]}),
      ()=>batch(voice), ()=>batch(voice),
      ()=>s.assemble({imageNodeIds:[s.sourceId],failedVoiceNodeIds:[s.ids(4)[0],s.ids(5)[0]]}));
    await s.start();
    await s.button("确认生成").click();
    await expect.poll(()=>s.results.length,{timeout:30000}).toBe(4);
    expect(s.results[2]).toContain("failed");
    expect(s.results[3]).toContain("必要视觉参考");
    const missing = await s.read();
    expect(missing.nodes[3].data.outputs.audio.value.assetId).toBeTruthy();
    expect(missing.edges).toEqual([]);
    expect(missing.nodes.map((node:{type:string})=>node.type)).not.toContain("subjectNode");
    s.errors.add("/audio");
    let fail!: () => void;
    s.delays.set("/audio", new Promise<void>(resolve=>fail=resolve));
    const running = page.waitForResponse(async response => {
      if (!response.url().includes("/api/ai/media/tasks/by-key?")) return false;
      const task = (await response.json()).data;
      return task.mediaType === "audio" && ["pending","running"].includes(task.status);
    });
    await s.button("确认生成").click();
    await running;
    fail();
    await expect.poll(()=>s.results.length,{timeout:30000}).toBe(5);
    await expect(s.button("确认生成")).toBeVisible();
    // 用户可在确认卡上停留到上一个失败节点保存完，不能因轮询晚到而使重试失效。
    await expect.poll(async ()=>(await s.read()).nodes[4].data.generationFailed).toBe(true);
    await s.button("确认生成").click();
    await expect(page.getByText("本轮结束")).toBeVisible({timeout:30000});
    expect(s.results[6],s.results.slice(4).join(" ")).toContain("音色待补");
    const doc = await s.read();
    expect(doc.nodes.at(-1)).toMatchObject({type:"subjectNode",data:{voicePending:true,subject:{description:"蓝裙",images:[{sourceId:s.sourceId}]}}});
    expect(doc.edges).toHaveLength(1);
    await page.reload();
    await expect(page.getByText(/音色待补/)).toBeVisible();
    await s.button("主体设置").click();
    await s.button("音色").click();
    await s.button("添加 音频生成").click();
    await s.button("保存").click();
    await expect(page.getByText(/含音色/)).toBeVisible();
    await expect(page.getByText(/音色待补/)).toHaveCount(0);
    await expect.poll(async ()=>(await s.read()).nodes.at(-1).data.voicePending).toBeUndefined();
  } finally {s.close();}
});

test("助手按剧本无法越过选材授权、正文版本和素材身份校验", async ({page})=>{
  const s = await scene(page,"subject_denied102");
  try {
    const privateMedia = await uploadFixture(page,s.projectId,"私人.png");
    s.actions.push(
      ()=>s.assemble({imageNodeIds:[s.sourceId],revision:"999"}),
      ()=>s.assemble({imageNodeIds:[privateMedia.id]}),
      ()=>s.assemble({imageNodeIds:[s.sourceId],failedVoiceNodeIds:["invented","again"]}),
      async ()=>{
        const settings = (await (await page.request.get("/api/settings/get")).json()).data;
        settings.personalization = { ...settings.personalization, assetSearch:{canvas:"ask",saved:"ask",uploads:"ask",history:"project"} };
        await page.request.put("/api/settings/save",{data:{settings}});
        return s.assemble({imageNodeIds:[s.sourceId]});
      },
    );
    await s.start();
    await expect(page.getByText("本轮结束")).toBeVisible({timeout:30000});
    expect(s.results[2]).not.toContain("assembled");
    expect(s.results[3]).toContain("当前画布没有指定节点");
    expect(s.results[4]).toContain("音色待补需要");
    expect(s.results[5]).toContain("选材范围");
    expect((await s.read()).nodes).toHaveLength(2);
  } finally { s.close(); }
});

test("助手按剧本复用独立视频，拒绝混用、无图和超时音色", async ({page})=>{
  const s = await scene(page,"subject_video102");
  try {
    const fixture = (file:string) => readFileSync("tests/e2e/react/fixtures/"+file);
    const [videoNodeId,voiceNodeId] = await placeFixtures(page,s.projectId,path,[
      await uploadFixture(page,s.projectId,"列车.webm",fixture("blue-2.webm"),"video/webm"),
      await uploadFixture(page,s.projectId,"对白.ogg",fixture("tone-5.1.ogg"),"audio/ogg"),
    ]);
    s.actions.push(
      ()=>s.assemble({voiceNodeId}),
      ()=>s.assemble({voiceNodeId,imageNodeIds:[s.sourceId]}),
      ()=>s.assemble({videoNodeId,imageNodeIds:[s.sourceId]}),
      ()=>s.assemble({videoNodeId,name:"列车"}),
    );
    await s.start();
    await expect(page.getByText("本轮结束")).toBeVisible({timeout:30000});
    expect(s.results[2]).toContain("必要视觉参考");
    expect(s.results[3]).toContain("2–5 秒");
    expect(s.results[4]).toContain("独立视频");
    expect(s.results[5]).toContain("assembled");
    const doc = await s.read();
    expect(doc.nodes).toHaveLength(5);
    expect(doc.nodes.at(-1).data).toMatchObject({label:"列车 1",subject:{images:[],video:{sourceId:videoNodeId}}});
    expect(doc.edges).toEqual([expect.objectContaining({source:videoNodeId,sourceHandle:"video",targetHandle:"in"})]);
  } finally {s.close();}
});
