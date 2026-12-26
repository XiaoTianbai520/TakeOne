import { expect, test, type Page } from "@playwright/test";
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
  const revision = (await (await page.request.get("/api/workspaces/files/read",{
    params:{projectId,path,snapshot:true},
  })).json()).data.revision;
  const input = {projectId,mediaType:"image",providerId:"atelier",modelId:"color",ratio:"4:3",n:1,
    canvasInput:{path,nodeId:"shot",revision}};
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
    await page.getByLabel("更换主体",{exact:true}).selectOption("autumn");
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
    await expect(guest.getByLabel("生成模型").locator("option:checked")).toContainText("水彩不可用");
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
    const broken = await guest.request.put("/api/workspaces/files/write", {
      params:{projectId:other,path}, data: Buffer.from(JSON.stringify(doc)), headers:{"Content-Type":"application/octet-stream"},
    });
    expect(broken.status()).toBe(400);
    expect((await (await guest.request.get(historyUrl)).json()).data.total).toBe(0);
    expect(provider.requests).toHaveLength(1);
  } finally {
    await guest.close();
    provider.close();
  }
});
