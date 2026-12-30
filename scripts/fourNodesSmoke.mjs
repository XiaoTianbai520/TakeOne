import { pathToFileURL } from "node:url";
import { readFileSync, mkdirSync } from "node:fs";
import path from "node:path";
import { expect } from "@playwright/test";
import { launchBrowser, pageOptions } from "./design-fidelity/capture.mjs";
import { startStaticServer } from "./uiSmoke.mjs";

const out = process.argv[2] ?? ".tmp/four-nodes";
const sample = name => JSON.parse(readFileSync("docs/api/122/" + name + ".json", "utf8"));
const canvas = sample("canvas");
const history = sample("history");
const media = name => readFileSync("apps/web/prototype/media/" + name);
const video = media("clip2.mp4");
const user = { id: 12, username: "director", nickname: "导演", role: "user", status: "active", helloCompleted: true };
const project = { id: 8, name: "归来", role: "owner", memberCount: 2, ownerUsername: user.username, canvasCount: 1 };
const file = { ...canvas.save.response.body.data, type: "file" };

export async function openFourNodes(page, baseUrl, theme = "dark", standalone = true, fixture = {}) {
  const { width } = page.viewportSize();
  page.setDefaultTimeout(4500);
  const errors = [];
  const button = name => page.getByRole("button", {name,exact:true});
  const title = name => page.getByRole("heading",{name,exact:true});
  const shot = name => page.screenshot({ path: path.join(out,[width,theme,name].join("-") + ".png") });
  const input = page.getByRole("textbox", { name:"创作提示词" });
  const toolbar = page.getByRole("toolbar",{name:"作品操作"});
  const panel = page.getByRole("region",{name:/提示词面板/});
  async function checkPlacement(name) {
    const rects = await Promise.all([title(name),page.getByRole("article").filter({has:title(name)}),toolbar,panel]
      .map(item=>item.boundingBox()));
    for (const i of [2,3]) for(let j=0;j<i;j++) {
      const a=rects[i], b=rects[j];
      expect(a.x+a.width <= b.x || b.x+b.width <= a.x || a.y+a.height <= b.y || b.y+b.height <= a.y,
        "标题、卡片与浮层不得重叠 "+JSON.stringify({a,b})).toBe(true);
    }
    await expect(toolbar).toBeInViewport({ratio:1});
    await expect(panel).toBeInViewport({ratio:1});
  }
  const saved = async () => expect(page.getByRole("status").filter({hasText:"已保存"})).toHaveCount(1);
  let snapshot = structuredClone(canvas.reload.response.body.data);
  const doc = () => JSON.parse(snapshot.text);
  fixture.init?.(snapshot, doc);
  const replace = nodes => { snapshot.text = JSON.stringify({ ...doc(), nodes, edges: [] }); };
  const calls = [];
  const original = doc();
  const source = history.targetPrepare.request.body.sources[0];
  const model = {providerId:"studio", modelId:"clip",label:"短片", type:"video", mode:["text"],
    supportedRatios:["16:9","1:1"], durationResolutionMap:[{ duration:[6,10],resolution:["1080P"] }]};
  let stale = false;
  let receiptLost = false;
  const data = {
    "/api/auth/me":user, "/api/workspaces/projects":[project], "/api/workspaces/check":{ projectId:8 },
    "/api/settings/get":{ ui:{theme},providers:[{id:"studio",label:"片场",enabled:true,protocol:"openai-completions",apiKey:"<TEST_ONLY>",apiUrl:"https://example.invalid/v1",models:[{id:"write",label:"写作"}]}] },
    "/api/workspaces/files/list":{entries:[file],empty:false}, "/api/agent/list":[], "/api/ai/media/models":[model],
    ...fixture.endpoints,
    "/api/asset-library/generation-history":{items:[],page:0,total:0,size:36},
    "/api/asset-library/my-uploads":{items:[{...history.saveFromCanvas.response.body.data,...source,
      displayName:"潮汐.mp4"}],page:0,total:1,size:36},
  };
  page.on("pageerror", e => errors.push(e.message));
  await page.route("**/*",async route => {
    const req = route.request();
    const { origin,pathname,searchParams } = new URL(req.url());
    if (origin !== baseUrl) return route.abort();
    if (!pathname.startsWith("/api/")) return route.continue();
    const ok = data => route.fulfill({json:{ code:200,data,message:"成功" }});
    const replay = entry => route.fulfill({status:entry.response.status,json:entry.response.body});
    try {
      if (await fixture.route?.({ req, route, pathname, searchParams, snapshot, doc, replay, ok })) return;
      if (req.method() === "GET") {
        if (pathname.endsWith("/files/read")) {
          const key = searchParams.get("path");
          if (key === file.path) return searchParams.has("snapshot") ? ok(snapshot) : route.fulfill({body:snapshot.text});
          if (key === "assets/story/content.md") return route.fulfill({body:"海月夜归"});
          if (key === "assets/canvas-media/sea") return route.fulfill({contentType:"image/jpeg",body:media("scene1.jpg")});
          if (key === "assets/canvas-media/voice") return route.fulfill({contentType:"audio/wav",body:media("sea.wav")});
          if (key?.startsWith("assets/canvas-media/")) return route.fulfill({contentType:"video/mp4",body:video});
        }
        if (pathname.endsWith("/thumbnail")) return route.fulfill({contentType:"image/jpeg",body:media("scene4.jpg")});
        if (pathname in data) return ok(data[pathname]);
      }
      if (pathname === "/api/workspaces/text/read") {
        const {source} = sample("writing").after.response.body.data;
        expect(req.postDataJSON().nodeId).toBe(source.nodeId);
        return ok({ source:{...source,canvas:{...source.canvas,revision:snapshot.revision}},text:"海月夜归" });
      }
      if (pathname === "/api/ai/media/preview") {
        const input = req.postDataJSON();
        const target = doc().nodes.find(n => n.id === input.canvasInput.nodeId);
        expect(input.canvasInput).toEqual({path:file.path,fileId:snapshot.fileId,revision:snapshot.revision,nodeId:target.id});
        expect(input.modelId).toBe(target.data.modelId);
        expect(input).toMatchObject(target.data.parameters);
        const preview = sample("media").preview.response.body.data;
        return ok({ ...preview, fields:{ prompt:target.data.prompt,mode:"text",revision:"model-5" },
          text:target.data.prompt,images:[] });
      }
      calls.push(pathname);
      if (pathname === "/api/workspaces/files/write") {
        expect(req.method()).toBe("PUT");
        expect(Object.fromEntries(searchParams)).toMatchObject({
          projectId:"8",path:file.path,expectedFileId:snapshot.fileId,expectedRevision:snapshot.revision,
        });
        if (stale) return replay(canvas.stale);
        snapshot.text = req.postData();
        expect(doc().toonflowCanvas).toBe(true);
        snapshot.revision = String(Number(snapshot.revision)+1);
        return ok({...file,revision:snapshot.revision});
      }
      if (pathname === "/api/isolated/upload") {
        expect(req.method()).toBe("PUT");
        expect(req.postDataBuffer()?.length).toBe(video.length);
        return route.fulfill({status:200,body:""});
      }
      if (pathname === "/api/asset-library/my-uploads") {
        expect(req.postDataJSON()).toMatchObject({projectId:8,mimeType:"video/mp4",sizeBytes:video.length});
        return ok({uploadId:history.uploadComplete.request.url.split("/").at(-2), mode:"single", uploadUrl:baseUrl+"/api/isolated/upload"});
      }
      if (pathname === history.uploadComplete.request.url) return replay(history.uploadComplete);
      for (const scenario of ["targetPrepare","targetConfirm","saveFromCanvas"]) {
        const entry = history[scenario];
        if (pathname !== entry.request.url) continue;
        expect(req.method()).toBe(entry.request.method);
        const body = req.postDataJSON();
        const expected = structuredClone(entry.request.body);
        if ("idempotencyKey" in expected) expected.idempotencyKey = expect.stringMatching(/^[a-f0-9-]{36}$/);
        expect(body).toEqual(expected);
        if (scenario === "targetConfirm") {
          const before = doc();
          snapshot = structuredClone(history.targetReload.response.body.data);
          // 夹具调整过舞台位置，定向放入只替换结果，不改变任何节点位置。
          const after = doc();
          for (const node of after.nodes) node.position = before.nodes.find(n=>n.id===node.id).position;
          snapshot.text = JSON.stringify(after);
          if (!receiptLost) { receiptLost = true; return route.abort(); }
        }
        return replay(entry);
      }
      throw Error("未声明请求 " + req.method() + " " + pathname);
    } catch(e) {
      errors.push(e.message);
      return route.abort();
    }
  });
  try {
    const navigate = async () => {
      await page.goto(baseUrl+"/#/workspace?projectId=8");
      await expect(page.locator("html")).toHaveAttribute("data-theme",theme);
      await expect(button("添加文本节点")).toBeVisible();
    };
    if (standalone) {
      await navigate();
      return { calls, errors, doc };
    }
    await navigate();
    await title("镜头1").click();
    await input.press("Control+Home");
    await input.press("Z");
    await expect(input).toHaveJSProperty("selectionStart",1);
    await input.press("W");
    await expect(input).toHaveValue("ZW"+original.nodes[3].data.prompt);
    await expect(input).toHaveJSProperty("selectionStart",2);
    await saved();
    expect(doc().nodes[3].data.mentions).toEqual(original.nodes[3].data.mentions.map(m=>({
      ...m,start:m.start+2,end:m.end+2,
    })));
    await shot("caret");
    snapshot=structuredClone(canvas.reload.response.body.data);
    const sourceNode = structuredClone(original.nodes[1]);
    delete sourceNode.data.outputs;
    replace([
      sourceNode, ...[original.nodes[0], {...original.nodes[0], id:"empty",position:{x:150,y:345},data:{label:"文本"}},
        original.nodes[2]].map(node => ({
        ...node, data:{...node.data, prompt:"@海", mentions:[{sourceId:"img",start:0,end:2}], parameters:{}},
      })),
    ]);
    const preconnected = doc();
    preconnected.edges = preconnected.nodes.slice(1).map(n=>({id:"edge-"+n.id,source:"img",target:n.id}));
    snapshot.text = JSON.stringify(preconnected);
    await page.reload();
    await expect(page.getByRole("button",{name:"播放音频"})).toBeVisible();
    await expect(page.getByText("海月夜归",{exact:true})).toBeVisible();
    await shot("waiting-text-audio");
    for (const name of ["文本","剧本","旁白"]) {
      const node = page.getByRole("article").filter({has:title(name)});
      const badge = await node.getByText("等待输入",{exact:true}).boundingBox();
      const content = name === "旁白" ? node.getByRole("button",{name:"播放音频"}) : node.locator("p");
      const box = await content.boundingBox();
      expect(badge.y + badge.height, name + "状态不能遮挡内容").toBeLessThanOrEqual(box.y);
    }
    replace([]);
    await page.reload();
    await expect(button("添加文本节点")).toBeVisible();
    const tools = page.getByRole("complementary",{name:"节点工具"});
    const labels = ["文本","图片","视频","音频"];
    await expect(tools.getByRole("button",{name:/^添加.*节点$/})).toHaveCount(4);
    for (const name of labels) {
      await button("添加"+name+"节点").click();
      await expect(title(name)).toBeVisible();
      await expect(input).toBeVisible();
      if (name !== "文本") await expect(button("上传"+name)).toBeVisible();
      await shot("create-"+name);
      await button("删除 "+name).click();
      await expect(input).toHaveCount(0);
    }
    await saved();
    expect(doc().nodes).toEqual([]);
    const menu = page.getByRole("menu",{name:"添加节点"});
    for(const method of ["right","double"]) {
      if(method === "right") await page.mouse.click(180,175,{button:"right"});
      else await page.mouse.dblclick(785,235);
      await expect(menu.getByRole("menuitem")).toHaveText(labels);
      await menu.getByRole("menuitem",{name:method === "right"?"图片":"视频"}).click();
    }
    await expect(input).toBeVisible();
    await input.pressSequentially("@");
    await input.press("Enter");
    await expect(input).toHaveValue("@图片");
    await expect(page.getByText("等待输入",{exact:true})).toBeVisible();
    // 在绑定前、后分别粘贴同名纯文本。删除第一处后，字符串相同但参考身份不同。
    await saved();
    const imageId = doc().nodes.find(n => n.type === "imageNode").id;
    const first = async () => {
      await input.press("Home");
      for (let i = 0; i < 3; i++) await input.press("Shift+ArrowRight");
      await input.press("Delete");
      await expect(input).toHaveValue("@图片");
    };
    await input.press("Home");
    await page.keyboard.insertText("@图片");
    await first();
    await saved();
    await expect.poll(() => doc().nodes.find(n => n.type === "videoNode").data.mentions)
      .toEqual([{sourceId:imageId,start:0,end:3}]);
    expect(doc().edges).toHaveLength(1);
    await input.press("End");
    await page.keyboard.insertText("@图片");
    await first();
    await saved();
    await expect.poll(() => doc().edges).toEqual([]);
    await expect(button("移除参考 图片")).toHaveCount(0);
    await input.fill("");
    await input.pressSequentially("@");
    await input.press("Enter");
    await expect(input).toHaveValue("@图片");
    await input.pressSequentially("@");
    await input.press("Enter");
    await expect(input).toHaveValue("@图片@图片");
    await input.press("Backspace");
    await expect(input).toHaveValue("@图片");
    await input.press("End");
    await input.press("Backspace");
    await saved();
    await expect.poll(()=>doc().edges).toEqual([]);
    await panel.getByRole("button", { name: /模型/ }).click();
    await page.getByRole("option",{ name:"短片" }).click();
    await panel.getByRole("button", { name: /比例/ }).click();
    await page.getByRole("option",{ name:"1:1" }).click();
    await saved();
    expect(doc().nodes.find(n=>n.type==="videoNode").data).toMatchObject({
      providerId:"studio", modelId:"clip", parameters:{ratio:"1:1"},
    });
    await input.fill("镜头很长".repeat(300));
    await button("更多设置").click();
    await expect(toolbar).toBeInViewport({ratio:1});
    await expect(panel).toBeInViewport({ratio:1});
    await shot("long");
    await input.press("Escape");
    await input.press("Escape");
    await expect(input).toHaveCount(0);
    const card = page.getByRole("article").filter({has:title("视频")});
    const before = await card.boundingBox();
    await title("视频").click();
    expect(await card.boundingBox()).toEqual(before);
    await button("调整节点大小").press("ArrowRight");
    await expect.poll(async()=>(await card.boundingBox()).width).toBe(before.width+16);
    await saved();
    await page.reload();
    await title("视频").click();
    await expect(input).toHaveValue("镜头很长".repeat(300));
    await expect(panel.getByRole("button",{ name:/比例/ })).toContainText("1:1");
    await expect(panel.getByRole("button",{ name:/模型/ })).toContainText("短片");
    await page.mouse.click(480,112);
    await expect(input).toHaveCount(0);
    const port = page.getByLabel("图片输出",{exact:true});
    const box = await port.boundingBox();
    await page.mouse.move(box.x+box.width/2,box.y+box.height/2);
    await page.mouse.down();
    await page.mouse.move(475,415,{steps:15});
    await page.mouse.up();
    await menu.getByRole("menuitem",{name:"视频"}).click();
    await expect(input).toHaveValue("@图片");
    await saved();
    expect(doc().edges).toHaveLength(1);
    await shot("waiting");
    await button("移除参考 图片").click();
    await saved();
    expect(doc().edges).toHaveLength(0);
    await button("撤销").click();
    await expect(input).toHaveValue("@图片");
    await saved();
    snapshot=structuredClone(canvas.reload.response.body.data);
    const clips = original.nodes.slice(3).map((n,i)=>({...n,position:{x:112+i*365,y:150}}));
    replace(clips.map(n=>({...n,data:{...n.data,prompt:"",mentions:[]}})));
    await page.reload();
    await expect(page.locator("video")).toHaveCount(3);
    await page.keyboard.down("Control");
    await page.mouse.click(103,500);
    for(let i=0;i<3;i++) await page.mouse.click(240+i*365,235);
    await page.keyboard.up("Control");
    await expect(input).toHaveCount(0);
    await expect(page.locator("video")).toHaveCount(3);
    expect(await page.locator("video").evaluateAll(v=>v.every(el=>el.paused))).toBe(true);
    await shot("multiple");
    snapshot=structuredClone(canvas.reload.response.body.data);
    const scene=doc();
    delete scene.nodes[3].data.outputs;
    scene.nodes[3].position={x:460,y:120};
    scene.nodes[2].position={x:820,y:120};
    snapshot.text=JSON.stringify(scene);
    await page.reload();
    await title("镜头1").click();
    const node = page.getByRole("article").filter({has:title("镜头1")});
    await node.getByRole("button",{name:"素材库"}).click();
    const uploads = button("我上传的");
    const beforeSwitch = await uploads.boundingBox();
    await uploads.dblclick({delay:105});
    await expect(page.getByText(/选用后直接放入此节点/)).toBeVisible();
    await expect(button("选用 潮汐.mp4")).toBeVisible();
    expect(Math.abs((await uploads.boundingBox()).y - beforeSwitch.y)).toBeLessThan(2);
    await shot("share");
    await page.keyboard.press("Escape");
    const plan = page.getByRole("dialog",{name:"添加到画布遇到问题"});
    await expect(plan).toHaveCount(0);
    await expect(node.getByRole("button",{name:"素材库"})).toBeFocused();
    expect(calls).not.toContain(history.targetConfirm.request.url);
    const chooser = page.waitForEvent("filechooser");
    await button("上传视频").click();
    await (await chooser).setFiles({name:"潮汐.mp4",mimeType:"video/mp4",buffer:video});
    await expect(plan.getByRole("alert")).toBeVisible();
    await expect(button("确认分享并添加")).toHaveCount(0);
    await plan.getByRole("button",{name:"重试"}).click();
    await expect(plan).toHaveCount(0);
    await expect(input).toHaveValue(original.nodes[3].data.prompt);
    await toolbar.getByRole("button",{name:"保存",exact:true}).click();
    await expect(toolbar.getByText("已保存")).toBeVisible();
    await checkPlacement("镜头1");
    await shot("placed");
    expect(calls.filter(url=>url===history.targetConfirm.request.url)).toHaveLength(2);
    expect(calls.filter(url=>url===history.saveFromCanvas.request.url)).toHaveLength(1);
    stale=true;
    await input.fill("保留现场的本地修改");
    await expect(page.getByRole("alert")).toContainText("画布版本冲突");
    await expect(input).toHaveValue("保留现场的本地修改");
    await shot("conflict");
    expect(errors).toEqual([]);
    console.log(theme,width,"四类节点、提及、切换、预连、直接放入、回执重试与冲突通过，零任务");
  } finally {
    if(errors.length) console.error(errors);
    if (!standalone) {
      await shot("last");
      await page.close();
    }
  }
}

async function main() {
mkdirSync(out, { recursive: true });
const {server,baseUrl} = await startStaticServer();
const browser = await launchBrowser();
try {
  for(const theme of ["dark","light"]) for(const [width,height] of [[1280,720],[1600,960],[2560,1440]]) {
    await openFourNodes(await browser.newPage(pageOptions(width,height,theme)), baseUrl,theme,false);
  }
} finally {
  await browser.close();
  server.close();
}
}
if (process.argv[1] && pathToFileURL(process.argv[1]).href === import.meta.url) await main();
