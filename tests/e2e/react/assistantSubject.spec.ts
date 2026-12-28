import { readFileSync } from "node:fs";
import { createServer } from "node:http";
import { expect, test, type Page } from "@playwright/test";
import { configuredMember } from "./account";
import { editableCanvas, saveNodeText } from "./canvasFixture";
import { switchApprovalMode } from "./modelInput";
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
  const { doc, write } = await editableCanvas(page, projectId, path);
  doc.nodes.push({ id: "scenario", type: "textNode", position: { x: 90, y: 420 }, data: { label: "夏日" } });
  const source = await saveNodeText(page, await write(doc), "scenario", story);
  const body = await page.request.post("/api/workspaces/text/read", { data: source });
  expect(body.status()).toBe(200);
  expect((await body.json()).data).toMatchObject({ source, text: story });
  expect((await read()).nodes.at(-1).data.textPath).toBe(scriptPath);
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
    if (req.url === "/audio" || req.url === "/image" || req.url === "/video") {
      sent.push(req.url);
      await delays.get(req.url);
      res.writeHead(errors.has(req.url) ? 400 : 200,{"Content-Type":"application/json"});
      const result = req.url === "/video" ? readFileSync("tests/e2e/react/fixtures/blue.mp4").toString("base64")
        : req.url === "/audio" ? readFileSync("tests/e2e/react/fixtures/pulse.mp3").toString("base64")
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
  const configure = async () => {
    await expect(await page.request.put("/api/settings/save", {data:{settings:{providers:[{
      id:"local",label:"测试模型",protocol:"openai-completions",apiUrl:baseUrl+"/v1",
      apiKey:"local-only",enabled:true,models:[{id:"studio",label:"测试助手"}],
    }]}}})).toBeOK();
    await generate();
  };
  const start = async (promptText = "按夏日剧本创建夏禾主体") => {
    await configure();
    await page.goto("/#/workspace?projectId="+projectId);
    await button("打开助手").click();
    await page.getByRole("textbox",{name:"消息",exact:true}).fill(promptText);
    await button("发送消息").click();
  };
  const generate = async () => {
    const source = JSON.stringify({
      id:"studio",label:"试拍",baseUrl,
      endpoints:{audio:{path:"/audio",b64Path:"result",body:{text:"{{prompt}}"}},
        video:{path:"/video",b64Path:"result",inputFormat:"mediaContent",body:{content:"{{mediaContent}}"}},
        image:{path:"/image",b64Path:"result",body:{prompt:"{{prompt}}"}}},
      models:[{id:"clip",label:"镜头",type:"video",mode:[["imageReference:2"]]},{id:"speech",label:"试音",type:"audio"},{id:"photo",label:"定妆",type:"image"}],
    });
    await expect(await page.request.post("/api/providers/media/add",{data:{source}})).toBeOK();
  };
  const ids = (index = 2) => [...(results[index] ?? "").matchAll(/"nodeId":"([^"]+)"/g)].map(match => match[1]);
  const snapshot = async () => (await (await page.request.get("/api/workspaces/files/read",{
    params:{projectId,path,snapshot:true},
  })).json()).data;
  const auto = async (promptText = "按夏日剧本创建夏禾主体") => {
    await configure();
    await page.goto("/#/workspace?projectId=" + projectId);
    await button("打开助手").click();
    await switchApprovalMode(page, "自主模式");
    await page.getByRole("textbox", { name: "消息", exact: true }).fill(promptText);
    await button("发送消息").click();
    await expect(button("停止执行")).toBeHidden({ timeout: 45000 });
    return (await page.getByRole("region", { name: "对话消息" }).textContent()) ?? "";
  };
  const script = () => ({name:"readCanvasScript",args:{scriptNodeId:"scenario"}});
  const subject = (index:number, plan:object) => assemble({
    fileId:results[index]?.match(/"fileId":"([^"]+)"/)?.[1],
    revision:results[index]?.match(/"revision":"([0-9]+)"/)?.[1],
    canvasRevision:results[index]?.match(/"canvasRevision":"([0-9]+)"/)?.[1], ...plan,
  });
  return {auto,script,subject,snapshot,sent, delays, errors, ids, read, start, actions, assemble, results, sourceId, button, projectId, close:()=>model.close()};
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

test("助手批次首项入队后断流，后项未提交也可恢复首项", async ({page}) => {
  test.setTimeout(90000);
  const s = await scene(page,"assistant_interrupt");
  let release!: () => void;
  s.delays.set("/image", new Promise<void>(resolve=>release=resolve));
  try {
    s.actions.splice(0,2,()=>batch(image,voice));
    const prompt = "请按夏日剧本生成夏禾的定妆图片和配音各一份。";
    await s.start(prompt);
    await expect(s.button("确认生成")).toBeVisible();
    const card = page.getByRole("region", { name: "生成确认" });
    await expect(card.getByLabel("提示词原文")).toHaveText([image.prompt, voice.prompt]);
    expect(s.sent).toEqual([]);
    const tasks = async () => {
      const list = await page.request.get("/api/ai/media/tasks", { params: { projectId: s.projectId } });
      expect(list.status()).toBe(200);
      return (await list.json()).data.map(({ id, mediaType }: { id: string; mediaType: string }) => ({ id, mediaType }));
    };
    expect(await tasks()).toEqual([]);

    // 审批前移除配音模型会导致整批失效，不能把这种拒绝当作离页停止。
    const listed = await page.request.get("/api/providers/media/list");
    expect(listed.status()).toBe(200);
    const [provider] = (await listed.json()).data;
    expect(provider.models).toContainEqual(expect.objectContaining({ id: "speech" }));
    const saveModels = async (revision: string, models: { id: string }[]) => {
      const saved = await page.request.put("/api/providers/media/save", { data: { fileName: provider.fileName, revision, models } });
      expect(saved.status()).toBe(200);
      return (await saved.json()).data;
    };
    const changed = await saveModels(provider.revision, provider.models.filter((item: { id: string }) => item.id !== "speech"));
    await s.button("确认生成").click();
    await expect(page.getByText(/画布或模型设置已更改/)).toBeVisible();
    await expect(page.getByText("本轮结束")).toBeVisible();
    expect(await tasks()).toEqual([]);
    expect(s.sent).toEqual([]);

    // 恢复模型并重新申请，断流时两项都具备派发条件。
    const restored = await saveModels(changed.revision, provider.models);
    expect(restored.models).toEqual(provider.models);
    // 受控对话前两次请求分别返回批次工具和“本轮结束”。
    s.actions[2] = () => batch(image, voice);
    await s.button("新建对话").click();
    await page.getByRole("textbox", { name: "消息", exact: true }).fill(prompt);
    await s.button("发送消息").click();
    await expect(card.getByLabel("提示词原文")).toHaveText([image.prompt, voice.prompt]);
    expect(s.sent).toEqual([]);
    expect(await tasks()).toEqual([]);
    // 只放行确认后的首次核对，阻断所有入队后的画布回调。
    let checks = 0;
    await page.route("**/api/agent/canvasResult", route => checks++ ? route.abort("connectionreset") : route.continue());
    await s.button("确认生成").click();
    await expect.poll(() => s.sent).toEqual(["/image"]);
    await expect(s.button("停止执行")).toBeVisible();
    await page.goto("about:blank");
    expect(checks).toBe(1);
    const snapshot = await s.snapshot();
    const [picture, audio] = JSON.parse(snapshot.text).nodes.slice(-2);
    expect(picture).toMatchObject({ type: "imageGenerationNode", data: { prompt: image.prompt } });
    expect(picture.data.generation.key).toBeTruthy();
    expect(audio).toMatchObject({ type: "audioGenerationNode", data: { prompt: voice.prompt } });
    expect(audio.data).not.toHaveProperty("generation");
    const lookup = async () => {
      const result = await page.request.get("/api/ai/media/tasks/by-key", {
        params: { projectId: s.projectId, idempotencyKey: picture.data.generation.key },
      });
      expect(result.status()).toBe(200);
      return (await result.json()).data;
    };
    // 后项尚未派发，不应有恢复键。按真实节点身份取结果应为 404，项目也仅有首项任务。
    const absent = () => page.request.get("/api/ai/media/tasks/shared-result", {
      params: { projectId: s.projectId, path, fileId: snapshot.fileId, nodeId: audio.id },
    });
    const first = await lookup();
    expect(first).toMatchObject({ status: "running", mediaType: "image" });
    expect((await absent()).status()).toBe(404);
    expect(await tasks()).toEqual([{ id: first.id, mediaType: "image" }]);
    release();
    await page.goto("/#/workspace?projectId=" + s.projectId);
    await expect.poll(async () => (await s.read()).nodes.at(-2).data.outputs?.image?.value.assetId).toBeTruthy();
    const [recovered, draft] = (await s.read()).nodes.slice(-2);
    expect(recovered.id).toBe(picture.id);
    expect(draft).toEqual(audio);
    expect(await lookup()).toMatchObject({
      id: first.id, status: "completed", resultAssets: [{ assetId: recovered.data.outputs.image.value.assetId }],
    });
    expect((await absent()).status()).toBe(404);
    expect(await tasks()).toEqual([{ id: first.id, mediaType: "image" }]);
    expect(s.sent).toEqual(["/image"]);
  } finally { release(); s.close(); }
});

test("自主模式连续生成并组装主体与依赖镜头，无需额度追加", async ({page}) => {
  test.setTimeout(90000);
  const s = await scene(page,"story_resume");
  try {
    s.actions.splice(0, 2,
      () => batch(image),
      s.script,
      () => s.subject(1, { imageNodeIds: [s.ids(0)[0]] }),
      async () => {
        const actor = (await s.read()).nodes.find((node:{type:string})=>node.type==="subjectNode");
        return batch({mediaType:"video",providerId:"studio",modelId:"clip",prompt:"@夏禾 挥手",
          mentions:[{sourceId:actor?.id,start:0,end:3}]});
      });
    await s.auto("按夏日剧本创建夏禾主体并生成挥手视频");
    expect(s.sent).toEqual(["/image","/video"]);
    const doc = await s.read();
    expect(doc.nodes.at(-2).data.subject.images[0].sourceId).toBe(s.ids(0)[0]);
    expect(doc.nodes.at(-1).data.outputs.video.value.url).toBeTruthy();
  } finally { s.close(); }
});

test("助手按剧本单次音色重试两次失败可标记待补", async ({page}) => {
  test.setTimeout(90000);
  const s = await scene(page,"subject_voice_retry");
  try {
    s.errors.add("/audio");
    const single = () => ({name:"generateAudio", args:{providerId:voice.providerId,modelId:voice.modelId,prompt:voice.prompt}});
    s.actions.push(single, single,
      ()=>s.assemble({imageNodeIds:[s.sourceId],failedVoiceNodeIds:[s.ids(2)[0],s.ids(3)[0]]}));
    await s.start();
    await s.button("确认生成").click();
    await expect.poll(()=>s.results.length,{timeout:30000}).toBe(3);
    await s.button("确认生成").click();
    await expect(page.getByText("本轮结束")).toBeVisible({timeout:30000});
    expect(s.sent).toHaveLength(2);
    expect(s.results[4],s.results.slice(2).join(" ")).toContain("音色待补");
    expect((await s.read()).nodes.at(-1).data.voicePending).toBe(true);
  } finally { s.close(); }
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
    // 核对回执送达前先让页面查询一次。此时恢复键已保存，服务端还不能入队。
    await expect(s.button("确认生成")).toBeVisible();
    let resume!: () => void;
    const firstLookup = new Promise<void>(resolve => resume=resolve);
    await page.route("**/api/agent/canvasResult", async route => {
      await firstLookup;
      await route.continue();
    }, {times:1});
    let lookupKey: string | null = null;
    const running = page.waitForResponse(async response => {
      const url = new URL(response.url());
      if (url.pathname !== "/api/ai/media/tasks/by-key") return false;
      expect(url.searchParams.get("projectId")).toBe(String(s.projectId));
      const key = url.searchParams.get("idempotencyKey");
      const body = await response.json();
      if (response.status() === 404) {
        expect(body).toMatchObject({code:404, data:null, message:"媒体生成任务不存在"});
        lookupKey ??= key;
        expect(key).toBe(lookupKey);
        resume();
        return false;
      }
      expect(response.status()).toBe(200);
      expect(body).toMatchObject({code:200, data:{mediaType:expect.any(String), status:expect.any(String)}});
      return key === lookupKey && body.data.mediaType === "audio" && ["pending","running"].includes(body.data.status);
    });
    try {
      await s.button("确认生成").click();
      await running;
      expect(lookupKey).toBeTruthy();
      expect((await s.read()).nodes[4].data.generation.key).toBe(lookupKey);
    } finally {
      resume();
      fail();
    }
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

test("自主组装保留成员的先行编辑，缺图不装配对应主体，独立镜头保留原文和成果", async ({page,browser})=>{
  const s = await scene(page,"subject_conflict106");
  const peer = await browser.newPage();
  let release!: () => void;
  s.delays.set("/image",new Promise<void>(resolve=>release=resolve));
  try {
    const member = await configuredMember(peer,"editor_conflict106");
    await expect(await page.request.post("/api/workspaces/projects/"+s.projectId+"/members",{
      data:{username:member.username},
    })).toBeOK();
    s.actions.splice(0,2,()=>batch(image),s.script,
      ()=>s.subject(1,{name:"缺图",imageNodeIds:[s.ids(0)[0]]}),
      ()=>batch({...image,prompt:"@缺图",mentions:[{sourceId:"missing",start:0,end:3}]},
        {...image,prompt:"蓝裙独立镜头"}),s.script,
      ()=>s.subject(4,{imageNodeIds:[s.ids(3)[1]]}));
    const running = s.auto();
    await expect.poll(()=>s.sent).toEqual(["/image"]);
    const snapshot = await s.snapshot();
    const doc = JSON.parse(snapshot.text);
    doc.nodes.at(-1).data.prompt = "成员已保存";
    await expect(await peer.request.put("/api/workspaces/files/write",{
      params:{projectId:s.projectId,path,expectedRevision:snapshot.revision},
      data:Buffer.from(JSON.stringify(doc)),headers:{"Content-Type":"application/octet-stream"},
    })).toBeOK();
    release();
    await running;
    expect(s.results[1]).toContain(story);
    const saved = await s.read();
    expect(saved.nodes[2].data.prompt).toBe("成员已保存");
    expect(saved.nodes[2].data.outputs).toBeUndefined();
    expect(saved.nodes[3].data.outputs.image.value.assetId).toBeTruthy();
    expect(saved.nodes.slice(4)).toMatchObject([{type:"subjectNode",data:{subject:{images:[{sourceId:s.ids(3)[1]}]}}}]);
    expect(s.sent).toEqual(["/image","/image"]);
    const history = await page.request.get("/api/asset-library/generation-history",{params:{projectId:s.projectId}});
    const {total,items} = (await history.json()).data;
    expect(total).toBe(2);
    const prompts = await Promise.all(items.map(async ({id}:{id:string})=>
      (await (await peer.request.get("/api/asset-library/generation-history/"+id)).json()).data.originalPrompt));
    expect(prompts).toEqual(["蓝裙独立镜头",image.prompt]);
  } finally { release(); s.close(); await peer.close(); }
});

test("自主组装音色重试两次失败后可标音色待补，仅清理本次未使用的失败草稿",async ({page})=>{
  const s = await scene(page,"subject_retry106");
  try {
    s.errors.add("/audio");
    const discard = (nodeId?:string) => ({name:"discardDraft",args:{nodeId,canvasRevision:s.results[4]?.match(/"canvasRevision":"([0-9]+)"/)?.[1]}});
    s.actions.splice(0,2,()=>batch(voice),s.script,
      ()=>s.subject(1,{imageNodeIds:[s.sourceId],failedVoiceNodeIds:[s.ids(0)[0],s.ids(0)[0]]}),
      ()=>batch(voice),s.script,
      ()=>discard(s.sourceId),()=>discard(s.ids(0)[0]),s.script,
      ()=>s.subject(7,{imageNodeIds:[s.sourceId],failedVoiceNodeIds:[s.ids(0)[0],s.ids(3)[0]]}));
    await s.auto();
    expect(s.sent).toEqual(["/audio","/audio"]);
    const saved = await s.read();
    expect(saved.nodes).toMatchObject([{id:s.sourceId},{id:"scenario"},{id:s.ids(3)[0]},
      {type:"subjectNode",data:{voicePending:true,subject:{images:[{sourceId:s.sourceId}]}}}]);
  } finally { s.close(); }
});

test("自主组装先重读成员更新的主体，再按当前版本采用上游新结果，选材授权可撤回",async ({page,browser})=>{
  const s = await scene(page,"subject_update106");
  const peer = await browser.newPage();
  try {
    const member = await configuredMember(peer,"editor_update106");
    await expect(await page.request.post("/api/workspaces/projects/"+s.projectId+"/members",{
      data:{username:member.username},
    })).toBeOK();
    const privateAsset = await uploadFixture(page,s.projectId,"私人.png");
    await placeFixtures(page,s.projectId,path,[await uploadFixture(page,s.projectId,"新造型.png")]);
    const save = async (doc:object) => expect(await peer.request.put("/api/workspaces/files/write",{
      params:{projectId:s.projectId,path},data:Buffer.from(JSON.stringify(doc)),headers:{"Content-Type":"application/octet-stream"},
    })).toBeOK();
    const doc = await s.read();
    const pin = {sourceId:s.sourceId,file:doc.nodes[0].data.outputs.image.value};
    doc.nodes.push({id:"xia",type:"subjectNode",position:{x:870,y:280},data:{
      label:"夏禾",subject:{category:"角色",description:"夜景",images:[pin]},
    }});
    doc.edges.push({id:"main",source:s.sourceId,target:"xia",sourceHandle:"image",targetHandle:"in"});
    await save(doc);
    const get = () => ({name:"getCanvas",args:{}});
    const update = (index:number,extra:object={})=>({name:"updateSubject",args:{
      nodeId:"xia",sourceId:s.sourceId,canvasRevision:s.results[index]?.match(/"canvasRevision":"([0-9]+)"/)?.[1],...extra,
    }});
    s.actions.splice(0,2,get,async ()=>{
      doc.nodes[0].data.outputs = doc.nodes[2].data.outputs;
      doc.nodes[3].data.subject.description = "人工保留";
      await save(doc);
      return update(0,{description:"旧计划"});
    },get,()=>update(2),s.script,
    ()=>s.subject(4,{imageNodeIds:[privateAsset.id]}),
    ()=>s.subject(4,{imageNodeIds:[s.sourceId],revision:"999"}),
    async ()=>{
      const settings = (await (await page.request.get("/api/settings/get")).json()).data;
      settings.personalization = {assetSearch:{canvas:"ask",saved:"ask",uploads:"ask",history:"project"}};
      await page.request.put("/api/settings/save",{data:{settings}});
      return update(4,{description:"不应生效"});
    });
    await s.auto();
    const saved = await s.read();
    expect(saved.nodes).toHaveLength(4);
    expect(saved.nodes[3].data.subject).toMatchObject({description:"人工保留",
      images:[{sourceId:s.sourceId,file:doc.nodes[2].data.outputs.image.value}]});
    expect(saved.edges).toEqual(doc.edges);
    expect(s.sent).toHaveLength(0);
  } finally { s.close(); await peer.close(); }
});
