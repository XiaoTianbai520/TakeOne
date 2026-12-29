import { waitForCompletedTask } from "../mediaTask";
import { createServer } from "node:http";
import { readFileSync } from "node:fs";
import { expect, test, type Page } from "../browserTest";
import { editableCanvas } from "./canvasFixture";
import { chooseOption } from "./selection";
import { recordingProvider } from "./modelInput";
import { configuredMember } from "./account";
import { placeFixtures, uploadFixture } from "./placement";

async function setup(page: Page, username: string, library = false) {
  await configuredMember(page, username);
  const projectId = (await (await page.request.post("/api/workspaces/projects", { data: { name: "音视频" } })).json()).data.id;
  const params = { projectId, path: "分镜.json" };
  const read = async () => (await page.request.get("/api/workspaces/files/read", { params })).json();
  const sources = [await uploadFixture(page, projectId, "正面.png")];
  // FFmpeg 生成的 8 kHz 单音与 10 fps 蓝屏，按实际文件探测时长，不依赖客户端标注。
  for (const [kind, format, seconds] of [
    ["audio", "ogg", [1.9, 2, 5, 5.1]], ["video", "webm", [1.9, 2, 15, 15.1]],
  ] as const) {
    for (const t of seconds) {
      const path = "tests/e2e/react/fixtures/" + (kind === "audio" ? "tone-" : "blue-") + t + "." + format;
      sources.push(await uploadFixture(page, projectId, "样本" + t + "." + format, readFileSync(path), kind + "/" + format));
    }
  }
  await placeFixtures(page, projectId, params.path, library ? sources.slice(0, 1) : sources, true);
  const { writeStatus: write } = await editableCanvas(page, projectId, params.path);
  return { projectId, read, write };
}

test("直接音视频保留实测时长，拒绝伪造、混用槽位和单节点多结果", async ({ page }) => {
  test.setTimeout(120000);
  const { read, write } = await setup(page, "subject_api_90");
  const doc = await read();
  expect(doc.nodes).toHaveLength(9);
  for (const [index, durationMs] of [1900,2000,5000,5100,1900,2000,15000,15100].entries()) {
    const kind = index < 4 ? "audio" : "video";
    const item = doc.nodes[index+1];
    expect(item.type).toBe(kind+"Node");
    expect(item.data.outputs[kind].value.durationMs).toBe(durationMs);
  }
  expect(await write(doc)).toBe(200);
  const audio = doc.nodes[1].data.outputs.audio;
  const video = doc.nodes[5].data.outputs.video;
  for (const outputs of [{audio,video},{audio:[audio,audio]},{video},{audio:video},
    {audio:{value:{...audio.value,durationMs:0}}}]) {
    const invalid = structuredClone(doc);
    invalid.nodes[1].data.outputs = outputs;
    expect(await write(invalid)).toBe(400);
  }
  for (const [i,kind] of [[1,"audio"],[5,"video"]] as const) {
    const forged = structuredClone(doc);
    forged.nodes[i].data.outputs[kind].value.durationMs = 3000;
    expect(await write(forged)).toBe(400);
  }
  expect(await read()).toEqual(doc);
});

test("空音频与图片预连视频，重开恢复参数，取消分享和解除等待都不自动生成", async ({ page }) => {
  test.setTimeout(120000);
  const { projectId, read, write } = await setup(page, "subject_form_90", true);
  const provider = await recordingProvider();
  try {
    const source = JSON.stringify({
      id:"studio",label:"片场",baseUrl:provider.baseUrl,
      endpoints:{video:{path:"/video",b64Path:"videos",inputFormat:"mediaContent",
        body:{content:"{{mediaContent}}",sound:"{{generateAudio}}"}}},
      models:[{id:"motion",label:"有声",type:"video",audio:"optional",mode:[["imageReference:2","audioReference:1"]]}],
    });
    await expect(await page.request.post("/api/providers/media/add",{data:{source}})).toBeOK();
    const doc = await read();
    doc.viewport = {x:0,y:0,zoom:1};
    doc.nodes[0].position = {x:80,y:110};
    const image = doc.nodes[0].id;
    doc.nodes.push({id:"voice",type:"audioNode",position:{x:80,y:475},width:304,height:178,
      data:{label:"声音",prompt:"",mentions:[],parameters:{}}},
      {id:"scene",type:"videoNode",position:{x:740,y:150},width:304,height:178,
        data:{label:"分镜",prompt:"@正面@声音",parameters:{},
          mentions:[{sourceId:image,start:0,end:3},{sourceId:"voice",start:3,end:6}]}});
    doc.edges = [image,"voice"].map(source=>({id:source+"-scene",source,target:"scene"}));
    expect(await write(doc)).toBe(200);
    const button = (name:string) => page.getByRole("button",{name,exact:true});
    const shot = page.getByRole("heading",{name:"分镜",exact:true});
    const track = page.getByRole("checkbox",{name:"生成音轨"});
    const submits: unknown[] = [];
    page.on("request",r=>{
      if(r.method()==="POST" && r.url().endsWith("/api/ai/media/tasks")) submits.push(r.postDataJSON());
    });
    await page.goto("/#/workspace?projectId="+projectId);
    await shot.click();
    await chooseOption(page,"模型","有声");
    await button("更多设置").click();
    await track.press("Space");
    await expect(track).toBeChecked();
    await expect(button("生成")).toBeDisabled();
    await expect(page.getByText("已保存",{exact:true})).toBeVisible();
    await page.reload();
    await shot.click();
    await button("更多设置").click();
    await expect(track).toBeChecked();
    await expect(button("生成")).toBeDisabled();
    await page.getByLabel("创作提示词").press("Escape");
    await page.getByLabel("创作提示词").press("Escape");
    await page.getByRole("group",{name:"声音",exact:true}).getByRole("button",{name:"素材库"}).click();
    await button("我上传的").click();
    await button("选用 样本2.ogg").click();
    await button("取消").click();
    expect((await read()).nodes[1]).toEqual(doc.nodes[1]);
    await button("我上传的").click();
    await button("选用 样本2.ogg").click();
    await button("确认分享并添加").click();
    const wave = page.getByRole("slider",{name:"音频波形"});
    await expect(wave).toHaveAttribute("aria-valuemax","2");
    await button("播放音频").click();
    await expect.poll(async()=>Number(await wave.getAttribute("aria-valuenow"))).toBeGreaterThan(0);
    await button("暂停音频").click();
    const ready = await read();
    expect(ready.edges).toEqual(doc.edges);
    expect(ready.nodes[1].id).toBe("voice");
    expect(ready.nodes[2].data).toMatchObject({modelId:"motion",parameters:{generateAudio:true}});
    await shot.click();
    await expect(button("生成")).toBeEnabled();
    expect(submits).toHaveLength(0);
    expect(provider.requests).toHaveLength(0);
    await button("生成").click();
    await expect.poll(()=>provider.requests).toEqual([{sound:true,content:[
      {type:"text",text:"图1音频1"},
      {type:"image_url",role:"reference_image",image_url:{url:expect.stringMatching(/^data:image\/png;base64,/) }},
      {type:"audio_url",role:"reference_audio",audio_url:{url:"data:audio/ogg;base64,"+
        readFileSync("tests/e2e/react/fixtures/tone-2.ogg").toString("base64")}},
    ]}]);
    await expect.poll(async()=> (await read()).nodes[2].data.outputs?.video?.value?.resultId).toEqual(expect.any(String));
    expect(submits).toHaveLength(1);
  } finally {provider.close();}
});

test("音频生成后用本项目历史填入另一空节点，重开后可播放、字节一致", async ({page}) => {
  await configuredMember(page, "subject_gen_90");
  const projectId = (await (await page.request.post("/api/workspaces/projects", { data: {name: "试音"} })).json()).data.id;
  await placeFixtures(page, projectId, "试音.json", [await uploadFixture(page, projectId)], true);
  const sample = readFileSync("tests/e2e/react/fixtures/pulse.mp3");
  const provider = createServer((_, res) => {
    res.setHeader("Content-Type", "application/json");
    res.end(JSON.stringify({result: sample.toString("base64")}));
  });
  await new Promise<void>(resolve => provider.listen(0, "127.0.0.1", resolve));
  try {
    const address = provider.address();
    if (!address || typeof address === "string") throw new Error("测试供应商启动失败");
    const source = JSON.stringify({
      id: "sound", label: "试音", baseUrl: "http://127.0.0.1:" + address.port,
      endpoints: {audio: {path: "/sound", b64Path: "result", body: {text:"{{prompt}}"}}},
      models: [{id: "speech", label: "音频", type: "audio"}],
    });
    await expect(await page.request.post("/api/providers/media/add", { data: { source } })).toBeOK();
    const button = (name: string) => page.getByRole("button", {name, exact:true});
    await page.goto("/#/workspace?projectId=" + projectId);
    await button("添加音频节点").click();
    await chooseOption(page,"模型","音频");
    await page.getByLabel("创作提示词").fill("你好");
    const sent = page.waitForResponse(r=>r.request().method()==="POST"&&r.url().endsWith("/api/ai/media/tasks"));
    await button("生成").click();
    expect((await sent).status()).toBe(200);
    const {idempotencyKey} = (await sent).request().postDataJSON();
    const task = await waitForCompletedTask(page.request, { projectId, idempotencyKey });
    expect(task.resultAssets[0].durationMs).toBe(4066);
    const wave = page.getByRole("slider",{name:"音频波形"});
    await expect(wave).toHaveAttribute("aria-valuemax","4.066");
    await button("添加音频节点").click();
    await page.getByRole("group",{name:"音频 1",exact:true}).getByRole("button",{name:"素材库"}).click();
    await expect(button("本项目")).toHaveAttribute("aria-pressed","true");
    await page.getByRole("button",{name:/^选用 /}).click();
    await page.getByRole("dialog", {name:"确认添加到画布"}).getByRole("button", {name:/^确认/}).click();
    await expect(wave).toHaveCount(2);
    await page.reload();
    await expect(wave).toHaveCount(2);
    const {doc} = await editableCanvas(page,projectId,"试音.json");
    expect(doc.nodes).toHaveLength(3);
    for (const node of doc.nodes.slice(1)) {
      const {url,durationMs} = node.data.outputs.audio.value;
      expect(durationMs).toBe(4066);
      const result = await page.request.get("/api/workspaces/files/read",{params:{projectId,path:url}});
      await expect(result).toBeOK();
      expect(await result.body()).toEqual(sample);
    }
  } finally {
    provider.closeAllConnections();
    provider.close();
  }
});
