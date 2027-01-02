import { editableCanvas } from "./canvasFixture";
import { chooseOption } from "./selection";
import { readFileSync } from "node:fs";
import { expect, test, type Page } from "../browserTest";
import { configuredMember } from "./account";
import { generationScene, recordingProvider } from "./modelInput";
import { placeFixtures, uploadFixture } from "./placement";

const video = readFileSync("tests/e2e/react/fixtures/blue-2.webm");
const audio = readFileSync("tests/e2e/react/fixtures/tone-2.ogg");
const url = (bytes: Buffer, mime: string) => "data:" + mime + ";base64," + bytes.toString("base64");

async function scene(page: Page, account: string, baseUrl: string, assistant = false) {
  await configuredMember(page, account);
  if (assistant) await expect(await page.request.put("/api/settings/save",{data:{settings:{providers:[{
      id:"local",label:"测试模型",protocol:"openai-completions",apiUrl:baseUrl+"/v1",
      apiKey:"local-only",enabled:true,models:[{id:"studio",label:"测试助手"}],
    }]}}})).toBeOK();
  const source = JSON.stringify({
    id:"theatre", label:"影棚", baseUrl,
    endpoints: {
      video: {path:"/video", b64Path:"videos", inputFormat:"mediaContent", body:{content:"{{mediaContent}}", sound:"{{generateAudio}}"}},
    },
    models:[
      {id:"motion", type:"video", label:"有声", audio:"optional",
        mode:[["imageReference:2","videoReference:1","audioReference:1"]]},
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
  const { doc, write } = await editableCanvas(page, projectId, path);
  const labels = ["海面","声音","主图"];
  const sources = labels.map((label,i) => {
    const node = doc.nodes[i];
    node.data.label=label;
    node.position={x:100,y:100+i*300};
    doc.edges.push({id:node.id+"-shot",source:node.id,target:"shot"});
    return node.id as string;
  });
  const shot = {id:"shot",type:"videoNode",position:{x:550,y:100},width:304,height:178,data:{
    label:"夜景",prompt:"@海面与@主图@声音@海面",parameters:{},
    mentions:[{sourceId:sources[0],start:0,end:3},{sourceId:sources[2],start:4,end:7},
      {sourceId:sources[1],start:7,end:10},{sourceId:sources[0],start:10,end:13}],
  }};
  doc.nodes.push(shot);
  const open = async () => {
    await write(doc);
    await page.goto("/#/workspace?projectId="+projectId);
    await page.getByRole("heading",{name:"夜景",exact:true}).click();
    await chooseOption(page,"模型","有声");
    await page.getByRole("button",{name:"更多设置",exact:true}).click();
    await page.getByText("模型输入预览").click();
  };
  return {open,doc,shot,sources,read,write,projectId,path};
}

const text = "视频1与图1音频1视频1";
const content = [
  {type:"text",text},
  {type:"image_url",role:"reference_image",image_url:{url:expect.stringMatching(/^data:image\/png;base64,/) }},
  {type:"video_url",role:"reference_video",video_url:{url:url(video,"video/webm")}},
  {type:"audio_url",role:"reference_audio",audio_url:{url:url(audio,"audio/ogg")}},
];

test("生成计划明确指定支持全部直接参考的视频模型，保留已有节点和连线", async ({page}) => {
  const provider = await recordingProvider();
  try {
    const {projectId,path,shot,doc,write,read} = await scene(page,"video_auto126",provider.baseUrl,true);
    await write(doc);
    await page.goto("/#/workspace?projectId="+projectId);
    provider.shots.push({mediaType:"video",providerId:"theatre",modelId:"motion",generateAudio:false,
      prompt:shot.data.prompt,mentions:shot.data.mentions});
    const reply = await generationScene(page,projectId,path);
    expect(provider.requests, reply.text).toEqual([{content,sound:false}]);
    const saved = await read();
    expect(saved.nodes.slice(0,-1)).toEqual(doc.nodes);
    expect(saved.nodes.at(-1)).toMatchObject({type:"videoNode",data:{modelId:"motion",
      outputs:{video:{value:{resultId:expect.any(String)}}}}});
    expect(saved.edges.filter((edge:{target:string})=>edge.target===saved.nodes.at(-1).id)).toHaveLength(3);
  } finally {provider.close();}
});

for (const sound of [true,false]) test("直连视频、图片、音频依类编号，重复提及仅发送一次，音轨"+(sound?"开启":"关闭"), async ({page}) => {
  const provider = await recordingProvider();
  try {
    const {open,projectId,sources,shot} = await scene(page,"media_126_"+Number(sound),provider.baseUrl);
    await open();
    const track = page.getByRole("checkbox",{name:"生成音轨"});
    if(sound) await track.press("Space");
    await expect(track).toBeChecked({checked:sound});
    await expect(page.getByLabel("模型收到的文字")).toHaveText(text);
    await expect(page.getByText(/视频 1 · 海面/)).toBeVisible();
    await expect(page.getByText(/音频 1 · 声音/)).toBeVisible();
    await expect(page.getByText(/图 1 · 主图/)).toBeVisible();
    expect(provider.requests).toHaveLength(0);
    await page.getByRole("button",{name:"生成",exact:true}).click();
    await expect.poll(()=>provider.requests).toEqual([{content,sound}]);
    const history = "/api/asset-library/generation-history";
    const list = async () => (await (await page.request.get(history,{params:{projectId}})).json()).data;
    await expect.poll(async()=> (await list()).total).toBe(1);
    const {id,version} = (await list()).items[0];
    const detail = (await (await page.request.get(history+"/"+id)).json()).data;
    expect(detail.mentions).toEqual(shot.data.mentions);
    expect(detail.references).toHaveLength(3);
    const audioIndex = detail.references.findIndex((ref:{sourceId:string})=>ref.sourceId===sources[1]);
    expect(detail.references[audioIndex]).toMatchObject({kind:"audio",parts:[{kind:"audio",inputIndex:0}]});
    const saved = await page.request.get("/api/asset-library/assets/"+id+"/references/"+audioIndex+"/0",{params:{version}});
    await expect(saved).toBeOK();
    expect(await saved.body()).toEqual(audio);
  } finally {provider.close();}
});

test("模型不支持直连的视频时保留输入，禁止静默提帧或提交，切回后恢复",async ({page})=>{
  const provider = await recordingProvider();
  try {
    const {open,read,doc,shot} = await scene(page,"roles_126",provider.baseUrl);
    await open();
    await expect(page.getByLabel("模型收到的文字")).toHaveText(text);
    const preview = page.waitForResponse(r => r.url().endsWith("/api/ai/media/preview") && r.request().postDataJSON().modelId==="ambient");
    await chooseOption(page,"模型","环境");
    expect((await preview).status()).toBe(400);
    await expect(page.getByRole("alert")).toContainText("海面");
    const generate = page.getByRole("button",{name:"生成",exact:true});
    await expect(generate).toBeDisabled();
    expect((await read()).edges).toEqual(doc.edges);
    expect((await read()).nodes.at(-1).data.mentions).toEqual(shot.data.mentions);
    await chooseOption(page,"模型","有声");
    await expect(page.getByLabel("模型收到的文字")).toHaveText(text);
    await expect(generate).toBeEnabled();
    expect(provider.requests).toHaveLength(0);
  } finally {provider.close();}
});
