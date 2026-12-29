import { chooseOption, selection } from "./selection";
import { expect, test, type Page } from "../browserTest";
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
  target.type = "videoNode";
  Object.assign(target.data, {providerId:"theatre",modelId:"retired",parameters:{
    duration:8, resolution:"1080p", ratio:"9:16", generateAudio:true}});
  await scene.write(doc);
  await page.reload();
  await page.getByRole("heading",{name:"造型",exact:true}).click();
  return {...scene, doc, target};
}

test("换模型时保留下线模型草稿，纯文字视频拒绝全部参考，切回按绑定发送一次", async ({page}) => {
  const provider = await recordingProvider();
  try {
    await page.setViewportSize({width:1280,height:720});
    const {read,doc,target,prompt} = await videoScene(page,"switch_video_95",provider.baseUrl);
    const generate = page.getByRole("button",{name:"生成",exact:true});
    await expect(selection(page,"模型")).toContainText("模型不可用");
    await expect(page.getByLabel("创作提示词")).toHaveValue(prompt);
    await expect(generate).toBeDisabled();
    await chooseOption(page,"模型","舞台");
    await page.getByRole("button",{name:"更多设置"}).click();
    await expect(selection(page,"时长")).toContainText("8 秒");
    await expect(page.getByLabel("生成音轨")).toBeChecked();
    await page.getByText("模型输入预览").click();
    const text = "图1穿图2，图1回眸图3图4";
    await expect(page.getByLabel("模型收到的文字")).toHaveText(text);
    await chooseOption(page,"模型","文生视频");
    await expect(page.getByRole("alert")).toContainText("时长");
    await expect(generate).toBeDisabled();
    await expect.poll(async () => (await read()).nodes.at(-1).data).toEqual({...target.data,modelId:"plain"});
    expect((await read()).edges).toEqual(doc.edges);
    expect(provider.requests).toHaveLength(0);
    await chooseOption(page,"模型","舞台");
    await expect(page.getByLabel("模型收到的文字")).toHaveText(text);
    await generate.click();
    await expect.poll(() => provider.requests).toEqual([{content:[{type:"text",text},
      ...Array(4).fill({type:"image_url",role:"reference_image",image_url:{url:expect.stringMatching(/^data:image\/png;base64,/)}})],
      duration:8,resolution:"1080p",ratio:"9:16",sound:true}]);
  } finally {provider.close();}
});

test("换模型遇到多项冲突逐项修正后才可生成，保存后重开", async ({page}) => {
  const provider = await recordingProvider();
  try {
    const {read} = await videoScene(page,"switch_params_95",provider.baseUrl);
    const button = (name:string) => page.getByRole("button",{name,exact:true});
    await chooseOption(page, "模型", "短片");
    const summary = page.getByRole("alert");
    for (const issue of ["8 秒","1080p","9:16","开启"]) await expect(summary).toContainText(issue);
    await expect(button("生成")).toBeDisabled();
    await chooseOption(page,"时长","5 秒");
    await chooseOption(page,"画面比例","16:9");
    await expect(button("生成")).toBeDisabled();
    await button("更多设置").click();
    await button("改为关闭音轨").click();
    await expect(button("生成")).toBeEnabled();
    expect((await read()).nodes.at(-1).data.parameters).toEqual({duration:5,resolution:"720p",ratio:"16:9",generateAudio:false});
    await page.reload();
    await page.getByRole("heading",{name:"造型",exact:true}).click();
    await button("更多设置").click();
    await expect(selection(page,"时长")).toContainText("5 秒");
    await expect(selection(page,"分辨率")).toContainText("720p");
    await expect(selection(page,"画面比例")).toContainText("16:9");
    await expect(page.getByLabel("生成音轨")).not.toBeChecked();
    await expect(button("生成")).toBeEnabled();
    expect(provider.requests).toHaveLength(0);
  } finally {provider.close();}
});

test("换模型超限移除一个来源，仅改本镜头绑定并重新编号", async ({page}) => {
  const provider = await recordingProvider();
  try {
    const {read,ids} = await dressScene(page,"switch_refs_95",provider.baseUrl);
    const before = await read();
    await page.getByRole("heading",{name:"造型",exact:true}).click();
    await chooseOption(page,"模型","速写");
    await expect(page.getByRole("alert")).toContainText("3");
    await page.getByRole("button",{name:"移除参考 青衣"}).click();
    await page.getByRole("button",{name:"更多设置"}).click();
    await page.getByText("模型输入预览").click();
    const text = "插画 图1穿，图1回眸图2图3 · 1:1";
    await expect(page.getByLabel("模型收到的文字")).toHaveText(text);
    const after = await read();
    expect(after.edges.map((edge:{source:string})=>edge.source)).toEqual([ids[0],ids[2],ids[3]]);
    expect(after.nodes.slice(0,-1)).toEqual(before.nodes.slice(0,-1));
    expect(provider.requests).toHaveLength(0);
    await page.getByRole("button",{name:"生成",exact:true}).click();
    await expect.poll(()=>provider.requests).toEqual([{prompt:text,ratio:"1:1",n:1,
      images:Array(3).fill(expect.stringMatching(/^data:image\/png;base64,/))}]);
  } finally {provider.close();}
});

test("换模型后服务端复核未声明的图片参数和过期画布，拒绝直接提交", async ({page}) => {
  const provider = await recordingProvider();
  try {
    const {projectId,path,read,write} = await dressScene(page,"switch_api_95",provider.baseUrl);
    const doc = await read();
    const data = doc.nodes.at(-1).data;
    Object.assign(data, {providerId:"atelier",modelId:"color",parameters:{ratio:"1:1"}});
    const {fileId} = await write(doc);
    const snapshot = async () => (await (await page.request.get("/api/workspaces/files/read",{
      params:{projectId,path,snapshot:true},
    })).json()).data.revision;
    const input = {providerId:"atelier",modelId:"color",projectId,mediaType:"image",ratio:"1:1",
      canvasInput:{path,fileId,nodeId:"shot",revision:await snapshot()}};
    const preview = await page.request.post("/api/ai/media/preview",{data:input});
    await expect(preview).toBeOK();
    const fields = (await preview.json()).data.fields;
    const submit = (params:object) => page.request.post("/api/ai/media/tasks",{
      data:{...input,...fields,...params,idempotencyKey:crypto.randomUUID()},
    });
    data.parameters.size = "4K";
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
    await page.getByRole("heading",{name:"造型",exact:true}).click();
    const generate = page.getByRole("button",{name:"生成",exact:true});
    await chooseOption(page, "模型", "墨线");
    await expect(generate).toBeEnabled();
    await chooseOption(page, "模型", "素描");
    await expect(page.getByRole("alert")).toContainText(/参考|图片/);
    await expect(generate).toBeDisabled();
    await chooseOption(page, "模型", "墨线");
    await expect(generate).toBeDisabled();
    await chooseOption(page,"画面比例","默认");
    await expect(generate).toBeEnabled();
    expect((await read()).nodes.at(-1).data.parameters.ratio).toBeUndefined();
    expect(provider.requests).toHaveLength(0);
  } finally {provider.close();}
});
