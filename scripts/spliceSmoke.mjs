import { pathToFileURL } from "node:url";
import { execFileSync } from "node:child_process";
import { readFileSync, mkdirSync } from "node:fs";
import { join } from "node:path";
import { expect } from "@playwright/test";
import { launchBrowser, pageOptions, capture } from "./design-fidelity/capture.mjs";
import { startStaticServer } from "./uiSmoke.mjs";
import { openFourNodes } from "./fourNodesSmoke.mjs";

const out = process.argv[2] ?? ".tmp/splice";
const sample = name => JSON.parse(readFileSync("docs/api/122/" + name + ".json", "utf8"));
const splice = sample("splice");
const history = sample("history");
function clip(color, size, fps, sound, seconds = 6) {
  return execFileSync("ffmpeg", ["-v","error","-f","lavfi","-i","color=c="+color+":size="+size+":rate="+fps,
    ...(sound ? ["-f","lavfi","-i","sine=frequency="+sound,"-c:a","aac"] : []),
    "-t", String(seconds), "-c:v","libx264","-bf","0","-g","600","-movflags","+frag_keyframe+empty_moov","-f","mp4","pipe:1"]);
}
const videos = { joined:clip("purple","180x320",30,null,16), film1:clip("red","320x180",24,440),film2:clip("green","180x320",30),film3:clip("blue","220x220",25,880) };

export async function openSplice(page, baseUrl, theme = "dark", mode = "complete") {
  const submitted = [];
  let polls = 0;
  const actions = [];
  const fixture = {
    init(snapshot, doc) {
      if (mode === "history") {
        Object.assign(snapshot,history.restored.response.body.data,{revision:"12"});
        const view = doc();
        view.nodes.pop();
        view.viewport.x = -1700;
        snapshot.text = JSON.stringify(view);
        return;
      }
      const view = doc();
      view.viewport = { x:-944, y:58, zoom:1 };
      snapshot.text = JSON.stringify(view);
    },
    async route({req, route, pathname, searchParams, snapshot, doc, replay}) {
      if (pathname.endsWith("/files/read")) {
        const data = videos[searchParams.get("path")?.split("/").at(-1)];
        if (data) {
          await route.fulfill({contentType:"video/mp4",body:data});
          return true;
        }
      }
      if (mode === "history") {
        const item = history.detail.response.body.data;
        if (pathname === "/api/asset-library/assets/"+item.id+"/raw") {
          actions.push("raw");
          await route.fulfill({contentType:"video/mp4",body:videos.joined});
          return true;
        }
        for (const scenario of ["list","detail","prepare","confirm"]) {
          const entry = history[scenario];
          const url = new URL(entry.request.url,baseUrl);
          if (pathname !== url.pathname) continue;
          expect(req.method()).toBe(entry.request.method);
          if (scenario === "list") {
            if (searchParams.get("origin") !== "composed" || searchParams.get("mediaType") !== "video") return;
            expect(Object.fromEntries(searchParams)).toMatchObject(Object.fromEntries(url.searchParams));
          }
          if (scenario === "prepare") expect(req.postDataJSON()).toEqual({
            ...entry.request.body,idempotencyKey:expect.stringMatching(/^[\da-f-]{36}$/),
          });
          if (scenario === "confirm") {
            expect(req.postDataJSON()).toEqual(entry.request.body);
            Object.assign(snapshot,history.restored.response.body.data);
          }
          actions.push(scenario);
          await replay(entry);
          return true;
        }
      }
      if (pathname.startsWith(splice.submit.request.url)) {
        const submit = pathname === splice.submit.request.url;
        const scenario = submit
          ? mode === "replay" && submitted.length ? "replay" : ["mute","revoked"].includes(mode) ? mode : "submit"
          : pathname.endsWith("/cancel") ? mode
            : ["cancel","lateCancel"].includes(mode) || !polls++ ? "poll" : mode;
        const entry = splice[scenario];
        actions.push(scenario);
        expect(pathname).toBe(entry.request.url);
        expect(req.method()).toBe(entry.request.method);
        if (submit) {
          const data = req.postDataJSON();
          const key = await req.headerValue("idempotency-key");
          submitted.push({ key, data });
          expect(key).toMatch(/^[\w.:-]{8,128}$/);
          expect(data).toEqual(entry.request.body);
          if (mode === "replay") {
            if (submitted.length === 1) {
              Object.assign(snapshot, history.reload.response.body.data);
              await route.abort("connectionreset");
              return true;
            }
            expect(submitted[1]).toEqual(submitted[0]);
          }
        }
        if (entry.response.body.data?.status === "succeeded") Object.assign(snapshot, history.reload.response.body.data);
        const response = structuredClone(entry);
        if (entry.response.status === 200) response.response.body.data.idempotencyKey = submitted.at(-1).key;
        await replay(response);
        return true;
      }
    },
  };
  const context = await openFourNodes(page, baseUrl, theme, true, fixture);
  return { ...context, submitted, actions };
}

const button = (root,name) => root.getByRole("button",{name,exact:true});
async function selectThree(page) {
  await expect(page.locator("video")).toHaveCount(3);
  await page.keyboard.down("Control");
  for(const x of [950,240,600]) await page.mouse.click(x,240);
  await page.keyboard.up("Control");
  expect(await page.locator("video").evaluateAll(list=>list.every(v=>v.paused))).toBe(true);
  const toolbar = page.getByRole("toolbar",{name:"多选操作"});
  await expect(toolbar).toBeInViewport({ratio:1});
  const box = await toolbar.boundingBox();
  const videos = await page.locator("video").evaluateAll(list=>list.map(v=>v.getBoundingClientRect().toJSON()));
  for(const v of videos) expect(box.x+box.width<=v.x || box.x>=v.right || box.y+box.height<=v.bottom-80 || box.y>=v.bottom,
    "多选工具栏不遮挡播放控件").toBe(true);
  await button(page,"拼接视频").click();
  const modal = page.getByRole("dialog",{name:"拼接视频"});
  await expect(modal).toContainText("视频片段 · 3");
  await expect(modal.getByRole("button",{name:/^镜头/})).toHaveText(["镜头1","镜头2","镜头3"]);
  return modal;
}

async function run(page, baseUrl, theme) {
  const ctx = await openSplice(page,baseUrl,theme);
  const before = ctx.doc();
  try {
    const modal = await selectThree(page);
    await button(modal,"前移 镜头2").press("Enter");
    await expect(modal.getByRole("button",{name:/^镜头/})).toHaveText(["镜头2","镜头1","镜头3"]);
    await button(modal,"镜头2").dragTo(button(modal,"镜头1"));
    await expect(modal.getByRole("button",{name:/^镜头/})).toHaveText(["镜头1","镜头2","镜头3"]);
    const preview = modal.getByLabel("拼接预览",{exact:true});
    const status = modal.getByRole("slider",{name:"预览进度"});
    const trim = modal.getByRole("spinbutton",{name:/起点/});
    const end = modal.getByRole("spinbutton",{name:/终点/});
    const ratio = async value => expect.poll(async () => {
      const rect = await preview.boundingBox();
      return rect && rect.width/rect.height;
    }).toBeCloseTo(value,2);
    const frame = async name => {
      await modal.getByRole("button",{name:/画幅/}).click();
      await page.getByRole("option",{name,exact:true}).click();
    };
    const record = name => capture(page,join(out,[page.viewportSize().width,theme,name].join("-")),theme,
      {modal,preview,status,trim,end,start:button(modal,"开始拼接")});
    await ratio(16/9);
    await expect(button(modal,"开始拼接")).toBeInViewport({ratio:1});
    const initial = await record("initial");
    await button(modal,"镜头2").dragTo(button(modal,"镜头1"));
    await ratio(9/16);
    await button(modal,"镜头1").click();
    await trim.fill("2");
    await trim.press("Tab");
    await expect(end).toBeFocused();
    await end.fill("99");
    await expect(end).toHaveValue("99");
    await expect(end).toHaveAttribute("aria-invalid","true");
    await expect(trim).toHaveAttribute("aria-invalid","false");
    await expect(modal.getByRole("alert")).toContainText("6 秒");
    await expect(button(modal,"开始拼接")).toBeDisabled();
    await expect(button(modal,"播放预览")).toBeDisabled();
    const invalid = await record("invalid");
    expect(invalid.start.box).toEqual(initial.start.box);
    await button(modal,"镜头3").click();
    await expect(button(modal,"开始拼接")).toBeDisabled();
    await expect(end).toHaveValue("6");
    await button(modal,"镜头1").click();
    await expect(end).toHaveValue("99");
    await end.fill("5.5");
    await expect(button(modal,"开始拼接")).toBeEnabled();
    await expect(status).toHaveAttribute("max","15.5");
    await end.fill("2.001");
    await expect(status).toHaveAttribute("max","12.001");
    await expect(modal).toContainText("00:00 / 00:12.001");
    await expect(button(modal,"开始拼接")).toBeEnabled();
    await end.press("ArrowUp");
    await expect(end).toHaveValue("2.101");
    await end.press("ArrowDown");
    await expect(end).toHaveValue("2.001");
    await button(modal,"增加终点 0.1 秒").click();
    await expect(end).toHaveValue("2.101");
    await button(modal,"减少终点 0.1 秒").click();
    await expect(end).toHaveValue("2.001");
    for (const raw of ["3..45", "5a"]) {
      await end.press("Control+a");
      await page.keyboard.insertText(raw);
      await end.press("Tab");
      await expect(end).toHaveValue(raw);
      await expect(button(modal,"开始拼接")).toBeDisabled();
    }
    for (const bad of ["2","1.999","2.0009","6.001","","-1","1e0","12345678901234567890"]) {
      await end.fill(bad);
      await expect(end).toHaveValue(bad);
      await expect(button(modal,"开始拼接")).toBeDisabled();
      await expect(modal.getByRole("alert")).toBeInViewport({ratio:1});
    }
    await end.press("Control+a");
    await end.press("Delete");
    await end.pressSequentially("5.999");
    await expect(end).toHaveValue("5.999");
    await expect(status).toHaveAttribute("max","15.999");
    expect(ctx.submitted).toHaveLength(0);
    expect(ctx.doc()).toEqual(before);
    await record("ms");
    await end.fill("6");
    await expect(modal).toContainText("00:00 / 00:16");
    await expect(status).toHaveAttribute("max","16");
    const edited = await record("trim");
    expect(edited.start.box).toEqual(initial.start.box);
    await frame("1:1");
    await ratio(1);
    await button(modal,"后移 镜头2").click();
    await ratio(1);
    await modal.getByText("保留原声",{exact:true}).click();
    await expect(preview).toHaveJSProperty("muted",true);
    await frame("9:16");
    await ratio(9/16);
    await frame("16:9");
    await ratio(16/9);
    await frame("跟随首个视频");
    await button(modal,"前移 镜头2").click();
    await ratio(9/16);
    await modal.getByText("保留原声",{exact:true}).click();
    await expect(preview).toHaveJSProperty("muted",false);
    await button(modal,"播放预览").click();
    await expect(preview).toHaveJSProperty("paused",false);
    await expect(preview).toHaveJSProperty("videoWidth",180);
    await button(modal,"暂停预览").click();
    await status.press("Home");
    for(let i=0;i<4;i++) await status.press("PageUp");
    await expect(preview).toHaveJSProperty("videoWidth",320);
    await expect.poll(()=>preview.evaluate(v=>v.currentTime)).toBeCloseTo(2.4,1);
    await status.press("Home");
    if (theme === "dark" && page.viewportSize().width === 1280) {
      await expect(preview).toHaveJSProperty("videoWidth",180);
      const started = Date.now();
      await button(modal,"播放预览").click();
      for (const width of [180,320,220]) await expect(preview).toHaveJSProperty("videoWidth",width,{timeout:9000});
      await expect(button(modal,"播放预览")).toBeVisible({timeout:9000});
      const seconds = (Date.now()-started)/1000;
      console.log("绿竖→红横[2,6)→蓝方连续预览秒数",seconds);
      expect(Math.abs(seconds-16)).toBeLessThan(1.5);
    }
    await page.keyboard.press("Escape");
    await expect(modal).toBeHidden();
    await expect(button(page,"拼接视频")).toBeFocused();
    expect(ctx.submitted).toHaveLength(0);
    expect(ctx.doc()).toEqual(before);
    await button(page,"拼接视频").click();
    await button(modal,"前移 镜头2").click();
    await trim.fill("2");
    await button(modal,"开始拼接").click();
    await expect(modal).toContainText("排队");
    await expect(modal).toContainText("拼接中");
    await expect(modal).toBeHidden();
    await expect(page.getByRole("status").filter({hasText:"拼接成功"})).toBeVisible();
    await expect(page.getByRole("heading",{name:"拼接视频",exact:true})).toBeInViewport({ratio:1});
    const result = page.getByLabel("拼接视频 · 00:16",{exact:true});
    await expect(result).toHaveJSProperty("videoHeight",320);
    await expect(result).toBeInViewport({ratio:1});
    await expect(button(page,"调整节点大小")).toBeInViewport({ratio:1});
    await expect(page.getByRole("textbox",{name:"创作提示词"})).toHaveValue("");
    expect(ctx.submitted).toHaveLength(1);
    const after = JSON.parse(history.reload.response.body.data.text);
    expect(ctx.doc().nodes).toEqual(after.nodes);
    expect(ctx.doc().edges).toEqual(before.edges);
    expect(ctx.errors).toEqual([]);
    console.log(page.viewportSize(),theme,"完成");
  } finally {
    if (ctx.errors.length) console.error(ctx.errors);
    await page.screenshot({path:join(out,"last.png")});
    await page.close();
  }
}

async function branch(page, baseUrl, mode) {
  const ctx = await openSplice(page,baseUrl,"dark",mode);
  const before = ctx.doc();
  try {
    if (mode === "history") {
      await button(page,"素材库").click();
      const lib = page.getByRole("dialog",{name:"素材库",exact:true});
      for (const name of ["生成历史","视频","合成"]) await button(lib,name).click();
      await expect(lib.getByLabel("来源：合成")).toHaveCount(1);
      await button(lib,"查看 拼接视频").click();
      const detail = page.getByRole("dialog",{name:"生成详情"});
      await expect(detail).toContainText("1080 × 1920");
      await expect(detail).not.toContainText(/模型|提示词|剪辑器/);
      await expect(button(detail,"定位到画布")).toBeVisible();
      await expect(detail.locator("video")).toHaveJSProperty("duration",16);
      await detail.locator("video").evaluate(v => v.play());
      await expect(detail.locator("video")).toHaveJSProperty("paused",false);
      const download = page.waitForEvent("download");
      await detail.getByRole("link",{name:"下载"}).click();
      expect(readFileSync(await (await download).path()).equals(videos.joined)).toBe(true);
      await page.screenshot({path:join(out,"detail.png")});
      await button(detail,"添加到画布").click();
      await button(page,"确认添加").click();
      await expect(lib).toBeHidden();
      await expect(page.getByRole("heading",{name:"拼接视频 2"})).toBeVisible();
      expect(ctx.doc().nodes).toEqual(JSON.parse(history.restored.response.body.data.text).nodes);
      expect(ctx.actions.filter(n=>n==="confirm")).toHaveLength(1);
      expect(ctx.errors).toEqual([]);
      console.log("历史",ctx.actions);
      return;
    }
    const modal = await selectThree(page);
    await button(modal,"前移 镜头2").click();
    await modal.getByRole("spinbutton",{name:/起点/}).fill("2");
    if (mode === "mute") {
      await modal.getByRole("button",{name:/画幅/}).click();
      await page.getByRole("option",{name:"1:1",exact:true}).click();
      await modal.getByText("保留原声",{exact:true}).click();
    }
    await button(modal,"开始拼接").click();
    if (mode === "replay") {
      await expect(modal.getByRole("alert")).toContainText("暂时无法确认拼接结果");
      await expect(button(modal,"开始拼接")).toBeDisabled();
      await page.reload();
      await button(page,"重试拼接").click();
      await expect(page.getByText("拼接成功",{exact:true})).toBeVisible();
      expect(ctx.submitted).toHaveLength(2);
    } else if (["cancel","lateCancel"].includes(mode)) {
      await expect(modal).toContainText("拼接中");
      await button(modal,"取消拼接").click();
      await expect(page.getByText(mode === "cancel" ? "拼接已取消" : "拼接成功",{exact:true})).toBeVisible();
      expect(ctx.actions.at(-1)).toBe(mode);
    } else if (mode === "mute") {
      await expect(modal).toContainText("排队中");
      await button(modal,"关闭窗口").click();
      await expect(button(page,"取消拼接")).toBeVisible();
    } else {
      await expect(modal.getByRole("alert")).toContainText(mode === "revoked" ? "无项目访问权限" : "无法解码片段");
      await expect(button(modal,"开始拼接")).toBeEnabled();
      if (mode === "fail") {
        await button(modal,"开始拼接").click();
        await expect(modal).toContainText("排队中");
        expect(ctx.submitted[1].key).not.toEqual(ctx.submitted[0].key);
      }
    }
    if (!["replay","lateCancel"].includes(mode)) expect(ctx.doc()).toEqual(before);
    expect(ctx.errors).toEqual([]);
    console.log(mode,"完成",ctx.actions);
  } finally {
    if (ctx.errors.length) console.error(ctx.errors);
    await page.screenshot({path:join(out,mode+".png")});
    await page.close();
  }
}

// Chromium 的下载请求可能绕过 page.route，仍由同一个隔离本机服务返回该原件。
export async function startSpliceServer() {
  const app = await startStaticServer();
  const [serve] = app.server.listeners("request");
  const raw = "/api/asset-library/assets/" + history.detail.response.body.data.id + "/raw";
  app.server.off("request",serve);
  app.server.on("request",(req,res) => {
    if (req.url !== raw || req.method !== "GET") return serve(req,res);
    res.writeHead(200,{"Content-Type":"video/mp4"});
    res.end(videos.joined);
  });
  return app;
}

async function selectionFromPrompt(page, baseUrl) {
  const square = clip("blue","220x220",25,null,16);
  const {errors,doc} = await openFourNodes(page,baseUrl,"dark",true,{
    init(snapshot,doc) {
      Object.assign(snapshot,history.restored.response.body.data);
      const view = doc();
      view.viewport = {x:0,y:0,zoom:1};
      view.nodes.forEach((node,i)=>{ node.position={x:100+420*i,y:120}; });
      snapshot.text = JSON.stringify(view);
    },
    async route({route,pathname,searchParams}) {
      if (!pathname.endsWith("/files/read") || searchParams.get("path") !== "assets/canvas-media/joined") return;
      await route.fulfill({contentType:"video/mp4",body:square});
      return true;
    },
  });
  const heading = i => page.getByRole("heading",{name:doc().nodes[i].data.label,exact:true});
  const prompt = page.getByRole("textbox",{name:"创作提示词"});
  const toolbar = page.getByRole("toolbar",{name:"多选操作"});
  try {
    await heading(0).click();
    await prompt.fill("续写直接导出成片");
    await expect(prompt).toBeFocused();
    await prompt.press("Control+a");
    await expect(prompt).toBeFocused();
    await page.keyboard.press("Delete");
    await expect(prompt).toHaveValue("");
    await prompt.fill("续写直接导出成片");
    await prompt.press("Shift+ArrowLeft");
    await expect(prompt).toBeFocused();
    await expect(prompt).toHaveJSProperty("selectionStart","续写直接导出成".length);
    await expect(button(page,"重新生成")).toBeDisabled();
    await prompt.press("Control+Enter");
    await expect(prompt).toBeFocused();
    await prompt.fill("续写直接导出成片");
    await expect.poll(()=>doc().nodes[0].data.prompt).toBe("续写直接导出成片");
    for (const modifier of ["Control","Meta","Shift"]) {
      await prompt.focus();
      await heading(1).click({position:{x:5,y:5},modifiers:[modifier]});
      await expect(toolbar).toBeInViewport({ratio:1});
      await expect(prompt).toHaveCount(0);
      await heading(1).click({modifiers:[modifier]});
      await expect(toolbar).toBeHidden();
      await expect(prompt).toHaveValue("续写直接导出成片");
      // 右卡与左卡提示词浮层相交，按住修饰键仍应能点到视频并保持暂停。
      await prompt.focus();
      await page.keyboard.down(modifier);
      const visible = () => prompt.evaluate(el=>el.checkVisibility({checkOpacity:true}));
      expect(await visible()).toBe(true);
      await page.mouse.move(645,200);
      await expect(prompt).toBeFocused();
      expect(await visible(),"指向视频时提示词面板让出视野").toBe(false);
      await page.keyboard.up(modifier);
      await expect(prompt).toBeFocused();
      expect(await visible()).toBe(true);
      await page.keyboard.down(modifier);
      await page.mouse.click(648,201);
      await page.keyboard.up(modifier);
      await expect(toolbar).toBeInViewport({ratio:1});
      await page.keyboard.down(modifier);
      await page.mouse.click(220,200);
      await page.keyboard.up(modifier);
      await expect(prompt).toHaveValue("");
      await heading(0).click();
      await expect(prompt).toHaveValue("续写直接导出成片");
      expect(await page.locator("video").evaluateAll(list=>list.every(v=>v.paused))).toBe(true);
    }
    await heading(1).click({modifiers:["Control"]});
    await heading(0).click();
    await expect(toolbar).toBeVisible();
    const point = await heading(0).boundingBox();
    await page.mouse.move(point.x+8,point.y+6);
    await page.mouse.down();
    await page.mouse.move(point.x+68,point.y+38,{steps:8});
    await page.mouse.up();
    const positions = () => doc().nodes.map(node=>node.position);
    await expect.poll(positions).toEqual([{x:160,y:152},{x:580,y:152}]);
    await page.keyboard.press("Control+z");
    await expect.poll(positions).toEqual([{x:100,y:120},{x:520,y:120}]);
    await expect(toolbar).toBeVisible();
    await page.mouse.click(220,200);
    await expect(prompt).toHaveValue("续写直接导出成片");
    await expect(toolbar).toBeHidden();
    expect(doc().nodes).toHaveLength(2);
    expect(errors).toEqual([]);
  } finally {
    await page.screenshot({path:join(out,"selection.png")});
    await page.close();
  }
}

async function main() {
  mkdirSync(out,{recursive:true});
  const {server,baseUrl} = await startSpliceServer();
  const browser = await launchBrowser();
  try {
    await selectionFromPrompt(await browser.newPage(pageOptions(1280,720,"dark")),baseUrl);
    console.log("提示词编辑、多选切换与播放隔离通过");
    if (process.argv[3] === "selection") return;
    for (const mode of ["history","replay","cancel","lateCancel","fail","revoked","mute"]) {
      await branch(await browser.newPage(pageOptions(1280,720,"dark")),baseUrl,mode);
    }
    for(const theme of ["dark","light"]) for(const [w,h] of [[1280,720],[1600,960],[2560,1440]]) {
      await run(await browser.newPage(pageOptions(w,h,theme)),baseUrl,theme);
      if (process.argv[3] === "single") return;
    }
  } finally {
    await browser.close();
    server.close();
  }
}
if (process.argv[1] && pathToFileURL(process.argv[1]).href === import.meta.url) await main();
