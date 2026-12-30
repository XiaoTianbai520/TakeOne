import { expect, test, type Page } from "../browserTest";
import { configuredMember } from "./account";
import { dressScene, recordingProvider, submitImage } from "./modelInput";

const historyUrl = "/api/asset-library/generation-history";
const placements = "/api/asset-library/placements";
const button = (page: Page, name: string) => page.getByRole("button", {name, exact:true});

async function generate(page: Page, account: string, baseUrl: string) {
  const scene = await dressScene(page, account, baseUrl);
  const { projectId, path, read, write, prompt } = scene;
  await page.goto("/#/home");
  const original = prompt + "，手写 @夏禾\n<图片 1> ";
  const doc = await read();
  Object.assign(doc.nodes.at(-1).data, {providerId:"atelier",modelId:"color",parameters:{ratio:"4:3"},prompt:original});
  await write(doc);
  await submitImage(page,projectId,path);
  const history = async () => (await (await page.request.get(historyUrl,{params:{projectId}})).json()).data;
  await expect.poll(async () => (await history()).total).toBe(1);
  const { id, version } = (await history()).items[0];
  return { ...scene, original, history, draft: {id,version} };
}

test("复制与重新放入保留历史原文和现有节点，不从历史恢复隐含的生成配置", async ({page}) => {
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
    const previous = await read();
    expect(previous.nodes).toHaveLength(6);
    await expect(button(page,"去画布编辑")).toHaveCount(0);
    await click("添加到画布");
    await expect(page.getByLabel("画布",{exact:true}).getByRole("article")).toHaveCount(7);
    const added = await read();
    expect(added.nodes.at(-1)).toMatchObject({type:"imageNode",data:{outputs:{image:{value:{mimeType:"image/png"}}}}});
    expect(added.nodes.slice(0,-1)).toEqual(previous.nodes);
    expect(added.edges).toEqual(previous.edges);
    expect(added.nodes.at(-1).data).toMatchObject({prompt:"",mentions:[],parameters:{}});
    expect(added.nodes.at(-1).data).not.toHaveProperty("modelId");
    expect((await history()).total).toBe(1);
    expect((await (await page.request.get(historyUrl+"/"+draft.id)).json()).data.originalPrompt).toBe(original);
    expect(provider.requests).toHaveLength(1);
  } finally {provider.close();}
});

test("重新放入时复核权限，离开项目后仅本人可添加已保存的个人作品", async ({page,browser}) => {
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
        projectId:target,path,create:true,sources:[source],idempotencyKey:crypto.randomUUID(),...extra,
      }});
    expect((await prepare(page,projectId,{id,version})).status()).toBe(404);
    const stale = await prepare(guest,other,{id,version:version+1});
    expect(stale.status()).toBe(409);
    expect((await stale.json()).data.code).toBe("PLACEMENT_CONFLICT");
    expect((await prepare(guest,other,draft,{draft})).status()).toBe(400);
    expect((await prepare(guest,other,draft,{reference:{...draft,ordinal:0}})).status()).toBe(400);
    const plan = await prepare(guest,other,draft);
    await expect(plan).toBeOK();
    const {token} = (await plan.json()).data;
    await expect(await page.request.delete(members+"/"+user.id)).toBeOK();
    expect((await guest.request.post(placements,{data:{token,confirm:true}})).status()).toBe(403);
    const revoked = await prepare(guest,other,draft);
    expect(revoked.status()).toBe(403);
    expect((await revoked.json()).data.code).toBe("FORBIDDEN_ROLE");
    const read = () => guest.request.get("/api/workspaces/files/read",{params:{projectId:other,path}});
    expect((await read()).status()).toBe(404);
    const click = (name:string) => button(guest,name).click();
    await guest.goto("/#/home");
    await click("素材库");
    await click("我保存的");
    await click("查看 回眸");
    await click("添加到画布");
    await click("续集");
    await click("新建画布");
    await guest.getByRole("textbox",{name:"画布名称"}).fill("回眸");
    const target = guest.getByRole("dialog",{name:"选择目标画布"});
    await expect(target).toContainText("添加后项目成员可见");
    await target.getByRole("button",{name:"添加到画布"}).click();
    await expect(guest.getByLabel("画布",{exact:true}).getByRole("article")).toHaveCount(1);
    await guest.getByRole("heading",{name:"回眸",exact:true}).click();
    await expect(guest.getByLabel("创作提示词")).toBeEditable();
    await expect(guest.getByLabel("创作提示词")).toHaveValue("");
    await expect(button(guest,"重新生成")).toBeDisabled();
    const doc = await (await read()).json();
    expect(JSON.stringify(doc)).not.toMatch(/apiKey|baseUrl|taskId|objectKey|generationMetadata/);
    expect(doc.nodes.at(-1).data.prompt).not.toEqual(original);
    doc.nodes.at(-1).data.prompt = "@夏禾";
    doc.nodes.at(-1).data.mentions = [{sourceId:"xia",start:0,end:3}];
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

test("删除与回收，上传、历史、个人副本与已放回画布的图片独立", async ({ page, browser }) => {
  test.setTimeout(100000);
  const provider = await recordingProvider();
  const guest = await browser.newPage();
  const saved = "/api/asset-library/saved";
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
    await expect(button(guest, "添加到画布")).toBeVisible();
    await expect(button(guest, "删除生成历史")).toHaveCount(0);
    await expect(await guest.request.post(saved, {data:{
      sources:[{...draft,name:"回眸"}],idempotencyKey:crypto.randomUUID(),
    }})).toBeOK();
    const copy = (await read(saved)).items[0];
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
    await expect(references.getByText("参考图 · 图 1",{exact:true})).toBeVisible();
    const image = await guest.request.get("/api/asset-library/assets/"+copy.id+"/references/0/0?version="+copy.version);
    await expect(image).toBeOK();
    expect((await image.body()).toString("ascii",1,4)).toBe("PNG");
    const target = "重开.json";
    const plan = await guest.request.post(placements + "/prepare", {data:{
      projectId,path:target,create:true,sources:[{id:copy.id,version:copy.version}],idempotencyKey:crypto.randomUUID(),
    }});
    await expect(plan).toBeOK();
    await expect(await guest.request.post(placements, {data:{token:(await plan.json()).data.token,confirm:true}})).toBeOK();
    await remove(guest, "删除个人副本", "个人副本");
    await expect(button(guest, "查看 回眸")).toHaveCount(0);
    expect((await read(saved)).total).toBe(0);
    await guest.goto("/#/workspace?projectId="+projectId);
    await guest.getByRole("heading",{name:"回眸",exact:true}).click();
    await expect(guest.getByLabel("创作提示词")).toBeEditable();
    await expect(guest.getByLabel("创作提示词")).toHaveValue("");
    const files = "/api/workspaces/files/read";
    const canvas = await (await guest.request.get(files,{params:{projectId,path:target}})).json();
    const source = canvas.nodes[0].data.outputs.image.value.url;
    const placed = await guest.request.get(files,{params:{projectId,path:source}});
    await expect(placed).toBeOK();
    expect((await placed.body()).toString("ascii",1,4)).toBe("PNG");
    expect(provider.requests).toHaveLength(1);
  } finally {
    await guest.close();
    provider.close();
  }
});
