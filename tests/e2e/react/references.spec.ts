import { readFileSync } from "node:fs";
import { editableCanvas } from "./canvasFixture";
import { placeFixtures, uploadFixture } from "./placement";
import { expect, type Page, test } from "@playwright/test";
import { dressScene, recordingProvider } from "./modelInput";
import { configuredMember } from "./account";

const historyUrl = "/api/asset-library/generation-history";

test("显式项目文件参考从历史和个人作品恢复，保留顺序、用途与无绑定原文", async ({page}) => {
  const provider = await recordingProvider();
  try {
    const {projectId, read} = await dressScene(page, "explicit_97", provider.baseUrl);
    const doc = await read();
    const images = doc.nodes[3].data.subject.images.map((item:{file:{url:string}}) => ({path:item.file.url}));
    const prompt = "  @夏禾 只是文字";
    const base = {projectId, mediaType:"image", providerId:"atelier", modelId:"color", ratio:"4:3", n:1};
    await expect(await page.request.post("/api/ai/media/tasks", {data:{...base, prompt, images, mode:"multiReference",
      idempotencyKey:crypto.randomUUID()}})).toBeOK();
    const history = async () => (await (await page.request.get(historyUrl, {params:{projectId}})).json()).data;
    await expect.poll(async () => (await history()).total).toBe(1);
    const {id, version} = (await history()).items[0];
    const personal = await page.request.post("/api/asset-library/saved", {data:{
      sources:[{id,version,name:"海风"}],idempotencyKey:crypto.randomUUID(),
    }});
    await expect(personal).toBeOK();
    const item = (await personal.json()).data[0];
    const placements = "/api/asset-library/placements";
    for (const draft of [{id,version},{id:item.id,version:item.version}]) {
      const path = draft.id + ".json";
      const plan = await page.request.post(placements + "/prepare", {data:{
        projectId,path,create:true,sources:[],draft,idempotencyKey:crypto.randomUUID(),
      }});
      await expect(plan).toBeOK();
      const token = (await plan.json()).data.token;
      await expect(await page.request.post(placements, {data:{token,confirm:true}})).toBeOK();
      const snapshot = (await (await page.request.get("/api/workspaces/files/read",{
        params:{projectId,path,snapshot:true},
      })).json()).data;
      const {nodes, edges} = JSON.parse(snapshot.text);
      const shot = nodes.at(-1);
      expect(edges).toHaveLength(2);
      expect(shot.data.prompt).toBe(prompt);
      expect(shot.data.mentions).toEqual([]);
      const preview = await page.request.post("/api/ai/media/preview",{data:{...base,
        canvasInput:{path,revision:snapshot.revision,nodeId:shot.id}}});
      await expect(preview).toBeOK();
      const result = (await preview.json()).data;
      expect(result.fields.prompt).toBe(prompt);
      expect(result.images.map((ref:{sourceId:string;role:string}) => [ref.sourceId,ref.role]))
        .toEqual([[nodes[0].id,"参考图"], [nodes[1].id,"参考图"]]);
    }
    expect(provider.requests).toHaveLength(1);
  } finally { provider.close(); }
});

test("生成快照保留每处提及、完整主体与发送顺序，源画布删除后按作品授权", async ({page, browser}) => {
  let release!: () => void;
  const provider = await recordingProvider(new Promise<void>(resolve => { release = resolve; }));
  const member = await browser.newPage();
  try {
    const { projectId, path, read, write, prompt, mentions } = await dressScene(page,"snapshot_96",provider.baseUrl);
    await page.goto("/#/home");
    const doc = await read();
    const subject = doc.nodes[3].data.subject;
    const source = subject.images[0].file.url;
    const original = await page.request.get("/api/workspaces/files/read",{params:{projectId,path:source}});
    await expect(original).toBeOK();
    Object.assign(doc.nodes.at(-1).data,{model:JSON.stringify(["atelier","color"]),ratio:"4:3",n:1});
    await write(doc);
    const { fileId,revision } = (await (await page.request.get("/api/workspaces/files/read",{
      params:{projectId,path,snapshot:true},
    })).json()).data;
    const input = {projectId,mediaType:"image",providerId:"atelier",modelId:"color",ratio:"4:3",n:1,
      canvasInput:{path,nodeId:"shot",revision}};
    const preview = await page.request.post("/api/ai/media/preview",{data:input});
    await expect(preview).toBeOK();
    const data = {...input,...(await preview.json()).data.fields,idempotencyKey:crypto.randomUUID()};
    for (const result of await Promise.all([1,2].map(() => page.request.post("/api/ai/media/tasks",{data})))) {
      await expect(result).toBeOK();
    }
    await expect.poll(() => provider.requests.length).toBe(1);
    doc.nodes[4].position.y = 610;
    subject.description = "长发";
    subject.images.reverse();
    await write(doc);
    const list = async (client:Page, params:Record<string,string|number>) =>
      (await (await client.request.get(historyUrl,{params})).json()).data;
    expect((await list(page,{projectId})).total).toBe(0);
    release();
    await expect.poll(async () => (await list(page,{projectId})).total).toBe(1);
    await page.goto("/#/workspace?projectId="+projectId);
    await page.getByRole("button",{name:"夏禾使用记录"}).click();
    await expect(page.getByRole("dialog",{name:"主体使用记录"}).getByRole("article")).toHaveCount(1);
    await page.getByRole("button",{name:"关闭使用记录"}).click();
    await page.goto("/#/home");
    await expect(await page.request.delete("/api/workspaces/files/remove",{data:{projectId,path}})).toBeOK();
    expect((await page.request.get("/api/workspaces/files/read",{params:{projectId,path:source}})).status()).toBe(404);
    const { id,version } = (await list(page,{projectId})).items[0];
    const detail = historyUrl+"/"+id;
    const item = (await (await page.request.get(detail)).json()).data;
    expect(item).toMatchObject({originalPrompt:prompt,mentions,modelLabel:"水彩",
      parameters:{ratio:"4:3"}, references:[
        {sourceId:"xia",name:"夏禾",kind:"subject",category:"角色",description:"短发",parts:[
          {kind:"image",role:"主图",inputIndex:1},{kind:"image",role:"辅助图 1",inputIndex:2},
          {kind:"audio",role:"专属音色",inputIndex:null},
        ]},
        {sourceId:"coat",name:"青衣",parts:[{inputIndex:3},{inputIndex:4}]},
      ]});
    expect(JSON.stringify(item)).not.toMatch(/objectKey|sha256|assets\/|taskId|providerId|插画|文件路径/);
    const bySubject = {projectId,canvasFileId:fileId,subjectId:"xia"};
    expect((await list(page,bySubject)).total).toBe(1);
    expect((await list(page,{...bySubject,subjectId:"other"})).total).toBe(0);
    expect((await list(page,{...bySubject,canvasFileId:crypto.randomUUID()})).total).toBe(0);
    const part = "/api/asset-library/assets/"+id+"/references/0/0?version="+version;
    const other = await configuredMember(member,"snapshot_reader_96");
    expect((await member.request.get(part)).status()).toBe(404);
    const members = "/api/workspaces/projects/"+projectId+"/members";
    await expect(await page.request.post(members,{data:{username:other.username}})).toBeOK();
    expect((await list(member,bySubject)).total).toBe(1);
    expect(await (await member.request.get(part)).body()).toEqual(await original.body());
    const range = await member.request.get(part.replace("/0/0?","/0/2?"),{headers:{Range:"bytes=0-3"}});
    expect(range.status()).toBe(206);
    expect((await range.body()).toString()).toBe("OggS");
    await expect(await page.request.delete(members+"/"+other.id)).toBeOK();
    for (const url of [part,detail]) expect((await member.request.get(url)).status()).toBe(404);
    expect((await list(member,{canvasFileId:fileId,subjectId:"xia"})).total).toBe(0);
    await page.getByRole("button",{name:"素材库",exact:true}).click();
    await page.getByRole("button",{name:"生成历史",exact:true}).click();
    await page.getByRole("region",{name:"生成历史"}).getByRole("button",{name:/^查看 /}).click();
    const references = page.getByLabel("直接参考");
    await references.getByText("夏禾",{exact:true}).click();
    await expect(references.getByText("短发")).toBeVisible();
    await expect(references.getByText("专属音色 · 未发送")).toBeVisible();
    await expect(references.getByRole("slider")).toHaveAttribute("aria-disabled","false");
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
    const params = { projectId, path, snapshot: true };
    const submit = async (nodeId: string) => {
      await write(doc);
      const revision = (await (await page.request.get("/api/workspaces/files/read", { params })).json()).data.revision;
      const input = {projectId, mediaType:"image", providerId:"atelier", modelId:"color", n:1, ratio:"1:1",
        canvasInput:{path, nodeId, revision}};
      const preview = await page.request.post("/api/ai/media/preview",{data:input});
      await expect(preview).toBeOK();
      const idempotencyKey = crypto.randomUUID();
      await expect(await page.request.post("/api/ai/media/tasks",{
        data:{...input,...(await preview.json()).data.fields,idempotencyKey},
      })).toBeOK();
      const getTask = async () => (await (await page.request.get("/api/ai/media/tasks/by-key",{
        params:{projectId, idempotencyKey},
      })).json()).data;
      await expect.poll(async () => (await getTask()).status).toBe("completed");
      const result = await getTask();
      return {url:result.resultFiles[0],assetId:result.resultAssets[0].assetId,mimeType:"image/png"};
    };
    const model = {model:JSON.stringify(["atelier","color"]),n:1,ratio:"1:1"};
    const shot = doc.nodes.at(-1);
    Object.assign(shot.data,model);
    const previous = await submit("shot");
    shot.data.outputs = {image:{dataType:"IMAGE",value:previous}};
    doc.nodes.push({id:"final",type:"imageGenerationNode",position:{x:1340,y:100},data:{
      ...model,label:"终幕",prompt:"@造型 定格",mentions:[{sourceId:"shot",start:0,end:3}],
    }});
    doc.edges.push({id:"last",source:"shot",target:"final",sourceHandle:"image",targetHandle:"in"});
    const final = await submit("final");
    const assets = "/api/asset-library/assets/";
    const source = assets + previous.assetId;
    const oldBytes = await (await page.request.get(source+"/raw")).body();
    const confirmation = await page.request.post(source+"/delete-confirmation");
    await expect(confirmation).toBeOK();
    const {token,expectedVersion} = (await confirmation.json()).data;
    await expect(await page.request.delete(source,{params:{confirm:true,confirmationToken:token,expectedVersion}})).toBeOK();
    await expect(await page.request.delete("/api/workspaces/files/remove",{data:{projectId,path:previous.url}})).toBeOK();
    expect((await page.request.get(source+"/raw")).status()).toBe(404);
    const detail = (await (await page.request.get(historyUrl+"/"+final.assetId)).json()).data;
    expect(detail.references).toMatchObject([{name:"造型",kind:"image",parts:[{role:"参考图",inputIndex:1}]}]);
    expect(JSON.stringify(detail)).not.toContain("夏禾");
    const url = assets + final.assetId + "/references/0/0";
    expect((await page.request.get(url,{params:{version:detail.version+1}})).status()).toBe(404);
    expect(await (await page.request.get(url,{params:{version:detail.version}})).body()).toEqual(oldBytes);
    // 仅凭仍有权限的下游作品复原直接参考，既不访问原历史也不重建上游制作流程。
    const placements = "/api/asset-library/placements";
    const target = "回看.json";
    const plan = await page.request.post(placements + "/prepare", { data: {
      projectId, path: target, create: true, sources: [], idempotencyKey: crypto.randomUUID(),
      draft: { id: detail.id, version: detail.version },
    } });
    await expect(plan).toBeOK();
    const { token: planToken } = (await plan.json()).data;
    const commit = () => page.request.post(placements, {data:{token:planToken, confirm:true}});
    const result = await commit();
    await expect(result).toBeOK();
    expect((await (await commit()).json()).data).toEqual((await result.json()).data);
    const restored = await (await page.request.get("/api/workspaces/files/read",{params:{projectId,path:target}})).json();
    expect(restored.nodes).toHaveLength(2);
    const [image, draft] = restored.nodes;
    expect(image).toMatchObject({type:"imageNode", data:{label:"造型"}});
    expect(draft).toMatchObject({type:"imageGenerationNode", data:{...model,modelLabel:"水彩",
      prompt:"@造型 定格",mentions:[{sourceId:image.id,start:0,end:3}]}});
    expect(draft.data).not.toHaveProperty("outputs");
    expect(restored.edges).toMatchObject([{source:image.id,target:draft.id,sourceHandle:"image",targetHandle:"in"}]);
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
  const editorId = "cut-1";
  const media = readFileSync("tests/e2e/react/fixtures/blue-2.webm");
  const upload = await uploadFixture(page, projectId, "开场.webm", media, "video/webm");
  const [sourceId] = await placeFixtures(page, projectId, path, [upload], true);
  const draft = await editableCanvas(page, projectId, path);
  expect(draft.doc.nodes).toMatchObject([{ id: sourceId, type: "videoNode" }]);
  draft.doc.nodes[0].position = { x: 50, y: 480 };
  draft.doc.nodes.push({
    id: editorId, type: "videoEditorNode", position: { x: 460, y: 480 }, data: { label: "剪辑器" },
  });
  draft.doc.edges.push({ id: "shot", source: sourceId, target: editorId, sourceHandle: "video", targetHandle: "in" });
  const savedDraft = await draft.write(draft.doc);
  let submissions = 0;
  page.on("request", req => { if (req.method() === "POST" && req.url().endsWith("/api/ai/media/tasks")) submissions++; });

  // 由平台真正导出并从对应历史添加独立副本，普通视频不能自行标记成片来源。
  await page.goto("/#/workspace?projectId=" + projectId);
  await page.getByRole("button", { name: "打开剪辑器", exact: true }).click();
  const editor = page.getByRole("dialog", { name: "剪辑器 · 全屏剪辑工作区" });
  const button = (name: string) => editor.getByRole("button", { name, exact: true });
  const [response] = await Promise.all([
    page.waitForResponse(r => r.request().method() === "POST" && new URL(r.url()).pathname === "/api/compositions"),
    button("导出成片到画布").click(),
  ]);
  expect(response.status()).toBe(200);
  expect(response.request().postDataJSON()).toMatchObject({
    projectId, canvasPath: path, canvasFileId: savedDraft.fileId, canvasRevision: savedDraft.revision, editorNodeId: editorId,
  });
  const job = (await response.json()).data;
  await expect(button("查看画布成片")).toBeVisible({ timeout: 60_000 });
  const result = await page.request.get("/api/compositions/" + job.id);
  expect(result.status()).toBe(200);
  const { status, result: film, outputAssetId } = (await result.json()).data;
  expect(status).toBe("succeeded");
  const history = await page.request.get(historyUrl + "/" + outputAssetId);
  expect(history.status()).toBe(200);
  const item = (await history.json()).data;
  expect(item).toMatchObject({
    id: outputAssetId, origin: "composed", mediaType: "video", exportedNodeId: film.exportedNodeId,
    canvasFileId: savedDraft.fileId, sourceEditorNodeId: editorId, canRestore: false,
  });
  const [copyId] = await placeFixtures(page, projectId, path, [{ id: item.id, version: item.version }]);
  expect(copyId).not.toBe(film.exportedNodeId);
  const placed = await editableCanvas(page, projectId, path);
  const find = (id: string) => placed.doc.nodes.find((node: { id: string }) => node.id === id);
  const direct = find(film.exportedNodeId);
  const copy = find(copyId);
  expect(direct.data).toMatchObject({ composedFromEditorId: editorId, exportJobId: job.id });
  const titles = ["直接导出成片", "历史重新添加成片"];
  const urls = [direct, copy].map((node, i) => {
    expect(node).toMatchObject({ type: "videoNode", data: { origin: "composed" } });
    node.position = { x: 100 + 420 * i, y: 120 };
    node.data.label = titles[i];
    return node.data.outputs.video.value.url as string;
  });
  expect(urls[0]).not.toBe(urls[1]);
  await placed.write(placed.doc);
  await page.setViewportSize({ width: 1280, height: 720 });
  for (const reopened of [false, true]) {
    await page.reload();
    for (const title of titles) {
      await page.getByRole("heading", { name: title, exact: true }).click();
      const panel = page.getByRole("region", { name: `${title} 视频提示词面板`, exact: true });
      await expect(panel).toBeVisible();
      await expect(panel.getByLabel("来源：合成")).toBeVisible();
      const prompt = panel.getByRole("textbox", { name: "视频提示词", exact: true });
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
