import { chooseOption } from "./selection";
import { readFileSync } from "node:fs";
import { expect, test, type Page } from "@playwright/test";
import { configuredMember } from "./account";
import { autonomousScene, recordingProvider } from "./modelInput";
import { placeFixtures, uploadFixture } from "./placement";

const video = readFileSync("tests/e2e/react/fixtures/blue-2.webm");
const audio = readFileSync("tests/e2e/react/fixtures/tone-2.ogg");
const url = (bytes: Buffer, mime: string) => "data:" + mime + ";base64," + bytes.toString("base64");

async function scene(page: Page, account: string, baseUrl: string, assistant = false, native = true) {
  await configuredMember(page, account);
  if (assistant) await expect(await page.request.put("/api/settings/save",{data:{settings:{providers:[{
      id:"local",label:"测试模型",protocol:"openai-completions",apiUrl:baseUrl+"/v1",
      apiKey:"local-only",enabled:true,models:[{id:"studio",label:"测试助手"}],
    }]}}})).toBeOK();
  const source = JSON.stringify({
    id:"theatre", label:"影棚", baseUrl,
    endpoints: {
      image: {path:"/image", b64Path:"images", inputFormat:"mediaContent", body:{content:"{{mediaContent}}"}},
      video: {path:"/video", b64Path:"videos", inputFormat:"mediaContent", body:{content:"{{mediaContent}}", sound:"{{generateAudio}}"}},
    },
    modelEndpoints: {
      drawing: {path:"/draw", b64Path:"images", inputFormat:"modelVerseImage", body:{prompt:"{{prompt}}"}},
    },
    models:[
      ...(native ? [{id:"original", type:"image", label:"原片", mode:[["imageReference:1","videoReference:1"]]}] : []),
      {id:"drawing", type:"image", label:"绘画", mode:["singleImage"]},
      {id:"motion", type:"video", label:"有声", audio:"optional",
        mode:[["imageReference:2","videoReference:1","audioReference:1","voiceReference:1"]]},
      {id:"ambient", type:"video", label:"环境", audio:"optional", mode:[["imageReference:2","audioReference:2"]]},
      {id:"first", type:"video", label:"首帧", mode:["singleImage"]},
    ],
  });
  await expect(await page.request.post("/api/providers/media/add",{data:{source}})).toBeOK();
  const projectId = (await (await page.request.post("/api/workspaces/projects",{data:{name:"夜景"}})).json()).data.id;
  const path = "镜头.json";
  const params = {projectId, path};
  await placeFixtures(page, projectId, path, [
    await uploadFixture(page,projectId,"海浪.webm",video,"video/webm"),
    await uploadFixture(page,projectId,"声音.ogg",audio,"audio/ogg"),
    await uploadFixture(page,projectId,"主图.png"),
  ],true);
  const read = async () => (await page.request.get("/api/workspaces/files/read",{params})).json();
  const write = async (doc: object) => expect(await page.request.put("/api/workspaces/files/write",{
    params, data:Buffer.from(JSON.stringify(doc)), headers:{"Content-Type":"application/octet-stream"},
  })).toBeOK();
  const doc = await read();
  const connect = (source:string,target:string,sourceHandle="subject") =>
    doc.edges.push({id:source+"-"+target,source,target,sourceHandle,targetHandle:"in"});
  const part = (target:string,i:number,kind:string) => {
    const node = doc.nodes[i];
    connect(node.id,target,kind);
    const {url,mimeType} = node.data.outputs[kind].value;
    return {sourceId: node.id,file:{url,mimeType}};
  };
  const shot = {id:"shot",type:"imageGenerationNode",position:{x:820,y:90},data:{
    label:"夜景",prompt:"@海面倒映@海面",mentions:[{sourceId:"sea",start:0,end:3},{sourceId:"sea",start:5,end:8}],
  }};
  doc.nodes.push({id:"sea",type:"subjectNode",position:{x:450,y:50},data:{label:"海面",subject:{
    category:"场景",description:"",images:[],video:part("sea",0,"video"),
  }}},shot);
  connect("sea","shot");
  const open = async () => {
    await write(doc);
    await page.goto("/#/workspace?projectId=" + projectId);
    await page.getByRole("button",{name:shot.type.startsWith("image")?"编辑图片生成":"编辑视频生成"}).click();
    await page.getByText("模型输入预览").click();
  };
  return {open,doc,shot,part,connect,read,write,projectId,path};
}

for (const native of [true,false]) test("自主选材视频主体" + (native ? "优先原片" : "自动确认并记录关键帧"), async ({page}) => {
  const provider = await recordingProvider();
  try {
    const {projectId,path,shot,doc,write,read} = await scene(page,"video_105_"+Number(native),provider.baseUrl,true,native);
    await write(doc);
    provider.shots.push({mediaType:"image",providerId:"theatre",modelId:"drawing",prompt:shot.data.prompt,mentions:shot.data.mentions});
    const {steps} = await autonomousScene(page,projectId,path);
    expect(steps).toMatchObject([{status:"completed",used:1,modelLabel:native ? "原片" : "绘画"}]);
    const history = "/api/asset-library/generation-history";
    const {id,version} = (await (await page.request.get(history,{params:{projectId}})).json()).data.items[0];
    const detail = (await (await page.request.get(history+"/"+id)).json()).data;
    if (native) {
      expect(provider.requests).toEqual([{content:[
        {type:"text",text:"海面（视频 1）倒映海面（视频 1）"},
        {type:"video_url",role:"reference_video",video_url:{url:url(video,"video/webm")}},
      ]}]);
      expect(detail.references[0].parts).toMatchObject([{kind:"video",inputIndex:1,keyframe:false}]);
    } else {
      const frame = await page.request.get("/api/asset-library/assets/"+id+"/references/0/1",{params:{version}});
      await expect(frame).toBeOK();
      expect(detail.references[0]).toMatchObject({sourceId:"sea",parts:[
        {kind:"video",inputIndex:null,keyframe:false},{kind:"image",inputIndex:1,keyframe:true},
      ]});
      expect(provider.requests).toEqual([{prompt:"海面（图 1）倒映海面（图 1）",image:url(await frame.body(),"image/jpeg")}]);
    }
    const saved = await read();
    expect(saved.nodes).toHaveLength(doc.nodes.length+1);
    expect(saved.nodes[3]).toEqual(doc.nodes[3]);
  } finally {provider.close();}
});

test("视频主体生图优先原视频且重复提及只发送一次", async ({page}) => {
  const provider = await recordingProvider();
  try {
    const {open} = await scene(page,"original_94",provider.baseUrl);
    await open();
    await chooseOption(page, "生成模型", "原片 · 影棚");
    const text = "海面（视频 1）倒映海面（视频 1）";
    await expect(page.getByLabel("模型收到的文字")).toHaveText(text);
    await expect(page.getByText("视频 1 · 海面 · 主体视频")).toBeVisible();
    expect(provider.requests).toHaveLength(0);
    await page.getByRole("button",{name:"生成图片",exact:true}).click();
    await expect.poll(() => provider.requests).toEqual([{content:[
      {type:"text",text},{type:"video_url",role:"reference_video",video_url:{url:url(video,"video/webm")}},
    ]}]);
  } finally {provider.close();}
});

for (const speak of [true,false]) test("视频主体镜头分开校验普通音频和专属音色，" + (speak?"发声":"无声"), async ({page}) => {
  const provider = await recordingProvider();
  try {
    const {doc,open,part,shot,connect} = await scene(page,"voices_94_"+Number(speak),provider.baseUrl);
    shot.type = "videoGenerationNode";
    doc.nodes.push({id:"xia",type:"subjectNode",position:{x:450,y:390},data:{label:"夏禾",subject:{
      category:"角色",description:"",images:[part("xia",2,"image")],voice:part("xia",1,"audio"),
    }}});
    connect("xia","shot");
    shot.data.prompt = "@海面与@夏禾";
    shot.data.mentions = [{sourceId:"sea",start:0,end:3},{sourceId:"xia",start:4,end:7}];
    if (speak) {
      shot.data.prompt += "@声音";
      shot.data.mentions.push({sourceId:doc.nodes[1].id,start:7,end:10});
      connect(doc.nodes[1].id,"shot","audio");
    }
    await open();
    await chooseOption(page, "生成模型", "有声 · 影棚");
    const text = "海面（视频 1）与夏禾（图 1" + (speak ? "、音色 1）声音（音频 2）":"）");
    if (speak) {
      await page.getByRole("checkbox", { name: "生成音轨" }).press("Space");
      await expect(page.getByRole("checkbox", { name: "生成音轨" })).toBeChecked();
      await expect(page.getByLabel("模型收到的文字")).toHaveText("海面（视频 1）与夏禾（图 1）声音（音频 1）");
      await page.getByRole("checkbox", { name: "夏禾发声" }).press("Space");
      await expect(page.getByRole("checkbox", { name: "夏禾发声" })).toBeChecked();
      await expect(page.getByText("音频 1 · 夏禾 · 专属音色")).toBeVisible();
      await expect(page.getByText(/音频 2 · 声音 · 普通音频/)).toBeVisible();
    }
    await expect(page.getByLabel("模型收到的文字")).toHaveText(text);
    await page.getByRole("button",{name:"生成视频",exact:true}).click();
    const content = [
      {type:"text",text},
      {type:"image_url",role:"reference_image",image_url:{url:expect.stringMatching(/^data:image\/png;base64,/) }},
      {type:"video_url",role:"reference_video",video_url:{url:url(video,"video/webm")}},
      ...(speak ? ["reference_voice","reference_audio"].map(role=>({type:"audio_url",role,audio_url:{url:url(audio,"audio/ogg")}})):[]),
    ];
    await expect.poll(() => provider.requests).toEqual([{content,sound:speak}]);
  } finally {provider.close();}
});

test("视频主体临时关键帧要确认，放弃或伪造确认不生成、不添加素材", async ({page}) => {
  const provider = await recordingProvider();
  try {
    const {open,read,doc,projectId} = await scene(page,"frame_94",provider.baseUrl);
    await open();
    const response = page.waitForResponse(r => r.url().endsWith("/api/ai/media/preview"));
    await chooseOption(page, "生成模型", "绘画 · 影棚");
    const preview = await response;
    const {fields,frames} = (await preview.json()).data;
    expect(frames).toMatchObject([{sourceId:"sea",sha256:expect.any(String)}]);
    const image = page.getByRole("img",{name:"图 1 · 海面 · 视频关键帧"});
    await expect(image).toBeVisible();
    const src = await image.getAttribute("src");
    expect(src).toMatch(/^data:image\/jpeg;base64,/);
    const generate = page.getByRole("button",{name:"生成图片",exact:true});
    await expect(generate).toBeDisabled();
    const {canvasInput: ignored,...detached} = preview.request().postDataJSON();
    expect((await page.request.post("/api/ai/media/tasks",{data:{
      ...detached,...fields,idempotencyKey:crypto.randomUUID(),
    }})).status()).toBe(400);
    for (const confirmedFrames of [undefined,[{sourceId:"other",sha256:frames[0].sha256}],[{sourceId:"sea",sha256:"stale"}]]) {
      const result = await page.request.post("/api/ai/media/tasks",{data:{
        ...preview.request().postDataJSON(),...fields,confirmedFrames,idempotencyKey:crypto.randomUUID(),
      }});
      expect(result.status()).toBe(400);
    }
    await page.getByRole("button",{name:"放弃提帧"}).click();
    await expect(generate).toBeDisabled();
    await expect(image).toBeHidden();
    expect(provider.requests).toHaveLength(0);
    await page.getByRole("button",{name:"重新查看关键帧"}).click();
    const confirm = page.getByRole("button",{name:"确认使用关键帧"});
    await confirm.click();
    await expect(generate).toBeEnabled();
    await chooseOption(page, "生成模型", "原片 · 影棚");
    await expect(page.getByLabel("模型收到的文字")).toHaveText(/视频 1/);
    await chooseOption(page, "生成模型", "绘画 · 影棚");
    await expect(confirm).toBeVisible();
    await expect(generate).toBeDisabled();
    await page.screenshot({path:".tmp/react/frame-review.png",animations:"disabled"});
    await confirm.click();
    await generate.click();
    await expect.poll(() => provider.requests).toEqual([{prompt:"海面（图 1）倒映海面（图 1）",image:src}]);
    const actual = await read();
    expect(actual.nodes).toHaveLength(doc.nodes.length);
    expect(actual.nodes[3].data.subject).toEqual(doc.nodes[3].data.subject);
    const count = async (name:string) => (await (await page.request.get("/api/asset-library/"+name,{params:{projectId}})).json()).data.total;
    await expect.poll(() => count("generation-history")).toBe(1);
    const history = "/api/asset-library/generation-history";
    const {id,version} = (await (await page.request.get(history,{params:{projectId}})).json()).data.items[0];
    const detail = (await (await page.request.get(history + "/" + id)).json()).data;
    expect(detail.references).toMatchObject([{sourceId:"sea",kind:"subject",parts:[
      {kind:"video",role:"主体视频",inputIndex:null,keyframe:false},
      {kind:"image",role:"视频关键帧",inputIndex:1,keyframe:true},
    ]}]);
    const frame = await page.request.get("/api/asset-library/assets/"+id+"/references/0/1",{params:{version}});
    await expect(frame).toBeOK();
    expect("data:image/jpeg;base64,"+(await frame.body()).toString("base64")).toBe(src);
    expect(await count("my-uploads")).toBe(3);
  } finally {provider.close();}
});

test("视频主体助手须先展示关键帧，拒绝不提交，再次同意后只生成一次", async ({page}) => {
  test.setTimeout(90000);
  const provider = await recordingProvider();
  try {
    const {open,shot} = await scene(page,"agent_frames_94",provider.baseUrl,true);
    provider.shots.push({mediaType:"image",providerId:"theatre",modelId:"drawing",prompt:shot.data.prompt,mentions:shot.data.mentions});
    await open();
    const button = (name:string) => page.getByRole("button",{name,exact:true});
    await button("关闭编辑").click();
    await button("打开助手").click();
    for (const name of ["拒绝","确认使用关键帧并生成"]) {
      await page.getByRole("textbox",{name:"消息",exact:true}).fill("参考海面生图");
      await button("发送消息").click();
      const image = page.getByRole("img",{name:"海面 · 视频关键帧"});
      await expect(image).toBeVisible();
      const src = await image.getAttribute("src");
      expect(provider.requests).toHaveLength(0);
      await button(name).click();
      await expect(button("停止回复")).toBeHidden({timeout:30000});
      if (name === "拒绝") {
        expect(provider.requests).toHaveLength(0);
        await button("新建对话").click();
      } else {
        expect(provider.requests).toEqual([{prompt:"海面（图 1）倒映海面（图 1）",image:src}]);
      }
    }
  } finally { provider.close(); }
});

test("视频主体能力冲突不能把主图当首帧，也不能把音色当普通音频",async ({page})=>{
  const provider = await recordingProvider();
  try {
    const {open,doc,shot,part,connect} = await scene(page,"roles_94",provider.baseUrl);
    shot.type="videoGenerationNode";
    doc.edges = doc.edges.filter((edge:{target:string})=>edge.target!==shot.id);
    shot.data.prompt="@夏禾";
    shot.data.mentions=[{sourceId:"xia",start:0,end:3}];
    doc.nodes.push({id:"xia",type:"subjectNode",position:{x:450,y:390},data:{label:"夏禾",subject:{
      category:"角色",description:"",images:[part("xia",2,"image")],voice:part("xia",1,"audio"),
    }}});
    connect("xia","shot");
    await open();
    await chooseOption(page, "生成模型", "首帧 · 影棚");
    await expect(page.getByRole("alert")).toHaveText(/夏禾.*不支持参考图/);
    await expect(page.getByRole("button",{name:"生成视频",exact:true})).toBeDisabled();
    await chooseOption(page, "生成模型", "环境 · 影棚");
    await page.getByRole("checkbox", { name: "生成音轨" }).press("Space");
    await expect(page.getByRole("checkbox", { name: "生成音轨" })).toBeChecked();
    await expect(page.getByLabel("夏禾发声")).toBeDisabled();
    await expect(page.getByLabel("模型收到的文字")).toHaveText("夏禾（图 1）");
    await page.getByRole("button",{name:"生成视频",exact:true}).click();
    await expect.poll(()=>provider.requests).toEqual([{content:[
      {type:"text",text:"夏禾（图 1）"},
      {type:"image_url",role:"reference_image",image_url:{url:expect.stringMatching(/^data:image\/png;base64,/) }},
    ],sound:true}]);
  } finally {provider.close();}
});
