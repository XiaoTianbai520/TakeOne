import { chooseOption, selection } from "./selection";
import { expect, test, type Page } from "../browserTest";
import { configuredMember } from "./account";
import { dressScene, recordingProvider } from "./modelInput";

const historyUrl = "/api/asset-library/generation-history";
const placements = "/api/asset-library/placements";
const button = (page: Page, name: string) => page.getByRole("button", {name, exact:true});

async function generate(page: Page, account: string, baseUrl: string) {
  const scene = await dressScene(page, account, baseUrl);
  const { projectId, path, read, write, prompt } = scene;
  await page.goto("/#/home");
  const original = prompt + "，手写 @夏禾\n<图片 1> ";
  const doc = await read();
  const image = doc.nodes[4].data.subject.images[0];
  Object.assign(doc.nodes.at(-1).data, {model:JSON.stringify(["atelier","color"]),ratio:"4:3",n:1,prompt:original});
  doc.nodes.push({id:"autumn",type:"subjectNode",position:{x:520,y:810},data:{
    label:"秋",subject:{category:"角色",description:"长发",images:[image]},
  }});
  doc.edges.push({id:"hair",source:image.sourceId,target:"autumn",sourceHandle:"image",targetHandle:"in"});
  await write(doc);
  const { fileId, revision } = (await (await page.request.get("/api/workspaces/files/read",{
    params:{projectId,path,snapshot:true},
  })).json()).data;
  const input = {projectId,mediaType:"image",providerId:"atelier",modelId:"color",ratio:"4:3",n:1,
    canvasInput:{path,fileId,nodeId:"shot",revision}};
  const preview = await page.request.post("/api/ai/media/preview",{data:input});
  await expect(preview).toBeOK();
  const data = {...input,...(await preview.json()).data.fields,idempotencyKey:crypto.randomUUID()};
  await expect(await page.request.post("/api/ai/media/tasks",{data})).toBeOK();
  const history = async () => (await (await page.request.get(historyUrl,{params:{projectId}})).json()).data;
  await expect.poll(async () => (await history()).total).toBe(1);
  const { id, version } = (await history()).items[0];
  return { ...scene, original, history, draft: {id,version} };
}

test("去画布编辑区分复制、添加和恢复，重名仅改绑定，更换完整主体后重新编号", async ({page}) => {
  const provider = await recordingProvider();
  try {
    const { projectId, read, original, history, draft } = await generate(page,"draft_97",provider.baseUrl);
    await page.setViewportSize({width:1280,height:720});
    await page.goto("/#/workspace?projectId=" + projectId);
    const click = (name:string) => button(page,name).click();
    async function detail() {
      await click("素材库");
      await click("生成历史");
      await page.getByRole("region",{name:"生成历史"}).getByRole("button",{name:/^查看 /}).click();
    }
    await detail();
    await page.context().grantPermissions(["clipboard-read","clipboard-write"]);
    await click("复制提示词");
    await expect(page.getByText("已复制",{exact:true})).toBeVisible();
    expect(await page.evaluate(async () => (await navigator.clipboard.readText()).replaceAll("\r\n","\n"))).toBe(original);
    expect((await read()).nodes).toHaveLength(7);
    await click("添加到画布");
    await click("确认添加");
    await expect(page.locator(".react-flow__node")).toHaveCount(8);
    const added = await read();
    expect(added.nodes.at(-1)).toMatchObject({type:"imageNode",data:{outputs:{image:{value:{mimeType:"image/png"}}}}});
    await detail();
    await expect(button(page,"去画布编辑")).toBeVisible({timeout:3000});
    await click("去画布编辑");
    const plan = page.getByRole("dialog",{name:"确认恢复草稿"});
    await expect(plan).toContainText("造型 / 造型");
    await expect(plan).toContainText(/夏禾.*专属音色.*青衣/);
    await page.screenshot({path:".tmp/react/draft-plan.png",animations:"disabled"});
    await click("取消");
    expect((await read()).nodes).toHaveLength(8);
    await click("去画布编辑");
    await click("确认分享并恢复");
    await expect(page.locator(".react-flow__node")).toHaveCount(11);
    const restored = await read();
    const [xia,coat,shot] = restored.nodes.slice(8);
    expect(restored.nodes.slice(0,8)).toEqual(added.nodes);
    expect(xia.data).toMatchObject({label:"夏禾 1",subject:{description:"短发",voice:{file:{mimeType:"audio/ogg"}}}});
    expect(xia.data.subject.images).toHaveLength(2);
    expect(xia.data.subject.images[0]).not.toHaveProperty("sourceId");
    expect(coat.data.label).toBe("青衣 1");
    expect(shot.data).toMatchObject({prompt:"@夏禾 1穿@青衣 1，@夏禾 1回眸，手写 @夏禾\n<图片 1> ",
      mentions:[{sourceId:xia.id,start:0,end:5},{sourceId:coat.id,start:6,end:11},{sourceId:xia.id,start:12,end:17}]});
    expect(restored.edges.slice(added.edges.length)).toMatchObject([
      {source:xia.id,target:shot.id,sourceHandle:"subject"},{source:coat.id,target:shot.id,sourceHandle:"subject"},
    ]);
    await page.locator('[data-id="'+shot.id+'"]').getByRole("button",{name:"编辑图片生成"}).click();
    await page.getByText("模型输入预览").click();
    await expect(page.getByLabel("模型收到的文字")).toContainText("青衣 1（图 3、图 4）");
    await button(page,"查看提及 夏禾 1").first().click();
    await chooseOption(page, "更换主体", "秋");
    await click("确认更换");
    await expect(page.getByLabel("原始提示词")).toHaveValue("@秋穿@青衣 1，@秋回眸，手写 @夏禾\n<图片 1> ");
    await expect(page.getByLabel("模型收到的文字")).toContainText("青衣 1（图 2、图 3）");
    const edited = await read();
    expect(edited.edges.filter((e:{target:string})=>e.target===shot.id)
      .map((e:{source:string})=>e.source).sort()).toEqual(["autumn",coat.id].sort());
    expect((await history()).total).toBe(1);
    expect((await (await page.request.get(historyUrl+"/"+draft.id)).json()).data.originalPrompt).toBe(original);
    expect(provider.requests).toHaveLength(1);
  } finally {provider.close();}
});

test("去画布编辑重新校验权限，离开项目后仅本人可恢复个人作品，下线模型保留原稿", async ({page,browser}) => {
  const provider = await recordingProvider();
  const guest = await browser.newPage();
  try {
    const { projectId, draft, original } = await generate(page,"draft_owner_97",provider.baseUrl);
    const user = await configuredMember(guest,"draft_guest_97");
    const projects = "/api/workspaces/projects";
    const members = projects+"/"+projectId+"/members";
    await expect(await page.request.post(members,{data:{username:user.username}})).toBeOK();
    const other = (await (await guest.request.post(projects,{data:{name:"续集"}})).json()).data.id;
    const path = "回眸.json";
    const saved = "/api/asset-library/saved";
    await expect(await guest.request.post(saved,{data:{
      sources:[{...draft,name:"回眸"}],folderId:"root",idempotencyKey:crypto.randomUUID(),
    }})).toBeOK();
    const {id,version} = (await (await guest.request.get(saved)).json()).data.items[0];
    const prepare = (client:Page, target:number, source:typeof draft, extra:object={}) =>
      client.request.post(placements + "/prepare",{data:{
        projectId:target,path,create:true,draft:source,sources:[],idempotencyKey:crypto.randomUUID(),...extra,
      }});
    expect((await prepare(page,projectId,{id,version})).status()).toBe(404);
    expect((await prepare(guest,other,{id,version:version+1})).status()).toBe(404);
    expect((await prepare(guest,other,draft,{sources:[draft]})).status()).toBe(400);
    expect((await prepare(guest,other,draft,{reference:{...draft,ordinal:0}})).status()).toBe(400);
    const plan = await prepare(guest,other,draft);
    await expect(plan).toBeOK();
    const {token} = (await plan.json()).data;
    await expect(await page.request.delete(members+"/"+user.id)).toBeOK();
    expect((await guest.request.post(placements,{data:{token,confirm:true}})).status()).toBe(404);
    expect((await prepare(guest,other,draft)).status()).toBe(404);
    const read = () => guest.request.get("/api/workspaces/files/read",{params:{projectId:other,path}});
    expect((await read()).status()).toBe(404);
    const click = (name:string) => button(guest,name).click();
    await guest.goto("/#/home");
    await click("素材库");
    await click("我保存的");
    await click("查看 回眸");
    await click("去画布编辑");
    await click("续集");
    await click("新建画布");
    await guest.getByRole("textbox",{name:"画布名称"}).fill("回眸");
    await click("下一步");
    await expect(guest.getByRole("dialog",{name:"确认恢复草稿"})).toContainText(user.username);
    await click("确认分享并恢复");
    await expect(guest.locator(".react-flow__node")).toHaveCount(3);
    await click("编辑图片生成");
    await expect(selection(guest, "生成模型")).toContainText("水彩不可用");
    await expect(button(guest,"生成图片")).toBeDisabled();
    const prompt = guest.getByLabel("原始提示词");
    await expect(prompt).toHaveValue(original);
    await expect(prompt).toBeEditable();
    await guest.screenshot({path:".tmp/react/draft-unavailable.png",animations:"disabled"});
    const doc = await (await read()).json();
    expect(JSON.stringify(doc)).not.toMatch(/apiKey|baseUrl|taskId|objectKey|generationMetadata/);
    expect(doc.nodes.at(-1).data).toMatchObject({prompt:original,modelLabel:"水彩",ratio:"4:3",n:1});
    const invalid = doc.nodes.at(-1).data.mentions[0];
    invalid.sourceId = "xia";
    const current = (await (await guest.request.get("/api/workspaces/files/read", {
      params: {projectId: other, path, snapshot: true},
    })).json()).data;
    const broken = await guest.request.put("/api/workspaces/files/write", {
      params:{projectId:other,path,expectedFileId:current.fileId,expectedRevision:current.revision}, data: Buffer.from(JSON.stringify(doc)), headers:{"Content-Type":"application/octet-stream"},
    });
    expect(broken.status()).toBe(400);
    expect((await (await guest.request.get(historyUrl)).json()).data.total).toBe(0);
    expect(provider.requests).toHaveLength(1);
  } finally {
    await guest.close();
    provider.close();
  }
});

test("删除与回收，项目历史、上传、个人作品和主体独立，草稿可继续编辑与播放", async ({ page, browser }) => {
  test.setTimeout(100000);
  const provider = await recordingProvider();
  const guest = await browser.newPage();
  const saved = "/api/asset-library/saved";
  const subjects = "/api/asset-library/subjects";
  const read = async (url: string) => (await (await guest.request.get(url)).json()).data;
  const cards = (actor: Page) => actor.getByRole("region", { name: "生成历史" }).getByRole("button", { name: /^查看 / });
  const remove = async (actor: Page, label: string, effect: string) => {
    await button(actor, label).click();
    const dialog = actor.getByRole("dialog", { name: "确认删除" });
    await expect(dialog).toContainText(effect);
    await expect(dialog).toContainText("已有画布");
    if (actor === page && label === "删除生成历史") {
      await actor.screenshot({path:".tmp/react/delete-history.png",animations:"disabled"});
    }
    await button(actor, "确认删除").click();
    await expect(dialog).toHaveCount(0);
  };
  try {
    const { projectId, path, draft, original, history } = await generate(page, "delete_owner99", provider.baseUrl);
    const actor = await configuredMember(guest, "delete_member99");
    const memberPath = "/api/workspaces/projects/" + projectId + "/members";
    await expect(await page.request.post(memberPath, { data: { username: actor.username } })).toBeOK();
    await guest.goto("/#/home");
    await page.setViewportSize({width:1280,height:720});
    await button(guest, "素材库").click();
    await button(guest, "生成历史").click();
    await cards(guest).click();
    await expect(button(guest, "去画布编辑")).toBeVisible();
    await expect(button(guest, "删除生成历史")).toHaveCount(0);
    await expect(await guest.request.post(saved, {data:{
      sources:[{...draft,name:"回眸"}],idempotencyKey:crypto.randomUUID(),
    }})).toBeOK();
    const copy = (await read(saved)).items[0];
    const ref = { id:copy.id, version:copy.version, ordinal:0 };
    await expect(await guest.request.post(subjects + "/from-reference", {data:{ reference:ref,name:"银耳环" }})).toBeOK();

    const uploadUrl = "/api/asset-library/my-uploads?mediaType=audio";
    const upload = (await (await page.request.get(uploadUrl)).json()).data.items[0];
    const transfer = "/api/asset-library/assets/" + upload.id;
    expect((await guest.request.post(transfer + "/delete-confirmation")).status()).toBe(404);
    await button(page, "素材库").click();
    await button(page, "我上传的").click();
    await page.getByRole("checkbox", {name:"选择 声音.ogg"}).check({ force:true });
    await button(page, "查看 声音.ogg").click();
    await button(page, "删除上传记录").click();
    await button(page, "取消").click();
    await expect(button(page, "删除上传记录")).toBeVisible();
    await remove(page, "删除上传记录", "这条上传记录");
    await expect(button(page, "查看 声音.ogg")).toHaveCount(0);
    expect((await page.request.get(transfer + "/raw")).status()).toBe(404);
    await expect(page.getByRole("region", { name: "批量操作" })).toHaveCount(0);
    const fileInfo = (await (await page.request.get("/api/workspaces/files/stat", { params:{projectId,path} })).json()).data;
    await expect(await page.request.delete("/api/workspaces/files/remove", {
      data:{projectId,path,expectedFileId:fileInfo.id,expectedRevision:fileInfo.revision},
    })).toBeOK();
    await button(page, "生成历史").click();
    await cards(page).click();
    await remove(page, "删除生成历史", "所有成员");
    await expect(cards(page)).toHaveCount(0);
    expect((await history()).total).toBe(0);
    expect((await guest.request.get(historyUrl+"/"+draft.id)).status()).toBe(404);

    await guest.reload();
    await button(guest, "素材库").click();
    await button(guest, "我保存的").click();
    await button(guest, "查看 回眸").click();
    await expect(guest.getByLabel("提示词原文")).toHaveText(original);
    const references = guest.getByLabel("直接参考");
    await references.getByText("夏禾", {exact:true}).click();
    const audio = references.locator("audio");
    await expect(references.getByRole("slider")).toHaveAttribute("aria-disabled","false");
    await audio.evaluate(async (el: HTMLAudioElement) => { el.muted = true; await el.play(); });
    await expect.poll(() => audio.evaluate((el: HTMLAudioElement) => el.currentTime)).toBeGreaterThan(0);
    const voice = await (await guest.request.get("/api/asset-library/assets/"+copy.id+"/references/0/2?version="+copy.version)).body();
    expect(voice.toString("ascii",0,4)).toBe("OggS");
    const target = "重开.json";
    const plan = await guest.request.post(placements + "/prepare", {data:{
      projectId,path:target,create:true,sources:[],draft:{id:copy.id,version:copy.version},idempotencyKey:crypto.randomUUID(),
    }});
    await expect(plan).toBeOK();
    await expect(await guest.request.post(placements, {data:{token:(await plan.json()).data.token,confirm:true}})).toBeOK();
    await remove(guest, "删除个人副本", "个人副本");
    await expect(button(guest, "查看 回眸")).toHaveCount(0);
    await button(guest, "查看主体 银耳环").click();
    await expect(guest.getByRole("slider")).toHaveAttribute("aria-disabled","false");
    await remove(guest, "删除主体", "主体和随附参考");
    expect((await read(subjects)).total).toBe(0);
    expect((await read(saved)).total).toBe(0);
    await guest.goto("/#/workspace?projectId="+projectId);
    await button(guest, "编辑图片生成").click();
    await expect(guest.getByLabel("原始提示词")).toBeEditable();
    await expect(guest.getByLabel("原始提示词")).toHaveValue(original);
    const files = "/api/workspaces/files/read";
    const canvas = await (await guest.request.get(files,{params:{projectId,path:target}})).json();
    const source = canvas.nodes[0].data.subject.voice.file.url;
    expect(await (await guest.request.get(files,{params:{projectId,path:source}})).body()).toEqual(voice);
    expect(provider.requests).toHaveLength(1);
  } finally {
    await guest.close();
    provider.close();
  }
});
