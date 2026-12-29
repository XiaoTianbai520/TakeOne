import { waitForCompletedTask } from "../mediaTask";
import { readFileSync } from "node:fs";
import { editableCanvas } from "./canvasFixture";
import { placeFixtures, uploadFixture } from "./placement";
import { expect, type Page, test } from "../browserTest";
import { dressScene, recordingProvider, submitImage } from "./modelInput";
import { configuredMember } from "./account";

const historyUrl = "/api/asset-library/generation-history";

test("同名复制先拒绝冲突，改名后按副本身份提及，重复出现只取一份，普通手写同名不绑定",async ({page})=>{
  const provider = await recordingProvider();
  try {
    const {projectId,path,read,write,ids} = await dressScene(page,"explicit_97",provider.baseUrl);
    await page.goto("/#/home");
    const doc = await read();
    const copy = {...doc.nodes[0],id:"independent",position:{x:800,y:540}};
    doc.nodes.push(copy);
    const conflict = await editableCanvas(page, projectId, path);
    expect(await conflict.writeStatus(doc)).toBe(400);
    copy.data = { ...copy.data, label: "夏禾 1" };
    const prompt = "@夏禾 1和@夏禾 1，手写 @夏禾";
    const mentions = [{sourceId:copy.id,start:0,end:5},{sourceId:copy.id,start:6,end:11}];
    Object.assign(doc.nodes.at(-2).data,{providerId:"atelier",modelId:"color",parameters:{ratio:"4:3"},prompt,mentions});
    doc.edges = [{id:"copy-reference",source:copy.id,target:"shot"}];
    await write(doc);
    const task = await waitForCompletedTask(page.request,await submitImage(page,projectId,path));
    const detail = (await (await page.request.get(historyUrl+"/"+task.resultAssets[0].assetId)).json()).data;
    expect(detail.mentions).toEqual(mentions);
    expect(detail.originalPrompt).toBe(prompt);
    expect(detail.references.map((ref:{sourceId:string})=>ref.sourceId)).toEqual([copy.id]);
    expect(detail.references[0].sourceId).not.toBe(ids[0]);
    expect(provider.requests).toHaveLength(1);
  } finally {provider.close();}
});

test("生成快照保留每处提及、直接参考与发送顺序，源画布删除后按作品授权", async ({page, browser}) => {
  let release!: () => void;
  const provider = await recordingProvider(new Promise<void>(resolve => { release = resolve; }));
  const member = await browser.newPage();
  try {
    const { projectId, path, read, write, prompt, mentions, ids } = await dressScene(page,"snapshot_96",provider.baseUrl);
    await page.goto("/#/home");
    const doc = await read();
    const source = doc.nodes[0].data.outputs.image.value.url;
    const original = await page.request.get("/api/workspaces/files/read",{params:{projectId,path:source}});
    await expect(original).toBeOK();
    Object.assign(doc.nodes.at(-1).data,{providerId:"atelier",modelId:"color",parameters:{ratio:"4:3"}});
    await write(doc);
    await submitImage(page,projectId,path,"shot",true);
    await expect.poll(()=>provider.requests.length).toBe(1);
    const latest = await editableCanvas(page,projectId,path);
    latest.doc.nodes[0].data.label = "新造型";
    latest.doc.nodes[4].position.y = 610;
    await latest.write(latest.doc);
    const list = async (client:Page, params:Record<string,string|number>) =>
      (await (await client.request.get(historyUrl,{params})).json()).data;
    expect((await list(page,{projectId})).total).toBe(0);
    release();
    await expect.poll(async () => (await list(page,{projectId})).total).toBe(1);
    const file = (await (await page.request.get("/api/workspaces/files/stat",{params:{projectId,path}})).json()).data;
    await expect(await page.request.delete("/api/workspaces/files/remove",{
      data:{projectId,path,expectedFileId:file.id,expectedRevision:file.revision},
    })).toBeOK();
    expect((await page.request.get("/api/workspaces/files/read",{params:{projectId,path:source}})).status()).toBe(404);
    const { id,version } = (await list(page,{projectId})).items[0];
    const detail = historyUrl+"/"+id;
    const item = (await (await page.request.get(detail)).json()).data;
    expect(item).toMatchObject({originalPrompt:prompt,mentions,modelLabel:"水彩",parameters:{ratio:"4:3"}});
    expect(item.references).toMatchObject(["夏禾","青衣","站台","雨伞"].map((name,i)=>({
      sourceId:ids[i],name,kind:"image",parts:[{kind:"image",role:"参考图",inputIndex:i}],
    })));
    expect(JSON.stringify(item)).not.toMatch(/objectKey|sha256|assets\/|taskId|providerId|插画|文件路径/);
    const part = "/api/asset-library/assets/"+id+"/references/0/0?version="+version;
    const other = await configuredMember(member,"snapshot_reader_96");
    expect((await member.request.get(part)).status()).toBe(404);
    const members = "/api/workspaces/projects/"+projectId+"/members";
    await expect(await page.request.post(members,{data:{username:other.username}})).toBeOK();
    expect((await list(member,{projectId})).total).toBe(1);
    expect(await (await member.request.get(part)).body()).toEqual(await original.body());
    const range = await member.request.get(part,{headers:{Range:"bytes=0-3"}});
    expect(range.status()).toBe(206);
    expect(await range.body()).toEqual((await original.body()).subarray(0,4));
    await expect(await page.request.delete(members+"/"+other.id)).toBeOK();
    for (const url of [part,detail]) expect((await member.request.get(url)).status()).toBe(404);
    expect((await list(member,{})).total).toBe(0);
    await page.getByRole("button",{name:"素材库",exact:true}).click();
    await page.getByRole("button",{name:"生成历史",exact:true}).click();
    await page.getByRole("region",{name:"生成历史"}).getByRole("button",{name:/^查看 /}).click();
    const references = page.getByLabel("直接参考");
    await references.getByText("夏禾",{exact:true}).click();
    await expect(references.getByText("参考图 · 图 1",{exact:true})).toBeVisible();
    await expect(references.getByText(/提及 2 次/)).toBeVisible();
    await expect.poll(() => references.getByRole("img").first().evaluate((img: HTMLImageElement) => img.naturalWidth)).toBeGreaterThan(0);
    await page.screenshot({path:".tmp/react/references.png",animations:"disabled"});
    expect(provider.requests).toHaveLength(1);
  } finally {
    release();
    await member.close();
    provider.close();
  }
});

test("生成快照只保留直接的上一件成品，删除上游历史和逻辑文件不影响读取", async ({page}) => {
  const provider = await recordingProvider();
  try {
    const { projectId, path, read, write } = await dressScene(page, "snapshot_chain_96", provider.baseUrl);
    await page.goto("/#/home");
    const doc = await read();
    const model = {providerId:"atelier",modelId:"color",parameters:{ratio:"1:1"}};
    Object.assign(doc.nodes.at(-1).data,model);
    await write(doc);
    const submit = async (nodeId:string) => {
      const result = await waitForCompletedTask(page.request,await submitImage(page,projectId,path,nodeId));
      return {url:result.resultFiles[0],assetId:result.resultAssets[0].assetId};
    };
    const previous = await submit("shot");
    const latest = await editableCanvas(page,projectId,path);
    latest.doc.nodes.push({id:"final",type:"imageNode",width:304,height:178,position:{x:1340,y:100},data:{
      ...model,label:"终幕",prompt:"@造型 定格",mentions:[{sourceId:"shot",start:0,end:3}],
    }});
    latest.doc.edges.push({id:"last",source:"shot",target:"final"});
    await latest.write(latest.doc);
    const final = await submit("final");
    const assets = "/api/asset-library/assets/";
    const source = assets + previous.assetId;
    const oldBytes = await (await page.request.get(source+"/raw")).body();
    const confirmation = await page.request.post(source+"/delete-confirmation");
    await expect(confirmation).toBeOK();
    const {token,expectedVersion} = (await confirmation.json()).data;
    await expect(await page.request.delete(source,{params:{confirm:true,confirmationToken:token,expectedVersion}})).toBeOK();
    const current = await editableCanvas(page,projectId,path);
    current.doc.nodes = current.doc.nodes.filter((n:{id:string})=>n.id==="final");
    current.doc.edges = [];
    current.doc.nodes[0].data.mentions = [];
    const remaining = await current.write(current.doc);
    // 删除节点后的撤销期仍需可读。删除整个隔离画布后才应拒绝原逻辑路径。
    await expect(await page.request.delete("/api/workspaces/files/remove", {
      data: { projectId, path, expectedFileId: remaining.fileId, expectedRevision: remaining.revision },
    })).toBeOK();
    expect((await page.request.get("/api/workspaces/files/read",{params:{projectId,path:previous.url}})).status()).toBe(404);
    expect((await page.request.get(source+"/raw")).status()).toBe(404);
    const detail = (await (await page.request.get(historyUrl+"/"+final.assetId)).json()).data;
    expect(detail.references).toMatchObject([{name:"造型",kind:"image",parts:[{role:"参考图",inputIndex:0}]}]);
    expect(JSON.stringify(detail)).not.toContain("夏禾");
    const url = assets + final.assetId + "/references/0/0";
    expect((await page.request.get(url,{params:{version:detail.version+1}})).status()).toBe(404);
    expect(await (await page.request.get(url,{params:{version:detail.version}})).body()).toEqual(oldBytes);
    // 仅凭仍有权限的下游作品复原直接参考，既不访问原历史也不重建上游制作流程。
    const placements = "/api/asset-library/placements";
    const target = "回看.json";
    const plan = await page.request.post(placements + "/prepare", { data: {
      projectId, path: target, create: true, sources: [], idempotencyKey: crypto.randomUUID(),
      reference: { id: detail.id, version: detail.version, ordinal:0 },
    } });
    await expect(plan).toBeOK();
    const { token: planToken } = (await plan.json()).data;
    const commit = () => page.request.post(placements, {data:{token:planToken, confirm:true}});
    const result = await commit();
    await expect(result).toBeOK();
    expect((await (await commit()).json()).data).toEqual((await result.json()).data);
    const restored = await (await page.request.get("/api/workspaces/files/read",{params:{projectId,path:target}})).json();
    expect(restored.nodes).toHaveLength(1);
    const [image] = restored.nodes;
    expect(image).toMatchObject({type:"imageNode", data:{label:"造型",prompt:"",mentions:[]}});
    expect(restored.edges).toEqual([]);
    const content = await page.request.get("/api/workspaces/files/read",{params:{projectId,path:image.data.outputs.image.value.url}});
    expect(await content.body()).toEqual(oldBytes);
    expect((await page.request.get(source + "/raw")).status()).toBe(404);
    expect((await (await page.request.get(historyUrl,{params:{projectId}})).json()).data.total).toBe(1);
    expect(provider.requests).toHaveLength(2);
  } finally { provider.close(); }
});

test("选中直接导出与历史重新添加的合成视频均显示提示词面板，不回填且不自动提交", async ({ page }) => {
  test.setTimeout(90_000);
  await configuredMember(page, "composed_prompt_116");
  const created = await page.request.post("/api/workspaces/projects", { data: { name: "成片复用" } });
  expect(created.status()).toBe(200);
  const projectId: number = (await created.json()).data.id;
  const path = "成片.json";
  const media = readFileSync("tests/e2e/react/fixtures/blue-2.webm");
  const ids = await placeFixtures(page,projectId,path,[
    await uploadFixture(page,projectId,"开场.webm",media,"video/webm"),
    await uploadFixture(page,projectId,"收尾.webm",media,"video/webm"),
  ],true);
  const {doc,write} = await editableCanvas(page,projectId,path);
  doc.nodes[0].position = {x:100,y:520};
  doc.nodes[1].position = {x:510,y:520};
  const savedDraft = await write(doc);
  let submissions = 0;
  page.on("request",req=>{if(req.method()==="POST" && req.url().endsWith("/api/ai/media/tasks")) submissions++;});
  const clips = ids.map((nodeId,i)=>{
    const {resultId,version,durationMs} = doc.nodes[i].data.outputs.video.value;
    return {nodeId,resultId,version,startMs:0,endMs:durationMs};
  });
  const response = await page.request.post("/api/compositions",{headers:{"Idempotency-Key":crypto.randomUUID()},data:{
    projectId,canvasPath:path,canvasFileId:savedDraft.fileId,canvasRevision:savedDraft.revision,
    clips,keepOriginalAudio:true,aspectRatio:"first",
  }});
  await expect(response).toBeOK();
  const job = (await response.json()).data;
  await expect.poll(async()=>(await (await page.request.get("/api/compositions/"+job.id)).json()).data.status,
    {timeout:60000}).toBe("succeeded");
  const result = await page.request.get("/api/compositions/" + job.id);
  expect(result.status()).toBe(200);
  const { status, result: film, outputAssetId } = (await result.json()).data;
  expect(status).toBe("succeeded");
  const history = await page.request.get(historyUrl + "/" + outputAssetId);
  expect(history.status()).toBe(200);
  const item = (await history.json()).data;
  expect(item).toMatchObject({
    id: outputAssetId, origin: "composed", mediaType: "video", exportedNodeId: film.exportedNodeId,
    canvasFileId: savedDraft.fileId, canLocateOnCanvas:true,
  });
  const [copyId] = await placeFixtures(page, projectId, path, [{ id: item.id, version: item.version }]);
  expect(copyId).not.toBe(film.exportedNodeId);
  const placed = await editableCanvas(page, projectId, path);
  const find = (id: string) => placed.doc.nodes.find((node: { id: string }) => node.id === id);
  const direct = find(film.exportedNodeId);
  const copy = find(copyId);
  expect(direct.data).toMatchObject({exportJobId:job.id});
  expect(copy.data.exportJobId).toBeUndefined();
  const titles = ["直接导出成片", "历史重新添加成片"];
  const urls = [direct, copy].map((node, i) => {
    expect(node).toMatchObject({ type: "videoNode", data: { origin: "composed" } });
    node.position = { x: 100 + 420 * i, y: 120 };
    node.data.label = titles[i];
    return node.data.outputs.video.value.url as string;
  });
  expect(urls[0]).toBe(urls[1]);
  await placed.write(placed.doc);
  await page.goto("/#/workspace?projectId="+projectId);
  await page.setViewportSize({ width: 1280, height: 720 });
  for (const reopened of [false, true]) {
    await page.reload();
    for (const title of titles) {
      const heading = page.getByRole("heading", { name: title, exact: true });
      await expect(heading).toBeInViewport({ ratio: 1 });
      if (reopened && title === titles[1]) {
        await page.getByLabel("创作提示词").press("Escape");
        await expect(page.getByLabel("创作提示词")).toHaveCount(0);
      }
      if (!reopened && title === titles[1]) {
        // 第一张卡的提示词仍有焦点时，直接从第二张卡的可见标题切换，再回到第一张。
        const first = page.getByRole("heading",{name:titles[0],exact:true});
        await heading.click({position:{x:10,y:8}});
        await expect(page.getByRole("region",{name:titles[1]+" 视频提示词面板"})).toBeVisible();
        await first.click({position:{x:10,y:8}});
        const field = page.getByLabel("创作提示词");
        await field.focus();
        await expect(field).toHaveValue("续写 "+titles[0]);
        await heading.click({ modifiers: ["Control"], position: { x: 10, y: 8 } });
        const splice = page.getByRole("button", { name: "拼接视频", exact:true });
        const video = (name:string) => page.getByRole("group", { name, exact:true }).locator("video");
        await expect(splice).toBeVisible();
        await expect(page.getByLabel("创作提示词")).toHaveCount(0);
        for (const name of titles) await expect(video(name)).toHaveJSProperty("paused", true);
        // 已选标题保留整组，点视频内容才切回单选。
        await heading.click({ position: { x: 10, y: 8 } });
        await expect(splice).toBeVisible();
        await expect(page.getByLabel("创作提示词")).toHaveCount(0);
        await video(title).click({ position:{ x:80, y:32 } });
        await expect(splice).toBeHidden();
        for (const name of titles) await expect(video(name)).toHaveJSProperty("paused", true);
      } else {
        await heading.click(reopened ? {} : { position: { x: 10, y: 8 } });
      }
      const panel = page.getByRole("region", { name: `${title} 视频提示词面板`, exact: true });
      await expect(panel).toBeVisible();
      await expect(panel.getByRole("button",{name:"重新生成",exact:true})).toBeDisabled();
      const prompt = panel.getByRole("textbox", { name: "创作提示词", exact: true });
      const value = `续写 ${title}`;
      if (!reopened) {
        await expect(prompt).toHaveValue("");
        await prompt.fill(value);
        await expect(page.getByText("已保存", { exact: true })).toBeVisible();
      }
      await expect(prompt).toHaveValue(value);
    }
  }
  const saved = await editableCanvas(page, projectId, path);
  const raw = await page.request.get("/api/asset-library/assets/" + outputAssetId + "/raw");
  expect(raw.status()).toBe(200);
  const content = await raw.body();
  expect(content.length).toBeGreaterThan(0);
  for (const [i, node] of [direct, copy].entries()) {
    const persisted = saved.doc.nodes.find((entry: { id: string }) => entry.id === node.id);
    expect(persisted.data).toMatchObject({ prompt: `续写 ${titles[i]}`, outputs: node.data.outputs, origin: "composed" });
    const media = await page.request.get("/api/workspaces/files/read", { params: { projectId, path: urls[i] } });
    expect(media.status()).toBe(200);
    expect((await media.body()).equals(content)).toBe(true);
  }
  const tasks = await page.request.get("/api/ai/media/tasks", { params: { projectId } });
  expect(tasks.status()).toBe(200);
  expect((await tasks.json()).data).toEqual([]);
  expect(submissions).toBe(0);
});
