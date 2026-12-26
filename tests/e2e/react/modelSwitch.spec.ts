import { expect, test, type Page } from "@playwright/test";
import { dressScene, recordingProvider } from "./modelInput";

async function videoScene(page: Page, user: string, baseUrl: string) {
  const scene = await dressScene(page, user, baseUrl);
  const source = JSON.stringify({
    id:"theatre", label:"摄影棚", baseUrl,
    endpoints:{ video:{ path:"/video", b64Path:"videos", inputFormat:"mediaContent",
      body:{content:"{{mediaContent}}",sound:"{{generateAudio}}",duration:"{{duration}}",resolution:"{{resolution}}",ratio:"{{ratio}}"}}},
    models:[
      {id:"stage", label:"舞台", type:"video", audio:"optional", mode:[["imageReference:4"]],
        supportedRatios:["16:9","9:16"], durationResolutionMap:[{duration:[5,8],resolution:["720p","1080p"]}]},
      {id:"plain", label:"文生视频", type:"video", audio:false, mode:["text"],
        supportedRatios:["16:9"], durationResolutionMap:[{duration:[5],resolution:["720p"]}]},
      {id:"short", label:"短片", type:"video", audio:false, mode:[["imageReference:4"]],
        supportedRatios:["16:9"], durationResolutionMap:[{duration:[5],resolution:["720p"]}]},
    ],
  });
  await expect(await page.request.post("/api/providers/media/add",{data:{source}})).toBeOK();
  const doc = await scene.read();
  const target = doc.nodes.at(-1);
  target.type = "videoGenerationNode";
  Object.assign(target.data, {model:JSON.stringify(["theatre","retired"]), modelLabel:"原片场",
    duration:8, resolution:"1080p", ratio:"9:16", generateAudio:true});
  await scene.write(doc);
  await page.reload();
  await page.getByRole("button",{name:"编辑视频生成"}).click();
  return {...scene, doc, target};
}

test("换模型时保留下线模型草稿，纯文字视频拒绝全部参考，切回按绑定发送一次", async ({page}) => {
  const provider = await recordingProvider();
  try {
    await page.setViewportSize({width:1280,height:720});
    const {read,doc,target,prompt} = await videoScene(page,"switch_video_95",provider.baseUrl);
    const model = page.getByLabel("生成模型");
    const generate = page.getByRole("button",{name:"生成视频",exact:true});
    await expect(model.locator("option:checked")).toContainText("原片场");
    await expect(page.getByLabel("原始提示词")).toBeEditable();
    await expect(page.getByLabel("时长",{exact:true})).toHaveValue("8");
    await expect(page.getByLabel("生成音轨")).toBeChecked();
    await expect(generate).toBeDisabled();
    await model.selectOption({label:"舞台 · 摄影棚"});
    await page.getByText("模型输入预览").click();
    const text = "夏禾（图 1、图 2，短发）穿青衣（图 3、图 4），夏禾（图 1、图 2，短发）回眸";
    await expect(page.getByLabel("模型收到的文字")).toHaveText(text);
    const response = page.waitForResponse(r => r.url().endsWith("/api/ai/media/preview") && r.request().postDataJSON().modelId === "plain");
    await model.selectOption({label:"文生视频 · 摄影棚"});
    await expect(page.getByRole("alert")).toContainText(/夏禾.*青衣.*4 张.*不支持参考图/);
    await expect(page.getByLabel("生成音轨")).toBeChecked();
    await expect(page.getByLabel("原始提示词")).toHaveValue(prompt);
    await page.screenshot({path:".tmp/react/switch-conflict.png",animations:"disabled"});
    await expect(generate).toBeDisabled();
    const snapshot = await read();
    expect(snapshot.nodes.at(-1).data).toMatchObject({...target.data,model:JSON.stringify(["theatre","plain"]),modelLabel:"文生视频"});
    expect(snapshot.edges).toEqual(doc.edges);
    const failed = (await response).request().postDataJSON();
    const rejected = await page.request.post("/api/ai/media/tasks",{data:{...failed,
      prompt,mode:"text",idempotencyKey:crypto.randomUUID()}});
    expect(rejected.status()).toBe(400);
    expect(provider.requests).toHaveLength(0);
    await model.selectOption({label:"舞台 · 摄影棚"});
    await expect(page.getByLabel("模型收到的文字")).toHaveText(text);
    await expect(generate).toBeInViewport({ratio:1});
    await generate.click();
    await expect.poll(() => provider.requests).toEqual([{content:[{type:"text",text},
      ...Array(4).fill({type:"image_url",role:"reference_image",image_url:{url:expect.stringMatching(/^data:image\/png;base64,/)}})],
      duration:8, resolution:"1080p", ratio:"9:16", sound:true}]);
  } finally {provider.close();}
});

test("换模型调整参数先暂存，取消恢复全部原值，确认后才允许生成", async ({page}) => {
  const provider = await recordingProvider();
  try {
    const {read, target} = await videoScene(page,"switch_params_95",provider.baseUrl);
    const button = (name:string) => page.getByRole("button",{name,exact:true});
    await page.getByLabel("生成模型").selectOption({label:"短片 · 摄影棚"});
    const summary = page.getByRole("region",{name:"参数冲突"});
    await expect(summary).toContainText(/8.*5.*1080p.*720p.*9:16.*16:9.*开启.*关闭/);
    await expect(button("生成视频")).toBeDisabled();
    const adjust = async () => {
      await page.getByLabel("时长",{exact:true}).selectOption("5");
      await page.getByLabel("分辨率",{exact:true}).selectOption("720p");
      await page.getByLabel("画面比例",{exact:true}).selectOption("16:9");
      await button("改为关闭音轨").click();
      await expect(button("生成视频")).toBeDisabled();
    };
    await adjust();
    await button("取消调整").click();
    await expect(page.getByLabel("时长",{exact:true})).toHaveValue("8");
    await expect(page.getByLabel("生成音轨")).toBeChecked();
    await expect.poll(async () => (await read()).nodes.at(-1).data).toMatchObject({...target.data,
      model:JSON.stringify(["theatre","short"]), modelLabel:"短片"});
    await adjust();
    await button("确认调整").click();
    await expect(button("生成视频")).toBeEnabled();
    await page.reload();
    await button("编辑视频生成").click();
    await expect(page.getByLabel("时长",{exact:true})).toHaveValue("5");
    await expect(page.getByLabel("分辨率",{exact:true})).toHaveValue("720p");
    await expect(page.getByLabel("画面比例",{exact:true})).toHaveValue("16:9");
    await expect(page.getByLabel("生成音轨")).not.toBeChecked();
    await expect(button("生成视频")).toBeEnabled();
    expect(provider.requests).toHaveLength(0);
  } finally {provider.close();}
});

test("换模型超限时更换完整主体可取消，仅改本镜头的绑定并重新编号", async ({page}) => {
  const provider = await recordingProvider();
  try {
    const {read, write, prompt, mentions} = await dressScene(page,"switch_subject_95",provider.baseUrl);
    const doc = await read();
    const shot = doc.nodes.at(-1);
    const original = prompt + "，手写 @夏禾";
    shot.data.prompt = original;
    const image = doc.nodes.find((node:{id:string}) => node.id === "coat").data.subject.images[0];
    doc.nodes.push({id:"autumn",type:"subjectNode",position:{x:520,y:810},data:{label:"秋",subject:{
      category:"角色",description:"长发",images:[image],
    }}});
    doc.edges.push({id:"hair",source:image.sourceId,target:"autumn",sourceHandle:"image",targetHandle:"in"});
    await write(doc);
    await page.reload();
    const button = (name:string) => page.getByRole("button",{name,exact:true});
    await button("编辑图片生成").click();
    await page.getByLabel("生成模型").selectOption({label:"速写 · 画室"});
    await page.getByText("模型输入预览").click();
    await expect(page.getByRole("alert")).toContainText(/夏禾.*青衣.*4.*3/);
    const choose = async () => {
      await button("查看提及 夏禾").first().click();
      await page.getByLabel("更换主体",{exact:true}).selectOption("autumn");
    };
    await choose();
    await page.screenshot({path:".tmp/react/switch-subject.png",animations:"disabled"});
    await button("取消更换").click();
    await expect(page.getByLabel("原始提示词")).toHaveValue(original);
    expect((await read()).edges).toEqual(doc.edges);
    expect((await read()).nodes.find((node:{id:string}) => node.id === "shot").data.mentions).toEqual(mentions);
    await choose();
    await button("确认更换").click();
    const result = "@秋穿@青衣，@秋回眸，手写 @夏禾";
    await expect(page.getByLabel("原始提示词")).toHaveValue(result);
    const text = "插画 秋（图 1，长发）穿青衣（图 2、图 3），秋（图 1，长发）回眸，手写 @夏禾 · 1:1";
    await expect(page.getByLabel("模型收到的文字")).toHaveText(text);
    const snapshot = await read();
    expect(snapshot.edges.filter((edge:{target:string}) => edge.target === "shot")
      .map((edge:{source:string}) => edge.source).sort()).toEqual(["autumn","coat"]);
    expect(snapshot.nodes.filter((n:{id:string}) => n.id !== "shot")).toEqual(doc.nodes.filter((n:{id:string}) => n.id !== "shot"));
    expect(provider.requests).toHaveLength(0);
    await button("生成图片").click();
    await expect.poll(() => provider.requests).toEqual([{prompt:text,ratio:"1:1",n:1,
      images:Array(3).fill(expect.stringMatching(/^data:image\/png;base64,/))}]);
  } finally {provider.close();}
});

test("换模型后服务端复核未声明的图片参数和过期画布，拒绝直接提交", async ({page}) => {
  const provider = await recordingProvider();
  try {
    const {projectId,path,read,write} = await dressScene(page,"switch_api_95",provider.baseUrl);
    const doc = await read();
    const data = doc.nodes.at(-1).data;
    Object.assign(data, {model:JSON.stringify(["atelier","color"]),n:1,ratio:"1:1"});
    await write(doc);
    const snapshot = async () => (await (await page.request.get("/api/workspaces/files/read",{
      params:{projectId,path,snapshot:true},
    })).json()).data.revision;
    const input = {providerId:"atelier",modelId:"color",projectId,mediaType:"image",n:1,ratio:"1:1",
      canvasInput:{path,nodeId:"shot",revision:await snapshot()}};
    const preview = await page.request.post("/api/ai/media/preview",{data:input});
    await expect(preview).toBeOK();
    const fields = (await preview.json()).data.fields;
    const submit = (params:object) => page.request.post("/api/ai/media/tasks",{
      data:{...input,...fields,...params,idempotencyKey:crypto.randomUUID()},
    });
    data.size = "4K";
    await write(doc);
    expect((await submit({})).status()).toBe(409);
    const invalid = {size:"4K",canvasInput:{...input.canvasInput,revision:await snapshot()}};
    expect((await page.request.post("/api/ai/media/preview",{data:{...input,...invalid}})).status()).toBe(400);
    expect((await submit(invalid)).status()).toBe(400);
    expect(provider.requests).toHaveLength(0);
  } finally {provider.close();}
});

test("换模型试选另一模型后切回，原先未指定的参数仍使用原模型默认值", async ({page}) => {
  const provider = await recordingProvider();
  try {
    const {read} = await dressScene(page,"switch_implicit_95",provider.baseUrl);
    const source = JSON.stringify({
      id:"print",label:"画册",baseUrl:provider.baseUrl,
      endpoints:{image:{path:"/print",b64Path:"images",inputFormat:"modelVerseImage",body:{prompt:"{{prompt}}"}}},
      models:[{id:"ink",type:"image",label:"墨线",mode:["multiReference"]}],
    });
    await expect(await page.request.post("/api/providers/media/add",{data:{source}})).toBeOK();
    await page.reload();
    await page.getByRole("button",{name:"编辑图片生成"}).click();
    const model = page.getByLabel("生成模型");
    const generate = page.getByRole("button",{name:"生成图片",exact:true});
    await model.selectOption({label:"墨线 · 画册"});
    await expect(generate).toBeEnabled();
    await model.selectOption({label:"素描 · 画室"});
    await expect(page.getByRole("status").filter({hasText:"不支持参考图"})).toBeVisible();
    await model.selectOption({label:"墨线 · 画册"});
    await expect(generate).toBeEnabled();
    expect((await read()).nodes.at(-1).data.ratio).toBeUndefined();
    expect(provider.requests).toHaveLength(0);
  } finally {provider.close();}
});
