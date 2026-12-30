import { pathToFileURL } from "node:url";
import { existsSync, mkdirSync, readFileSync } from "node:fs";
import { parseArgs } from "node:util";
import path from "node:path";
import { expect } from "@playwright/test";
import { launchBrowser, pageOptions } from "./design-fidelity/capture.mjs";
import { startStaticServer } from "./uiSmoke.mjs";
import { openFourNodes } from "./fourNodesSmoke.mjs";

const sample = name => JSON.parse(readFileSync("docs/api/122/" + name + ".json", "utf8"));
const writing = sample("writing");
const media = sample("media");
const history = sample("history");
const clip = {providerId:"studio", modelId:"clip",label:"受控视频", type:"video", mode:["singleImage"],
  supportedRatios:["16:9","1:1"], durationResolutionMap:[{ duration:[6,10],resolution:[] }]};
const models = [clip,{...clip,label:"纯文字",modelId:"textOnly",mode:["text"]},
  {...clip,label:"工作流",modelId:"custom",protocol:"comfyui",workflowVersionId:"model-5",workflowVersionNumber:5,
    customParameters:[{type:"string",name:"style",label:"风格",required:true},{type:"integer",name:"width",label:"宽度",min:1}]}];
let out;
const heading = (page, name) => page.getByRole("heading", {name,exact:true});
const button = (page, name) => page.getByRole("button", {name,exact:true});
const shot = (page, theme, name) => page.screenshot({
  path:path.join(out, [page.viewportSize().width,theme,name].join("-") + ".png"),
});

export async function openCreation(page, baseUrl, theme, scenario) {
  const refresh = scenario.endsWith("Refresh");
  const shared = scenario === "shared" || refresh;
  let body = structuredClone(writing.readBody.response.body.data);
  const writes = [], suggestions = [], submits = [], lookups = [];
  let outcome = "recover";
  const saving = Promise.withResolvers();
  if (scenario === "bound") body.text = "";
  const fixture = {
    endpoints:{"/api/ai/media/models":models},
    init(snapshot, doc) {
      const scene = doc();
      if (scenario.startsWith("draft")) {
        scene.nodes[0].id = "empty";
        delete scene.nodes[0].data.textPath;
      }
      if (shared) scene.nodes[3].data.generation = {owner:13,key:"private"};
      scene.nodes[0].position = { x: 132, y: 135 };
      scene.nodes[1].position = { x: 525, y: 135 };
      scene.nodes[3].position = { x: 865, y: 135 };
      scene.nodes[2].position = { x: 650, y: 490 };
      snapshot.text = JSON.stringify(scene);
    },
    async route({ req, route, pathname, searchParams, replay, ok, doc, snapshot }) {
      if (pathname.endsWith("/files/read") && ["assets/story/content.md","assets/empty/content.md"].includes(searchParams.get("path"))) {
        return route.fulfill({body:body.text}).then(()=>true);
      }
      if (scenario === "race" && pathname.endsWith("/files/write") && searchParams.get("expectedRevision") !== snapshot.revision) {
        await replay(sample("canvas").stale);
        return true;
      }
      if (scenario === "race" && outcome === "complete" && searchParams.has("snapshot") && pathname.endsWith("/files/read")) {
        await new Promise(resolve=>setTimeout(resolve,150));
        await ok(snapshot);
        return true;
      }
      if (scenario === "history") {
        const item = media.history.response.body.data;
        if (pathname === "/api/asset-library/generation-history") {
          await ok({items:[item],page:0,total:1,size:36});
          return true;
        }
        if (pathname === media.history.request.url) { await replay(media.history); return true; }
        if (pathname === "/api/asset-library/assets/art-1/raw") {
          await route.fulfill({contentType:"video/mp4",body:readFileSync("apps/web/prototype/media/clip2.mp4")});
          return true;
        }
        if (pathname === "/api/asset-library/assets/art-1/references/0/0") {
          expect(searchParams.get("version")).toBe("1");
          await route.fulfill({contentType:"image/jpeg",body:readFileSync("apps/web/prototype/media/scene1.jpg")});
          return true;
        }
        if (pathname === history.prepare.request.url) {
          expect(req.postDataJSON()).toEqual({...history.prepare.request.body,expectedRevision:"9",
            idempotencyKey:expect.stringMatching(/^[a-f0-9-]{36}$/),sources:[{id:item.id,version:item.version}]});
          await ok({...history.prepare.response.body.data,names:[item.displayName]});
          return true;
        }
        if (pathname === history.confirm.request.url) {
          expect(req.postDataJSON()).toEqual(history.confirm.request.body);
          const scene = doc();
          const {assetId,...value} = media.complete.response.body.data.resultAssets[0];
          scene.nodes.push({...scene.nodes[3],id:"copy",position:{x:180,y:386},
            data:{label:"镜头1 副本",prompt:"",mentions:[],parameters:{},outputs:{video:{dataType:"VIDEO",value}}}});
          snapshot.text=JSON.stringify(scene);
          snapshot.revision="10";
          await ok({...history.confirm.response.body.data,revision:"10"});
          return true;
        }
      }
      if (pathname === media.preview.request.url) {
        const data = req.postDataJSON();
        expect(req.method()).toBe("POST");
        expect(data).toEqual({...media.preview.request.body, modelId:doc().nodes[3].data.modelId,
          ...doc().nodes[3].data.parameters, canvasInput:{...media.preview.request.body.canvasInput,revision:snapshot.revision}});
        if(scenario==="retryChanged" && submits.length) {
          const changed = structuredClone(media.preview);
          changed.response.body.data.fields.revision = "new-model";
          await replay(changed);
        } else await replay(data.modelId === "textOnly" ? media.incompatible : media.preview);
        return true;
      }
      if (pathname === media.withdraw.request.url) {
        expect(req.method()).toBe("POST");
        expect(req.postDataJSON()).toEqual({...media.withdraw.request.body,
          revision:snapshot.revision,idempotencyKey:submits[0].idempotencyKey});
        const scene = doc();
        expect(scene.nodes[3].data.generation.key).toBe(submits[0].idempotencyKey);
        if (scenario==="retryOwner") {
          outcome = "running";
          await replay(media.withdrawConflict);
        } else if (scenario==="retryChanged") {
          await replay(media.withdrawDenied);
        } else {
          delete scene.nodes[3].data.generation;
          snapshot.revision = String(Number(snapshot.revision)+1);
          snapshot.text = JSON.stringify(scene);
          await ok({...media.withdraw.response.body.data,revision:snapshot.revision});
        }
        return true;
      }
      if (pathname === media.submit.request.url) {
        const data = req.postDataJSON();
        const key = data.idempotencyKey;
        expect(key).toMatch(/^[a-f0-9-]{36}$/);
        expect(req.method()).toBe("POST");
        expect(doc().nodes[3].data.generation).toEqual({owner:12,key});
        if (scenario==="retryRejected" && submits.length===1) {
          expect(data).toEqual(submits[0]);
          submits.push(data);
          await replay(sample("canvas").stale);
          return true;
        }
        expect(data).toEqual({...media.submit.request.body,idempotencyKey:key,
          canvasInput:{ ...media.submit.request.body.canvasInput,revision:snapshot.revision }});
        submits.push(data);
        if (submits.length===1 && (scenario==="recover" || scenario.startsWith("retry"))) await route.abort();
        else if (scenario==="timeout") await route.fulfill({status:408,body:"Request Timeout"});
        else await ok({...media.submit.response.body.data,idempotencyKey:key});
        return true;
      }
      if (pathname.startsWith(media.submit.request.url+"/")) {
        const key = submits.at(-1)?.idempotencyKey;
        if (pathname.endsWith("/by-key")) {
          expect(Object.fromEntries(searchParams)).toEqual({projectId:"8",idempotencyKey:key});
          if(scenario.startsWith("retry") && (submits.length===1 || scenario==="retryRejected") && outcome==="recover") {
            lookups.push("404");
            await replay(media.privateTask);
            return true;
          }
        } else if (shared) {
          const expected = new URL(media.shared.request.url,"http://localhost");
          expect(pathname).toBe(expected.pathname);
          expect(Object.fromEntries(searchParams)).toEqual(Object.fromEntries(expected.searchParams));
        } else if (pathname === media.cancel.request.url) {
          expect(req.method()).toBe("POST");
          outcome = "cancel";
        } else expect(pathname).toBe(media.complete.request.url);
        lookups.push(outcome);
        const result = shared ? (outcome==="complete" ? media.shared.response.body.data :
          {mediaType:"video",status:"running",resultFiles:[],resultAssets:[]}) :
          {...media[outcome==="running"?"recover":outcome].response.body.data,idempotencyKey:key};
        if (outcome === "complete" && doc().nodes[3].data.generation) {
          const scene = doc();
          const {assetId,...value} = result.resultAssets[0];
          if (scenario==="draftRefresh") {
            scene.nodes[0].data.textPath = "assets/empty/content.md";
            body = {source:writing.firstSave.response.body.data,text:"另一份原文"};
          }
          scene.nodes[3].data.outputs.video.value = value;
          delete scene.nodes[3].data.generation;
          snapshot.revision = String(Number(snapshot.revision)+1);
          snapshot.text = JSON.stringify(scene);
        }
        await ok(result);
        return true;
      }
      if (!pathname.startsWith("/api/workspaces/text/")) return false;
      const data = req.postDataJSON();
      expect(req.method()).toBe("POST");
      if (scenario.startsWith("draft") || scenario === "bound" || refresh) {
        const fresh = scenario.startsWith("draft");
        if (pathname === writing.readBody.request.url) {
          expect(data.nodeId).toBe(body.source.nodeId);
          await ok(body);
        } else if (pathname === writing.suggest.request.url) {
          expect(data).toEqual((fresh ? writing.draft : writing.full).request.body);
          suggestions.push(data);
          if (refresh) await saving.promise;
          await replay(fresh ? writing.draft : writing.full);
        } else {
          expect(pathname).toBe(writing.firstSave.request.url);
          const {range, ...expected} = writing.accept.request.body;
          expect(data).toEqual(fresh ? writing.firstSave.request.body : {...expected,text:"月夜归海"});
          writes.push(data);
          if (scenario==="draftConflict") {
            const scene = doc();
            scene.nodes[0].data.textPath = "assets/empty/content.md";
            snapshot.text = JSON.stringify(scene);
            snapshot.revision = "10";
            body = {source:writing.firstSave.response.body.data,text:"另一份原文"};
            await replay(writing.stale);
            return true;
          }
          if (fresh) {
            const scene = doc();
            scene.nodes[0].data.textPath = "assets/empty/content.md";
            snapshot.text = JSON.stringify(scene);
            snapshot.revision = "10";
          }
          body = {source:(fresh ? writing.firstSave : writing.accept).response.body.data,text:data.text};
          await ok(body.source);
        }
        return true;
      }
      if (pathname === writing.readBody.request.url) {
        expect(data).toMatchObject({ kind:"canvasText", canvas:{projectId:8,path:"book.json",fileId:"canvas-id"}, nodeId:"story" });
        await ok(body);
      } else if (pathname === writing.suggest.request.url) {
        suggestions.push(data);
        const entry = data.source.range ? writing.suggest : writing.full;
        expect(data).toEqual(entry.request.body);
        await replay(entry);
      } else {
        expect(pathname).toBe(writing.accept.request.url);
        const {range,...full} = writing.accept.request.body;
        const chosen = suggestions.at(-1).source.range;
        expect(data).toEqual(chosen ? writing.accept.request.body : {...full,text:writing.full.response.body.data.text});
        writes.push(data);
        body = structuredClone(writing.after.response.body.data);
        if (!chosen) body.text = data.text;
        if (scenario === "stale") await saving.promise;
        if (scenario === "saveLost") await route.abort();
        else await replay(scenario === "stale" ? writing.stale : writing.accept);
      }
      return true;
    },
  };
  return {...await openFourNodes(page,baseUrl,theme,true,fixture), writes, suggestions, submits, lookups,
    finishSave:saving.resolve, settle:value=>{outcome=value;}};
}

const selectedText = page => page.evaluate(() => window.getSelection().toString());

async function selectNight(page) {
  const {left,right,y} = await page.getByText("海🌙夜归",{exact:true}).evaluate(el => {
    const range = document.createRange();
    range.setStart(el.firstChild,1);
    range.setEnd(el.firstChild,4);
    const box = range.getBoundingClientRect();
    return {left:box.left,right:box.right,y:box.top+box.height/2};
  });
  await page.mouse.move(left+1,y);
  await page.mouse.down();
  await page.mouse.move(right-1,y,{steps:8});
  await page.mouse.up();
  expect(await selectedText(page)).toBe("🌙夜");
}

async function writingSwitchCheck(page, baseUrl, theme) {
  const file = { ...sample("canvas").save.response.body.data, type: "file" };
  const next = { ...file, id: "second", name: "next.json", path: "next.json" };
  const pending = [Promise.withResolvers(), Promise.withResolvers()];
  let attempts = 0, requests = 0;
  const { errors, calls } = await openFourNodes(page, baseUrl, theme, true, {
    endpoints: { "/api/workspaces/files/list": { entries: [file, next], empty: false } },
    async route({ req, pathname, searchParams, route, snapshot, replay, ok }) {
      if (pathname.endsWith("/files/read") && searchParams.get("path") === next.path) {
        if (!searchParams.has("snapshot")) await route.fulfill({ body: snapshot.text });
        else if (!attempts++) await route.fulfill({ status: 403, json: { code: 403, message: "无项目访问权限" } });
        else await ok({ ...snapshot, fileId: next.id });
      } else if (pathname === writing.readBody.request.url) {
        const { source, text } = writing.readBody.response.body.data;
        await ok({ source: { ...source, canvas: req.postDataJSON().canvas }, text });
      } else if (pathname === writing.suggest.request.url) {
        await pending[requests++].promise;
        await replay(writing.full);
      } else return false;
      return true;
    },
  });
  const change = async () => {
    await button(page, "切换画布").click();
    await page.getByRole("menuitem", { name: "next" }).click();
  };
  const proposal = page.getByRole("dialog", { name: "修改建议" });
  await heading(page, "剧本").click();
  await button(page, "写作").click();
  await expect.poll(() => requests).toBe(1);
  await change();
  await expect(page.getByRole("alert")).toBeVisible();
  await expect(page.getByText("写作中…")).toBeVisible();
  pending[0].resolve();
  await expect(proposal).toContainText("月夜归海");
  await button(page, "放弃").click();
  await button(page, "关闭").click();
  await button(page, "写作").click();
  await expect.poll(() => requests).toBe(2);
  const aborted = page.waitForEvent("requestfailed", req => req.url().endsWith(writing.suggest.request.url));
  await change();
  await expect(button(page, "切换画布")).toContainText("next");
  await aborted;
  pending[1].resolve();
  await heading(page, "剧本").click();
  await expect(button(page, "写作")).toBeEnabled();
  await expect(proposal).toHaveCount(0);
  expect(calls).not.toContain(writing.accept.request.url);
  expect(errors).toEqual([]);
}

async function writingCheck(page, baseUrl, theme, scenario) {
  const { errors, writes, suggestions, finishSave, settle } = await openCreation(page,baseUrl,theme,scenario);
  try {
    const write = button(page,"写作");
    await heading(page,"剧本").click();
    if (scenario.endsWith("Refresh")) {
      await expect(page.getByText("其他成员正在生成")).toBeVisible();
      await write.click();
      await expect.poll(() => suggestions.length).toBe(1);
      settle("complete");
      await expect(page.getByText("其他成员正在生成")).toHaveCount(0);
      if (scenario==="draftRefresh") await expect(page.getByText("另一份原文",{exact:true})).toBeVisible();
      finishSave();
      const proposal = page.getByRole("dialog",{name:"修改建议"});
      await expect(proposal).toContainText(scenario==="draftRefresh" ? "海上升起月亮。" : "月夜归海");
      await expect(proposal.getByRole("alert")).toContainText("冲突");
      await expect(button(page,"接受")).toBeDisabled();
      await button(page,"放弃").click();
      expect(writes).toHaveLength(0);
      expect(errors).toEqual([]);
      return;
    }
    if (scenario === "draftConflict") {
      await write.click();
      const proposal = page.getByRole("dialog",{name:"修改建议"});
      await expect(proposal).toContainText("海上升起月亮。");
      await expect(proposal.getByRole("alert")).toContainText("冲突");
      await expect(button(page,"接受")).toBeDisabled();
      await proposal.getByText("对照原文和最新正文").click();
      await expect(proposal.getByRole("heading",{name:"原文",exact:true})).toBeVisible();
      await expect(proposal.getByRole("heading",{name:"最新正文",exact:true})).toBeVisible();
      await expect(proposal).toContainText("暂无原文");
      await expect(proposal).toContainText("另一份原文");
      await shot(page,theme,"draft-conflict");
      await button(page,"放弃").click();
      await expect(proposal).toHaveCount(0);
      expect(writes).toHaveLength(1);
      expect(errors).toEqual([]);
      return;
    }
    if (scenario === "draft" || scenario === "bound") {
      await write.click();
      await expect(page.getByText(scenario === "draft" ? "海上升起月亮。" : "月夜归海",{exact:true})).toBeVisible();
      await expect(page.getByRole("dialog",{name:"修改建议"})).toHaveCount(0);
      expect(writes.length).toBe(1);
      expect(errors).toEqual([]);
      return;
    }
    await expect(write).toBeEnabled();
    await selectNight(page);
    await shot(page,theme,"selection");
    await expect(write).toBeEnabled();
    await write.click();
    const proposal = page.getByRole("dialog",{name:"修改建议"});
    await expect(proposal).toContainText("海月夜归");
    await shot(page,theme,"proposal");
    if (scenario === "saveLost") {
      await button(page,"接受").click();
      await expect(proposal).toHaveCount(0);
      await expect(page.getByText("海月夜归",{exact:true})).toBeVisible();
      expect(writes).toHaveLength(1);
      expect(errors).toEqual([]);
      return;
    }
    await button(page,"放弃").click();
    expect(writes).toHaveLength(0);
    await expect(proposal).toHaveCount(0);
    expect(await selectedText(page)).toBe("");
    await shot(page,theme,"dismissed");
    if (scenario==="full") {
      await write.click();
      await expect(proposal).toContainText("月夜归海");
      await button(page,"接受").click();
      await expect(proposal).toHaveCount(0);
      expect(writes).toHaveLength(1);
      await expect(page.getByText("月夜归海",{exact:true})).toBeVisible();
      expect(errors).toEqual([]);
      return;
    }
    for (const close of ["关闭窗口","Escape"]) {
      await selectNight(page);
      await write.click();
      await expect(proposal).toContainText("海月夜归");
      if (close === "Escape") await page.keyboard.press(close);
      else await button(page,close).click();
      await expect(proposal).toHaveCount(0);
      expect(await selectedText(page)).toBe("");
      await write.click();
      await expect(proposal).toContainText("月夜归海");
      await button(page,"放弃").click();
      expect(writes).toHaveLength(0);
    }
    await selectNight(page);
    await page.getByText("海🌙夜归",{exact:true}).click();
    // 另一张卡上的原生选区不属于正文，处理写作时不能清掉。
    const otherCard = heading(page,"海");
    const selectionInCard = () => otherCard.evaluate(el => {
      const selection = window.getSelection();
      return el.contains(selection.anchorNode) && selection.getRangeAt(0).toString();
    });
    await otherCard.evaluate(el => window.getSelection().selectAllChildren(el));
    expect(await selectionInCard()).toBe("海");
    await write.click();
    await expect(proposal).toContainText("月夜归海");
    await button(page,"放弃").click();
    expect(await selectionInCard()).toBe("海");
    await selectNight(page);
    await heading(page,"海").click();
    await heading(page,"剧本").click();
    expect(await selectedText(page)).toBe("");
    await write.click();
    await expect(proposal).toContainText("月夜归海");
    await button(page,"放弃").click();
    await selectNight(page);
    await write.click();
    await button(page,"接受").click();
    expect(suggestions.map(item => item.source.range)).toEqual([
      writing.suggest.request.body.source.range,
      writing.suggest.request.body.source.range, undefined,
      writing.suggest.request.body.source.range, undefined,
      undefined, undefined, writing.suggest.request.body.source.range,
    ]);
    if (scenario === "stale") {
      await expect.poll(() => writes.length).toBe(1);
      await page.keyboard.press("Escape");
      finishSave();
      await expect(proposal.getByRole("alert")).toContainText("冲突");
      await expect(button(page,"接受")).toBeDisabled();
      await expect(proposal).toContainText("海月夜归");
      await shot(page,theme,"writing-conflict");
      await button(page,"放弃").click();
    }
    await expect(proposal).toHaveCount(0);
    await expect(page.getByText("海月夜归",{exact:true})).toBeVisible();
    expect(await selectedText(page)).toBe("");
    expect(writes).toHaveLength(1);
    expect(errors).toEqual([]);
  } finally {
    if (errors.length) console.error(errors);
  }
}

async function settingsCheck(page,baseUrl,theme,scenario) {
  const {errors,doc,calls} = await openCreation(page,baseUrl,theme,scenario);
  const panel = page.getByRole("region",{name:/提示词面板/});
  const choose = async (name,choice) => {
    await panel.getByRole("button",{name:new RegExp(name)}).click();
    await page.getByRole("option",{name:choice,exact:true}).click();
  };
  try {
    await heading(page,"镜头1").click();
    await button(page,"更多设置").click();
    const summary = page.getByText("模型输入预览",{exact:true});
    await expect(summary).toBeVisible();
    const prompt = page.getByLabel("模型收到的文字");
    await expect(prompt).toBeHidden();
    await summary.click();
    await expect(prompt).toHaveJSProperty("textContent",media.preview.response.body.data.text);
    await expect(panel.getByText("图 1 · 海 · 参考图",{exact:true})).toHaveCount(1);
    await expect(panel).toBeInViewport({ratio:1});
    await shot(page,theme,"preview");
    await choose("模型","纯文字");
    await expect(panel.getByRole("alert")).toContainText(media.incompatible.response.body.message);
    await expect(button(page,"重新生成")).toBeDisabled();
    await choose("模型","工作流");
    await button(page,"更多设置").click();
    await expect(page.getByLabel("风格",{exact:true})).toBeVisible();
    await expect(button(page,"重新生成")).toBeDisabled();
    await page.getByLabel("风格",{exact:true}).fill("写实");
    await button(page,"更多设置").click();
    await page.getByLabel("宽度",{exact:true}).fill("1024");
    await expect.poll(()=>doc().nodes[3].data.parameters).toEqual({ratio:"16:9",duration:6,other:{style:"写实",width:1024}});
    await shot(page,theme,"workflow");
    await page.reload();
    await heading(page,"镜头1").click();
    await expect(page.getByLabel("风格",{exact:true})).toHaveValue("写实");
    await button(page,"更多设置").click();
    await expect(page.getByLabel("宽度",{exact:true})).toHaveValue("1024");
    await expect(panel.getByRole("button",{name:/时长/})).toContainText("6 秒");
    expect(calls).not.toContain(media.submit.request.url);
    expect(errors).toEqual([]);
  } finally { if(errors.length) console.error(errors); }
}

async function generationCheck(page,baseUrl,theme,scenario) {
  const {errors,doc,submits,lookups,settle,calls} = await openCreation(page,baseUrl,theme,scenario);
  const generate = button(page,"重新生成");
  const select = async () => heading(page,"镜头1").click();
  const old = doc().nodes[3].data.outputs;
  try {
    await select();
    if (scenario==="shared") {
      await expect(page.getByText("其他成员正在生成")).toBeVisible();
      await expect(generate).toBeDisabled();
      await expect(button(page,"取消任务")).toHaveCount(0);
      settle("complete");
      await expect(generate).toBeEnabled();
      expect(doc().nodes[3].data.outputs.video.value.resultId).toBe("new-film");
      expect(submits).toHaveLength(0);
      expect(errors).toEqual([]);
      return;
    }
    await expect(generate).toBeEnabled();
    await generate.click();
    await expect.poll(()=>submits.length).toBe(1);
    if (scenario.startsWith("retry")) {
      const retry = button(page,"按原请求重试");
      const stored = () => page.evaluate(key => Object.entries(sessionStorage)
        .filter(([name])=>name.includes(key)).map(([,value])=>JSON.parse(value)), submits[0].idempotencyKey);
      const withdraw = button(page,"撤回未受理请求");
      if (scenario!=="retry" && scenario!=="retryRejected") {
        if(scenario==="retryOwner") await page.evaluate(key => {
          const item = Object.keys(sessionStorage).find(name=>name.includes(key));
          sessionStorage.setItem(item.replace("[12,","[13,"),sessionStorage.getItem(item));
          sessionStorage.removeItem(item);
        },submits[0].idempotencyKey);
        await page.reload();
        await select();
        if (scenario==="retryRevision") {
          await page.getByRole("textbox",{name:"创作提示词"}).fill("新提示");
          await expect.poll(()=>doc().nodes[3].data.prompt).toBe("新提示");
        }
        const reason = {retryChanged:"原请求不一致",retryRevision:"画布版本已变化",retryOwner:"本标签页没有原请求"}[scenario];
        if (reason) {
          await expect(page.getByRole("alert")).toContainText(reason,{timeout:10000});
          await expect(retry).toHaveCount(0);
          await expect(generate).toBeDisabled();
          expect(submits).toHaveLength(1);
          expect(doc().nodes[3].data.outputs).toEqual(old);
          await withdraw.click();
          if (scenario==="retryRevision") {
            await expect(generate).toBeEnabled();
            expect(doc().nodes[3].data.prompt).toBe("新提示");
            expect(doc().nodes[3].data.generation).toBeUndefined();
          } else if (scenario==="retryOwner") {
            await expect(page.getByText(/生成中 60%/)).toBeVisible();
            await expect(generate).toBeDisabled();
          } else {
            await expect(page.getByRole("alert")).toContainText(media.withdrawDenied.response.body.message);
            await expect(generate).toBeDisabled();
          }
          expect(submits).toHaveLength(1);
          expect(errors).toEqual([]);
          return;
        }
      }
      await expect(retry).toBeEnabled({timeout:10000});
      await expect(generate).toBeDisabled();
      expect(submits).toHaveLength(1);
      expect(await stored()).toEqual([{revision:submits[0].canvasInput.revision,digest:expect.stringMatching(/^[a-f0-9]{64}$/)}]);
      await expect(withdraw).toHaveCount(0);
      if (scenario==="retryRejected") {
        await page.getByRole("textbox",{name:"创作提示词"}).fill("新提示");
        await expect.poll(()=>doc().nodes[3].data.prompt).toBe("新提示");
      }
      const queries = lookups.length;
      if (scenario==="retryFound") settle("complete");
      await retry.click();
      await expect.poll(()=>lookups.length).toBeGreaterThan(queries);
      if (scenario==="retryFound") {
        await expect(generate).toBeEnabled();
        expect(submits).toHaveLength(1);
        expect(await stored()).toEqual([]);
        expect(errors).toEqual([]);
        return;
      }
      await expect.poll(()=>submits.length).toBe(2);
      expect(submits[1]).toEqual(submits[0]);
      if (scenario==="retryRejected") {
        await expect(withdraw).toBeEnabled({timeout:10000});
        await expect(retry).toHaveCount(0);
        await expect(generate).toBeDisabled();
        await shot(page,theme,"withdraw");
        await withdraw.click();
        await expect(generate).toBeEnabled();
        expect(doc().nodes[3].data.generation).toBeUndefined();
        expect(doc().nodes[3].data.prompt).toBe("新提示");
        expect(doc().nodes[3].data.outputs).toEqual(old);
        expect(await stored()).toEqual([]);
        expect(submits).toHaveLength(2);
        expect(errors).toEqual([]);
        return;
      }
      await expect(page.getByText(/生成中 60%/)).toBeVisible();
      expect(errors).toEqual([]);
      return;
    }
    await expect(page.getByText(/生成中 60%/)).toBeVisible();
    expect(doc().nodes[3].data.outputs).toEqual(old);
    if (scenario==="timeout") {
      await expect(generate).toBeDisabled();
      expect(doc().nodes[3].data.generation.key).toBe(submits[0].idempotencyKey);
      settle("complete");
      await expect(generate).toBeEnabled();
      expect(submits).toHaveLength(1);
      expect(errors).toEqual([]);
      return;
    }
    await shot(page,theme,"generating");
    await page.reload();
    await select();
    await expect(page.getByText(/生成中 60%/)).toBeVisible();
    if (scenario === "race") {
      const input = page.getByRole("textbox",{name:"创作提示词"});
      settle("complete");
      await page.waitForResponse(response => response.url().includes("/tasks/by-key"));
      await input.fill("交付时保留的新提示");
      await expect.poll(()=>doc().nodes[3].data.prompt).toBe("交付时保留的新提示");
      await expect(generate).toBeEnabled();
      expect(doc().nodes[3].data.outputs.video.value.resultId).toBe("new-film");
      expect(submits.length).toBe(1);
      expect(errors).toEqual([]);
      return;
    }
    if (scenario === "cancel") await button(page,"取消任务").click();
    else settle("fail");
    const message = scenario === "cancel" ? "生成已取消" : media.fail.response.body.data.errorMessage;
    await expect(page.getByText(message,{exact:true})).toBeVisible();
    await page.reload();
    await select();
    await expect(page.getByText(message,{exact:true})).toBeVisible();
    await expect(generate).toBeEnabled();
    const count = lookups.length;
    await expect.poll(()=>doc().nodes[3].data.outputs).toEqual(old);
    await shot(page,theme,"terminal");
    expect(submits.length).toBe(1);
    expect(lookups.length).toBe(count);
    settle("recover");
    await generate.click();
    await expect.poll(()=>submits.length).toBe(2);
    expect(submits[1].idempotencyKey).not.toBe(submits[0].idempotencyKey);
    await expect(page.getByText(/生成中 60%/)).toBeVisible();
    const input = page.getByRole("textbox",{name:"创作提示词"});
    await input.fill("下次生成使用新提示");
    await expect.poll(()=>doc().nodes[3].data.prompt).toBe("下次生成使用新提示");
    const writes = calls.filter(x=>x.endsWith("/files/write")).length;
    settle("complete");
    await expect.poll(()=>doc().nodes[3].data.outputs.video.value.resultId).toBe("new-film");
    await expect(generate).toBeEnabled();
    await expect(input).toHaveValue("下次生成使用新提示");
    expect(calls.filter(x=>x.endsWith("/files/write"))).toHaveLength(writes);
    expect(submits.length).toBe(2);
    expect(errors).toEqual([]);
  } finally { if(errors.length) console.error(errors); }
}

async function branchCheck(page,baseUrl,theme,scenario) {
  const {doc,errors,submits} = await openCreation(page,baseUrl,theme,scenario);
  const original = doc().nodes[1];
  for (const [command,type] of [["创作图片","imageNode"],["生成视频","videoNode"]]) {
    if (type === "videoNode") await button(page,"适应画布").click();
    await heading(page,"海").click();
    await button(page,command).click();
    await expect(page.getByRole("textbox",{name:"创作提示词"})).toHaveValue("@海");
    await expect.poll(()=>doc().nodes.at(-1).type).toBe(type);
    const target = doc().nodes.at(-1);
    expect(target.data.mentions).toEqual([{sourceId:"img",start:0,end:2}]);
    expect(doc().edges.at(-1)).toMatchObject({source:"img",target:target.id});
    for (const n of doc().nodes.slice(0,-1)) {
      const p = n.position,q = target.position;
      expect(p.x+n.width<=q.x || q.x+target.width<=p.x || p.y+n.height<=q.y || q.y+target.height<=p.y).toBe(true);
    }
    expect(doc().nodes[1]).toEqual(original);
    await shot(page,theme,"branch-"+type);
    await page.getByRole("textbox",{name:"创作提示词"}).press("Escape");
  }
  expect(submits.length).toBe(0);
  expect(errors).toEqual([]);
}

async function historyCheck(page,baseUrl,theme,scenario) {
  const {errors,submits,doc}=await openCreation(page,baseUrl,theme,scenario);
  try {
    await button(page,"素材库").click();
    await button(page,"查看 镜头1").click();
    const detail = page.getByRole("dialog",{name:"生成详情"});
    await expect(detail.getByLabel("提示词原文")).toHaveJSProperty("textContent",media.history.response.body.data.originalPrompt);
    await detail.getByLabel("直接参考").getByText("海",{exact:true}).click();
    await expect(detail.getByText("参考图 · 图 1",{exact:true})).toBeVisible();
    await expect(detail.getByText(/提及 2 次/)).toBeVisible();
    await shot(page,theme,"snapshot");
    await detail.getByRole("button",{name:"添加到画布",exact:true}).click();
    await expect(detail).toHaveCount(0);
    await expect(heading(page,"镜头1 副本")).toBeVisible();
    expect(doc().nodes.filter(node => node.id === "copy")).toHaveLength(1);
    expect(doc().nodes[3].data.outputs.video.value.resultId).toBe("film1");
    expect(doc().nodes.at(-1).data.outputs.video.value.resultId).toBe("new-film");
    expect(submits.length).toBe(0);
    expect(errors).toEqual([]);
  } finally { if(errors.length) console.error(errors); }
}

async function promptPositionCheck(page, baseUrl, theme) {
  const {errors} = await openFourNodes(page,baseUrl,theme,true,{
    init(snapshot, doc) {
      snapshot.text = JSON.stringify({...doc(),nodes:[],edges:[]});
    },
  });
  await button(page,"添加文本节点").click();
  const prompt = page.getByRole("textbox",{name:"创作提示词"});
  await prompt.click();
  await shot(page,theme,"prompt-position");
  const position = await prompt.boundingBox();
  await prompt.press("a");
  const alert = page.getByRole("alert");
  await expect(alert).toContainText("请先选择可用模型");
  await expect(alert).toBeInViewport({ratio:1});
  await shot(page,theme,"prompt-position-first");
  expect(await prompt.boundingBox()).toEqual(position);
  await prompt.press("Backspace");
  await expect(alert).toHaveCount(0);
  await shot(page,theme,"prompt-position-cleared");
  expect(await prompt.boundingBox()).toEqual(position);
  await expect(prompt).toBeFocused();
  expect(errors).toEqual([]);
}

async function editFocusCheck(page, baseUrl, theme) {
  let source;
  let text = "";
  const {errors,calls} = await openFourNodes(page,baseUrl,theme,true,{
    init(snapshot, doc) {
      snapshot.text = JSON.stringify({...doc(),nodes:[],edges:[]});
    },
    async route({req, route, pathname, searchParams, ok, snapshot, doc}) {
      if (pathname === writing.firstSave.request.url) {
        const data = req.postDataJSON();
        const scene = doc();
        expect(data.nodeId).toBe(scene.nodes[0].id);
        if (!source) {
          scene.nodes[0].data.textPath = "assets/"+data.nodeId+"/content.md";
          snapshot.text = JSON.stringify(scene);
          snapshot.revision = String(Number(snapshot.revision)+1);
          source = {...writing.firstSave.response.body.data,nodeId:data.nodeId,canvas:{...data.canvas,revision:snapshot.revision}};
        } else source = {...source,revision:String(Number(source.revision)+1)};
        text = data.text;
        await ok(source);
        return true;
      }
      if (source && pathname === writing.readBody.request.url) {
        await ok({source,text});
        return true;
      }
      if (source && pathname.endsWith("/files/read") && searchParams.get("path") === "assets/"+source.nodeId+"/content.md") {
        await route.fulfill({body:text});
        return true;
      }
    },
  });
  const edit = button(page.getByRole("article"),"编辑正文");
  const body = page.getByRole("textbox",{name:"编辑文本内容"});
  await page.mouse.dblclick(340,340);
  await page.getByRole("menuitem",{name:"文本",exact:true}).click();
  const prompt = page.getByRole("textbox",{name:"创作提示词"});
  const write = button(page,"写作");
  await expect(prompt).toBeVisible();
  await expect(write).toBeDisabled();
  await expect(page.getByRole("alert")).toHaveCount(0);
  await shot(page,theme,"empty-text");
  await prompt.fill("写一段开场");
  await expect(write).toBeDisabled();
  await prompt.press("Control+Enter");
  await prompt.fill("");
  await expect(page.getByRole("alert")).toHaveCount(0);
  expect(await page.evaluate(() => window.getSelection()?.toString())).toBe("");
  await edit.click();
  await expect(body).toBeFocused();
  await page.keyboard.insertText("第一幕");
  await button(page,"关闭编辑器").click();
  await expect(body).toBeHidden();
  expect(text).toBe("第一幕");
  await expect(edit).toBeFocused();
  const action = button(page.getByRole("toolbar",{name:"作品操作"}),"编辑正文");
  await action.press("Enter");
  await expect(body).toHaveText("第一幕");
  await page.keyboard.press("Escape");
  await expect(action).toBeFocused();
  expect(calls).not.toContain(writing.suggest.request.url);
  expect(errors).toEqual([]);
}
const vision = sample("vision");

export async function openVision(page, baseUrl, theme, scenario) {
  let settings = { ...structuredClone(vision.settings.response.body.data), ui: { theme } };
  const saved = [];
  const suggestions = [];
  const previews = [], writes = [];
  if (scenario === "visionKey") settings.providers[0].apiKey = "";
  let upstream = scenario === "visionNewText" ? "旧梗概" : "";
  let outcome = "suggest";
  let body = structuredClone(writing.readBody.response.body.data);
  const state = await openFourNodes(page, baseUrl, theme, true, {
    init(snapshot) {
      Object.assign(snapshot, vision.reload.response.body.data);
      const scene = JSON.parse(snapshot.text);
      scene.nodes[0].position = { x: 110, y: 142 };
      scene.nodes[1].position = { x: 476, y: 142 };
      scene.nodes[2].position = { x: 840, y: 470 };
      if (["visionText","visionNewText"].includes(scenario)) {
        const upstream = structuredClone(scene.nodes[0]);
        upstream.id = "draft";
        upstream.position = {x:476,y:472};
        upstream.data = { label:"梗概", prompt:"", mentions:[], parameters:{}, textPath:"assets/draft/content.md" };
        scene.nodes.push(upstream);
        scene.nodes[0].data.prompt = "结合@梗概";
        scene.nodes[0].data.mentions = [{ sourceId:"draft", start:2, end:5 }];
        scene.edges = [...scene.edges.filter(edge => edge.target !== "story"),
          {id:"draft-story",source:"draft",target:"story"}];
      }
      if (scenario === "visionUnavailable") {
        Object.assign(scene.nodes[0].data, { modelId:"missing", prompt:"", mentions:[] });
        scene.edges = scene.edges.filter(edge => edge.target !== "story");
      }
      if (scenario === "visionWaiting") delete scene.nodes[1].data.outputs;
      if (scenario === "visionAudio") {
        scene.nodes[0].data.prompt = vision.audio.request.body.prompt;
        scene.nodes[0].data.mentions = [{ sourceId: "song", start: 2, end: 5 }];
        scene.edges = [{ id: "audio", source: "song", target: "story" }];
        scene.nodes[3].data.prompt = "";
        scene.nodes[3].data.mentions = [];
      }
      snapshot.text = JSON.stringify(scene);
    },
    async route({ req, pathname, replay, ok, snapshot, route, searchParams }) {
      if (pathname.endsWith("/files/read") && searchParams.get("path") === "assets/draft/content.md") {
        await route.fulfill({body:upstream});
      } else if (pathname === vision.settings.request.url) await ok(settings);
      else if (pathname === writing.readBody.request.url) {
        if (scenario === "visionRead" && outcome !== "ready") {
          await route.fulfill({status:403,json:{code:403,message:"无项目访问权限",data:{code:"ACCESS_DENIED"}}});
          return true;
        }
        if (scenario === "visionMoved" && req.postDataJSON().canvas.revision !== snapshot.revision) {
          await replay(writing.stale);
          return true;
        }
        const { source, text } = body;
        await ok({ source: { ...source, canvas: { ...source.canvas, revision: snapshot.revision } }, text });
      } else if (pathname === vision.preview.request.url) {
        const data = req.postDataJSON();
        previews.push(data);
        const { range } = data.source;
        if (["visionMoved","visionReplaced"].includes(scenario) && range && data.source.canvas.revision === "9") {
          if (scenario === "visionReplaced") snapshot.fileId = "replacement";
          snapshot.revision = "10";
          await replay(writing.stale);
          return true;
        }
        if (data.prompt.includes("@梗概") && !upstream.trim()) {
          await route.fulfill({status:400,json:{code:400,message:"等待输入，请先为「梗概」添加内容",
            data:{code:"WAITING_FOR_INPUT",nodeId:"story",sourceId:"draft"}}});
          return true;
        }
        const sample = vision.preview.response.body.data;
        const media = sample.media.filter(item => data.prompt.includes("@" + item.label));
        let prompt = data.prompt.replace("@梗概",upstream);
        for (const item of media) prompt = prompt.replaceAll("@" + item.label,
          (item.kind === "image" ? "图" : "视频") + item.number);
        await ok({ prompt, text: range ? body.text.slice(range.start, range.end) : body.text, media });
      } else if (pathname === writing.accept.request.url) {
        writes.push(req.postDataJSON());
        const { range, text } = writes.at(-1);
        body.text = range ? body.text.slice(0,range.start) + text + body.text.slice(range.end) : text;
        body.source = { ...body.source, canvas:writes.at(-1).canvas, revision:String(Number(body.source.revision)+1) };
        await ok(body.source);
      } else if (pathname === vision.suggest.request.url) {
        suggestions.push(req.postDataJSON());
        if (outcome === "suggest") await ok({ ...vision.suggest.response.body.data, source: suggestions.at(-1).source });
        else if (outcome === "failed") {
          await route.fulfill({status:502,json:{code:502,message:"模型未返回正文",data:{code:"MODEL_FAILED"}}});
        } else if (outcome === "stale") {
          body = structuredClone(writing.after.response.body.data);
          await replay(writing.stale);
        } else await replay(vision[outcome]);
      } else if (pathname === vision.probe.request.url) await replay(vision.probe);
      else if (pathname === vision.saveSettings.request.url) {
        expect(req.method()).toBe("PUT");
        saved.push(req.postDataJSON());
        settings = saved.at(-1).settings;
        await replay(vision.saveSettings);
      } else return false;
      return true;
    },
  });
  return { ...state, saved, previews, writes, suggestions, setUpstream: text => { upstream = text; }, respond: name => { outcome = name; } };
}

async function writingSettingsCheck(page, baseUrl, theme) {
  const { errors, saved } = await openVision(page, baseUrl, theme);
  const click = name => button(page, name).click();
  const row = id => page.getByRole("group", { name: "写作参考 " + id, exact: true });
  const check = (id, name) => row(id).getByRole("checkbox", { name, exact: true });
  await click("设置");
  await click("文本模型");
  await click("编辑 测试");
  await expect(check("write", "图片")).toBeChecked();
  await expect(check("write", "视频")).toBeChecked();
  await expect(check("plain", "图片")).not.toBeChecked();
  await expect(check("empty", "视频")).not.toBeChecked();
  await shot(page, theme, "writing-settings");
  await click("测试连接");
  await expect(page.getByText(/连接成功，已匹配/)).toBeVisible();
  await expect(check("write", "图片")).toBeChecked();
  await check("plain", "图片").press("Space");
  await click("保存修改");
  await click("编辑 测试");
  await expect(check("plain", "图片")).toBeChecked();
  const expected = structuredClone(vision.saveSettings.request.body.settings.providers);
  expected[0].models[1].writingInputs = ["image"];
  expect(saved[0].settings.providers).toEqual(expected);
  await page.getByPlaceholder("供应商提供的模型 ID").first().fill("new");
  await expect(check("new", "图片")).not.toBeChecked();
  await expect(check("new", "视频")).not.toBeChecked();
  await expect(check("plain", "图片")).toBeChecked();
  await page.getByRole("button", { name: /API 协议/ }).click();
  await page.getByRole("option", { name: "openai-responses" }).click();
  await expect(check("plain", "图片")).not.toBeChecked();
  await expect(check("plain", "视频")).toBeDisabled();
  await shot(page, theme, "writing-protocol");
  await page.getByText("取消", { exact: true }).click();
  await click("编辑 测试");
  await expect(check("write", "视频")).toBeChecked();
  expect(saved).toHaveLength(1);
  expect(errors).toEqual([]);
}

async function visionCheck(page, baseUrl, theme, scenario) {
  const { errors, doc, suggestions, previews, writes, respond, setUpstream } = await openVision(page, baseUrl, theme, scenario);
  const panel = page.getByRole("region", { name: /提示词面板/ });
  const write = button(page, "写作");
  const input = panel.getByRole("textbox", { name: "创作提示词" });
  const choose = async name => {
    await panel.getByRole("button", { name: /模型/ }).click();
    const option = page.getByRole("option", { name: "写作", exact: true });
    await expect(option).toContainText("测试");
    await expect(option).toContainText("图片、视频");
    await expect(option).toBeInViewport({ ratio: 1 });
    await page.evaluate(() => Promise.all(document.getAnimations().filter(a =>
      a.effect.getTiming().iterations !== Infinity).map(a => a.finished.catch(() => {}))));
    await shot(page, theme, "vision-models");
    await page.getByRole("option", { name, exact: true }).click();
  };
  await heading(page, "剧本").click();
  if (scenario === "visionUnavailable") {
    await expect(write).toBeDisabled();
    await expect(panel.getByRole("alert")).toContainText("可用模型");
    await input.fill("走向远方");
    await input.press("Control+Enter");
    expect(previews).toEqual([]);
    expect(suggestions).toEqual([]);
    expect(errors).toEqual([]);
    return;
  }
  if (scenario === "visionKey") {
    await expect(write).toBeDisabled();
    await expect(panel.getByRole("button", {name:/模型/})).toBeDisabled();
    await expect(panel.getByRole("alert")).toContainText("密钥");
    expect(previews).toEqual([]);
    return;
  }
  if (scenario === "visionNewText") {
    await expect(write).toBeEnabled();
    setUpstream("新梗概");
    await button(panel,"更多设置").click();
    const summary = panel.getByText("模型输入预览");
    await summary.press("Enter");
    const prompt = panel.getByLabel("写作要求");
    await expect(prompt).toHaveText("结合新梗概");
    setUpstream("第二稿");
    const recheck = button(panel,"重新核对输入");
    await page.keyboard.press("Tab");
    await expect(recheck).toBeFocused();
    await page.keyboard.press("Enter");
    await expect(prompt).toHaveText("结合第二稿");
    await expect(summary).toBeFocused();
    const release = Promise.withResolvers();
    await page.route("**/api/workspaces/text/preview", async route => {
      await release.promise;
      await route.fallback();
    }, { times:1 });
    setUpstream("第二稿修订");
    await recheck.press("Space");
    try {
      await expect(panel.getByText("正在核对模型输入…")).toBeVisible();
      await expect(summary).toBeFocused();
      await input.focus();
    } finally {
      release.resolve();
    }
    await expect(prompt).toHaveText("结合第二稿修订");
    await expect(input).toBeFocused();
    await summary.press("Enter");
    setUpstream("  ");
    await summary.press("Enter");
    await expect(panel.getByRole("alert")).toContainText("等待输入");
    await expect(prompt).toHaveCount(0);
    await expect(write).toBeDisabled();
    await summary.press("Enter");
    setUpstream("第三稿");
    await summary.press("Enter");
    await expect(prompt).toHaveText("结合第三稿");
    await expect(write).toBeEnabled();
    setUpstream("");
    await recheck.press("Space");
    await expect(panel.getByRole("alert")).toContainText("等待输入");
    await expect(summary).toBeFocused();
    await button(panel,"移除参考 梗概").click();
    await expect(write).toBeEnabled();
    await expect(page.getByText("等待输入",{exact:true})).toHaveCount(0);
    expect(suggestions).toHaveLength(0);
    expect(errors).toEqual([]);
    return;
  }
  if (scenario === "visionText") {
    const alert = panel.getByRole("alert");
    await expect(alert).toContainText("等待输入");
    await expect(write).toBeDisabled();
    await selectNight(page);
    await expect.poll(() => previews.at(-1)?.source.range).toEqual({start:1,end:4});
    await expect(alert).toContainText("等待输入");
    const status = page.getByRole("article").filter({has:heading(page,"剧本")}).getByText("等待输入",{exact:true});
    await page.mouse.click(350,80);
    await expect(panel).toHaveCount(0);
    await expect(status).toBeVisible();
    await expect(page.getByText("等待输入",{exact:true})).toHaveCount(1);
    await shot(page,theme,"vision-card-waiting");
    await heading(page,"剧本").click();
    await expect(alert).toContainText("等待输入");
    await input.press("Control+Enter");
    await shot(page,theme,"vision-empty-text");
    setUpstream("归帆入海");
    await button(panel,"重新核对输入").press("Enter");
    await expect(write).toBeEnabled();
    await button(panel,"更多设置").click();
    await panel.getByText("模型输入预览").press("Enter");
    await expect(panel.getByLabel("写作要求")).toHaveText("结合归帆入海");
    await expect(panel.getByLabel("指定正文")).toHaveText("🌙夜");
    await expect(input).toHaveValue("结合@梗概");
    await expect(status).toHaveCount(0);
    await shot(page,theme,"vision-text-ready");
    expect(suggestions).toHaveLength(0);
    expect(errors).toEqual([]);
    return;
  }
  if (scenario === "visionReselect") {
    await expect(write).toBeEnabled();
    await selectNight(page);
    respond("failed");
    await write.click();
    await expect(panel.getByText(/模型未返回正文/)).toBeVisible();
    await button(page.getByRole("article").filter({has:heading(page,"剧本")}),"编辑正文").click();
    const editor = page.getByRole("textbox",{name:"编辑文本内容"});
    await expect(editor).toBeFocused();
    await editor.press("Control+Home");
    await editor.press("Shift+ArrowRight");
    await button(page,"选段写作").click();
    await expect(panel).toContainText("选段写作 · 海");
    await expect(write).toBeEnabled();
    expect(previews.at(-1).source.range).toEqual({start:0,end:1});
    await heading(page,"海").click();
    await heading(page,"剧本").click();
    await expect(write).toBeEnabled();
    await expect(button(page,"清除写作选段")).toHaveCount(0);
    expect(previews.at(-1).source.range).toBeUndefined();
    expect(suggestions).toHaveLength(1);
    expect(errors).toEqual([]);
    return;
  }
  if (scenario === "visionRead") {
    await expect(panel.getByRole("alert")).toContainText("无项目访问权限");
    await expect(write).toBeDisabled();
    await button(panel,"更多设置").click();
    await panel.getByText("模型输入预览").press("Enter");
    await expect(panel.getByText("解决以上问题后可预览")).toBeVisible();
    expect(previews).toEqual([]);
    respond("ready");
    await button(panel,"重新核对输入").click();
    await expect(write).toBeEnabled();
    await expect(panel.getByLabel("指定正文")).toHaveText("海🌙夜归");
    expect(suggestions).toEqual([]);
    expect(errors).toEqual([]);
    return;
  }
  if (scenario === "visionMoved" || scenario === "visionReplaced") {
    await expect(write).toBeEnabled();
    await selectNight(page);
    await expect(write).toBeDisabled();
    await button(panel,"重新核对输入").click();
    if (scenario === "visionReplaced") {
      await expect(panel.getByRole("alert")).toContainText("画布文件已被替换");
      await expect(write).toBeDisabled();
      await expect(button(panel,"重新核对输入")).toBeEnabled();
      expect(suggestions).toEqual([]);
      expect(writes).toEqual([]);
      expect(previews.every(entry => entry.source.canvas.fileId === "canvas-id")).toBe(true);
      expect(errors).toEqual([]);
      return;
    }
    await expect(write).toBeEnabled();
    expect(previews.at(-1).source).toMatchObject({range:{start:1,end:4},canvas:{revision:"10"}});
    expect(suggestions).toEqual([]);
    expect(writes).toEqual([]);
    expect(errors).toEqual([]);
    return;
  }
  if (scenario === "visionStale") {
    await expect(write).toBeEnabled();
    await selectNight(page);
    await button(panel,"更多设置").click();
    await panel.getByText("模型输入预览").press("Enter");
    await expect(panel.getByLabel("指定正文")).toHaveText("🌙夜");
    respond("stale");
    await write.click();
    await expect(panel.getByText("正文已变化，请重新选择")).toBeVisible();
    await button(panel,"知道了").click();
    await expect(panel.getByText("解决以上问题后可预览")).toBeVisible();
    await expect(panel.getByLabel("指定正文")).toHaveCount(0);
    await expect(write).toBeDisabled();
    await button(panel,"清除写作选段").press("Enter");
    await expect(write).toBeEnabled();
    respond("suggest");
    await write.click();
    await expect(page.getByRole("dialog",{name:"修改建议"})).toContainText("全文修改");
    expect(suggestions.map(item => item.source.range)).toEqual([{start:1,end:4},undefined]);
    expect(suggestions.at(-1).source.revision).toBe("4");
    expect(errors).toEqual([]);
    return;
  }
  if (scenario === "visionWaiting" || scenario === "visionAudio") {
    const waiting = scenario === "visionWaiting";
    const entry = waiting ? vision.waiting : vision.audio;
    await expect(write).toBeDisabled();
    await expect(panel.getByRole("alert")).toContainText(entry.response.body.message);
    await input.press("Control+Enter");
    await shot(page, theme, scenario);
    await button(page, waiting ? "移除参考 海" : "移除参考 旁白").click();
    await expect(write).toBeEnabled();
    await expect(panel.getByRole("alert")).toHaveCount(0);
    expect(suggestions).toHaveLength(0);
    expect(errors).toEqual([]);
    return;
  }
  await expect(write).toBeEnabled();
  await expect(panel.getByRole("button", { name: /移除参考/ })).toHaveCount(3);
  await selectNight(page);
  await button(panel,"更多设置").click();
  await panel.getByText("模型输入预览").press("Enter");
  await expect(panel.getByLabel("写作要求")).toHaveText(vision.preview.response.body.data.prompt);
  await expect(panel.getByLabel("指定正文")).toHaveText("🌙夜");
  await expect(panel.getByText(/^(图|视频)[12] · /)).toHaveText(["图1 · 海","视频1 · 镜头2","视频2 · 镜头1"]);
  expect(previews.at(-1)).toEqual(vision.preview.request.body);
  expect(suggestions).toEqual([]);
  await shot(page,theme,"vision-preview");
  await panel.getByText("模型输入预览").press("Escape");
  await write.click();
  await button(page, "放弃").click();
  expect(suggestions).toEqual([vision.suggest.request.body]);
  await choose("纯文本");
  await expect(write).toBeDisabled();
  for (const name of ["海", "镜头2", "镜头1", "切换模型", "移除"]) {
    await expect(panel.getByRole("alert")).toContainText(name);
  }
  await input.press("Control+Enter");
  await shot(page, theme, "vision-blocked");
  await choose("写作");
  await expect(write).toBeEnabled();
  await expect(input).toHaveValue(vision.suggest.request.body.prompt);
  await expect(page.getByText("已保存", { exact: true })).toBeVisible();
  expect(doc().nodes[0].data.mentions).toEqual(JSON.parse(vision.reload.response.body.data.text).nodes[0].data.mentions);
  expect(suggestions).toHaveLength(1);
  await shot(page, theme, "vision-ready");
  await selectNight(page);
  await expect(write).toBeEnabled();
  respond("tooLarge");
  await input.press("Control+Enter");
  await expect(panel.getByRole("alert")).toContainText(vision.tooLarge.response.body.message);
  await expect(panel.getByRole("alert")).toBeInViewport({ ratio: 1 });
  await shot(page, theme, "vision-too-large");
  await expect(write).toBeDisabled();
  await input.press("Control+Enter");
  await expect(input).toHaveValue(vision.suggest.request.body.prompt);
  await heading(page,"海").click();
  await heading(page,"剧本").click();
  await expect(panel.getByRole("alert")).toContainText("32 MiB");
  await input.press("End");
  await input.press("Space");
  await expect(page.getByText("已保存",{exact:true})).toBeVisible();
  await expect(write).toBeDisabled();
  await button(page, "移除参考 镜头1").click();
  await expect(write).toBeEnabled();
  await expect(panel.getByRole("alert")).toHaveCount(0);
  expect(suggestions).toHaveLength(2);
  respond("suggest");
  await write.click();
  await expect(page.getByRole("dialog", { name:"修改建议" })).toBeVisible();
  expect(suggestions.slice(1).map(item => item.source.range)).toEqual([{start:1,end:4},{start:1,end:4}]);
  expect(previews.at(-1)).toEqual(suggestions.at(-1));
  await button(page,"接受").click();
  await expect(page.getByText("海月夜归",{exact:true})).toBeVisible();
  expect(writes).toEqual([{ ...writing.accept.request.body, canvas:suggestions.at(-1).source.canvas }]);
  expect(errors).toEqual([]);
}

async function textMediaCheck(page,baseUrl,theme) {
  const {errors,suggestions} = await openCreation(page,baseUrl,theme,"textMedia");
  await heading(page,"剧本").click();
  const panel = page.getByRole("region",{name:/提示词面板/});
  const write = button(page,"写作");
  await expect(write).toBeEnabled();
  for (const [type,name] of [["图片","海"],["视频","镜头1"]]) {
    await button(page,"添加参考").click();
    await button(page,type+" · "+name).click();
    await expect(write).toBeDisabled();
    await expect(panel.getByRole("alert")).toContainText(name);
    await expect(panel.getByRole("alert")).toContainText("移除");
    await page.getByRole("textbox",{name:"创作提示词"}).press("Control+Enter");
    await button(page,"移除参考 "+name).click();
    await expect(write).toBeEnabled();
  }
  expect(suggestions).toHaveLength(0);
  expect(errors).toEqual([]);
}

async function longWritingCheck(page,baseUrl,theme) {
  const prefix = "岸".repeat(4100) + "\r\n甲\n海";
  let text = prefix+"🌙夜";
  let source = writing.readBody.response.body.data.source;
  const range = {start:4105,end:4108};
  const {errors} = await openFourNodes(page,baseUrl,theme,true,{
    async route({req,pathname,ok}) {
      if (!pathname.startsWith("/api/workspaces/text/")) return false;
      const data = req.postDataJSON();
      if (pathname === writing.readBody.request.url) await ok({text,source});
      else if (pathname === writing.suggest.request.url) {
        expect(data).toEqual({...writing.suggest.request.body,source:{...source,range}});
        await ok({source:data.source,text:"月夜"});
      } else {
        expect(pathname).toBe(writing.accept.request.url);
        expect(data).toEqual({...writing.accept.request.body,range});
        source = writing.after.response.body.data.source;
        text = prefix + "月夜";
        await ok(source);
      }
      return true;
    },
  });
  const clear = button(page,"清除写作选段");
  const select = async (capture = false) => {
    await button(page.getByRole("article").filter({has:heading(page,"剧本")}),"编辑正文").click();
    const editor = page.getByRole("textbox",{name:"编辑文本内容"});
    await expect(editor).toBeFocused();
    await editor.press("Control+End");
    await editor.press("Shift+ArrowLeft");
    await expect(page.getByText("已选 1 字",{exact:true})).toBeVisible();
    await page.keyboard.press("Shift+ArrowLeft");
    expect(await selectedText(page)).toBe("🌙夜");
    if (capture) {
      await expect(page.getByText("已选 3 字",{exact:true})).toBeVisible();
      await shot(page,theme,"long-selection");
      await button(page,"选段写作").press("Enter");
    } else {
      await page.keyboard.press("Tab");
      await page.keyboard.press("Enter");
    }
    await expect(clear).toBeVisible();
    await expect(page.getByRole("region",{name:/提示词面板/})).toContainText("🌙夜");
  };
  await select(true);
  await clear.click();
  await expect(clear).toHaveCount(0);
  await select();
  await heading(page,"海").click();
  await heading(page,"剧本").click();
  await expect(clear).toHaveCount(0);
  await select();
  await shot(page,theme,"long-return");
  await button(page,"写作").click();
  const proposal = page.getByRole("dialog",{name:"修改建议"});
  await expect(proposal).toContainText("海月夜");
  await expect(proposal.getByText("月夜",{exact:true})).toBeInViewport({ratio:1});
  await shot(page,theme,"long-suggestion");
  await button(page,"接受").click();
  await expect(proposal).toHaveCount(0);
  expect(text).toBe(prefix+"月夜");
  expect(errors).toEqual([]);
}

async function copyConflictCheck(page,baseUrl,theme,scenario) {
  let attempts = 0;
  const source = writing.readBody.response.body.data.source;
  const {errors,doc} = await openFourNodes(page,baseUrl,theme,true,{
    init(snapshot,doc) {
      const scene = doc();
      const story = scene.nodes[0];
      story.position = {x:185,y:185};
      story.data.prompt = "@上篇 继续写";
      story.data.mentions = [{sourceId:"earlier",start:0,end:3}];
      const earlier = {...story,id:"earlier",position:{x:750,y:260},
        data:{label:"上篇",prompt:"",mentions:[],parameters:{}}};
      snapshot.text = JSON.stringify({...scene,nodes:[story,earlier],edges:[{id:"link",source:"earlier",target:"story"}]});
    },
    async route({req,pathname,ok,replay,doc,snapshot,searchParams,route}) {
      if (pathname.endsWith("/files/read") && searchParams.get("path")==="assets/duplicate/content.md") {
        await route.fulfill({body:"海🌙夜归"});
        return true;
      }
      if (pathname === writing.readBody.request.url) {
        const {nodeId,canvas} = req.postDataJSON();
        await ok({source:{...source,nodeId,canvas,fileId:nodeId==="story"?source.fileId:"new-body"},text:"海🌙夜归"});
        return true;
      }
      if (pathname.endsWith("/files/write") && scenario==="copyWriteConflict") {
        await replay(sample("canvas").stale);
        return true;
      }
      if (pathname !== "/api/workspaces/text/copy") return false;
      const data = req.postDataJSON();
      expect(data.source).toEqual(source);
      if (!attempts++) {
        await replay(writing.stale);
        return true;
      }
      const scene = doc();
      scene.nodes.push({...scene.nodes[0],id:"duplicate",position:data.position,
        data:{label:data.label,prompt:"",mentions:[],parameters:{},textPath:"assets/duplicate/content.md"}});
      snapshot.revision = "10";
      snapshot.text = JSON.stringify(scene);
      await ok({...source,nodeId:"duplicate",fileId:"new-body",canvas:{...source.canvas,revision:"10"}});
      return true;
    },
  });
  const copy = button(page,"复制 剧本");
  await heading(page,"剧本").hover();
  const initial = await copy.boundingBox();
  await copy.click();
  await expect(page.getByRole("alert")).toContainText(writing.stale.response.body.message);
  await shot(page,theme,"copy-error");
  expect(await copy.boundingBox()).toEqual(initial);
  await copy.click();
  await expect(heading(page,"剧本 1")).toBeVisible();
  if (scenario==="copyWriteConflict") {
    await expect(page.getByRole("alert")).toHaveCount(1);
    await expect(page.getByRole("alert").filter({hasText:"正文已复制"})).toContainText("不要重复复制");
    expect(attempts).toBe(2);
    expect(doc().nodes.at(-1).data.prompt).toBe("");
    await shot(page,theme,"copy-settings-conflict");
    expect(errors).toEqual([]);
    return;
  }
  await expect.poll(() => doc().nodes.at(-1).data).toMatchObject({
    textPath:"assets/duplicate/content.md",prompt:"@上篇 继续写",modelId:"write",providerId:"studio",
    mentions:[{sourceId:"earlier",start:0,end:3}],
  });
  expect(doc().edges).toContainEqual({source:"earlier",target:"duplicate",id:expect.any(String)});
  expect(errors).toEqual([]);
}

const writingCases = {
  writingSwitch: writingSwitchCheck,
  saveLost: writingCheck,
  vision: visionCheck,
  visionText: visionCheck,
  visionNewText: visionCheck,
  visionStale: visionCheck,
  visionMoved: visionCheck,
  visionReplaced: visionCheck,
  visionRead: visionCheck,
  visionReselect: visionCheck,
  visionKey: visionCheck,
  visionUnavailable: visionCheck,
  visionWaiting: visionCheck,
  visionAudio: visionCheck,
  writingSettings: writingSettingsCheck,
  draftRefresh: writingCheck,
  boundRefresh: writingCheck,
  longWriting: longWritingCheck,
  textMedia: textMediaCheck,
  promptPosition: promptPositionCheck,
  editFocus: editFocusCheck,
  full: writingCheck,
  draft: writingCheck,
  draftConflict: writingCheck,
  bound: writingCheck,
  writing: writingCheck,
  stale: writingCheck,
};
const cases = {
  ...writingCases,
  copyConflict: copyConflictCheck,
  copyWriteConflict: copyConflictCheck,
  timeout: generationCheck,
  shared: generationCheck,
  retry: generationCheck,
  retryRejected: generationCheck,
  retryReload: generationCheck,
  retryChanged: generationCheck,
  retryFound: generationCheck,
  retryRevision: generationCheck,
  retryOwner: generationCheck,
  history: historyCheck,
  branch: branchCheck,
  race: generationCheck,
  recover: generationCheck,
  cancel: generationCheck,
  settings: settingsCheck,
};

function plan() {
  const { positionals, values } = parseArgs({ allowPositionals: true, options: {
    quick: { type: "boolean" }, writing: { type: "boolean" }, matrix: { type: "boolean" }, list: { type: "boolean" },
  } });
  const [directory, filter] = positionals;
  if (positionals.length > 2 || (values.quick && values.matrix) || (values.writing && filter !== undefined)) {
    throw new Error("场景筛选参数冲突，请指定输出目录和逗号分隔的场景名，或使用 --writing");
  }
  out = directory ?? ".tmp/creation";
  const selected = filter === undefined ? Object.keys(values.writing ? writingCases : cases)
    : [...new Set(filter.split(",").map(name => name.trim()))];
  for (const name of selected) {
    if (!Object.hasOwn(cases, name)) throw new Error("未知创作场景 " + JSON.stringify(name));
  }
  if (!selected.length) throw new Error("未选择创作场景");
  const matrix = values.matrix || (!values.quick && !values.writing && filter === undefined);
  const viewports = matrix ? ["dark", "light"].flatMap(theme =>
    [[1280, 720, theme], [1600, 960, theme], [2560, 1440, theme]]) : [[1280, 720, "dark"]];
  return { cases: selected, viewports, list: values.list };
}

async function main() {
  const { cases: selected, viewports, list } = plan();
  if (list) return console.log(JSON.stringify({ cases: selected, viewports }));
  if (!existsSync("build/web/index.html")) throw new Error("缺少 Web 构建，请先运行 bun run build");
  mkdirSync(out, { recursive: true });
  const { server, baseUrl } = await startStaticServer();
  let browser;
  try {
    browser = await launchBrowser();
    // 每个视口使用独立上下文和截图文件名，同一视口内保持串行。
    async function runViewport([width, height, theme]) {
      for (const name of selected) {
        const page = await browser.newPage(pageOptions(width, height, theme));
        try {
          await cases[name](page, baseUrl, theme, name);
        } catch (error) {
          await shot(page, theme, name + "-failed").catch(reason => console.warn("失败截图未保存", reason.message));
          throw new Error([width, theme, name, "失败"].join(" "), { cause: error });
        } finally { await page.close(); }
      }
      console.log(width, theme, selected.length, "个创作场景通过");
    }
    for (let i = 0; i < viewports.length; i += 3) {
      await Promise.all(viewports.slice(i, i + 3).map(runViewport));
    }
  } finally {
    server.close();
    await browser?.close();
  }
}
if (process.argv[1] && pathToFileURL(process.argv[1]).href === import.meta.url) await main();
