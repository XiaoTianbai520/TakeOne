import { expect, test } from "../browserTest";
import { configuredMember } from "./account";
import { placeFixtures } from "./placement";
import { completed, edit, history, jobs, path, prepare, query, read, write, type Shot } from "./spliceFixture";

test("手动拼接三段视频，下载、撤权隔离与私人保存的独立成片", async ({page,browser})=>{
  test.setTimeout(180_000);
  const other = await browser.newPage();
  try {
    await configuredMember(page,"movie_128");
    const canvas = await prepare(page);
    const {projectId} = canvas;
    const before = JSON.parse((await read(canvas)).text);
    const modal = await edit(page);
    await modal.getByRole("button",{name:"播放预览"}).click();
    await expect(modal.getByLabel("拼接预览")).toHaveJSProperty("paused",false);
    const receipt = page.waitForResponse(r=>new URL(r.url()).pathname===jobs && r.request().method()==="POST");
    await modal.getByRole("button",{name:"开始拼接"}).click();
    const jobId = (await (await receipt).json()).data.id;
    const job = await completed(canvas,jobId);
    await page.reload();
    const doc = JSON.parse((await read(canvas)).text);
    expect(doc.nodes.slice(0,3)).toEqual(before.nodes);
    const exports = doc.nodes.filter((n:Shot)=>n.data.origin==="composed");
    expect(exports).toHaveLength(1);
    expect(exports[0].id).toBe(job.result.exportedNodeId);
    const raw = "/api/asset-library/assets/"+job.outputAssetId+"/raw";
    const members = "/api/workspaces/projects/"+projectId+"/members";
    const guest = await configuredMember(other,"movie_guest_128");
    await expect(await page.request.post(members,{data:{username:guest.username,role:"editor"}})).toBeOK();
    const data = (await (await other.request.get(jobs+"/"+jobId)).json()).data;
    expect(data.idempotencyKey ?? null).toBeNull();
    const asset = (await (await other.request.get(history+"/"+job.outputAssetId)).json()).data;
    expect(asset).toMatchObject({assistant:false,origin:"composed",canLocateOnCanvas:true});
    const original = await other.request.get(raw);
    await expect(original).toBeOK();
    const saved = await other.request.post("/api/asset-library/saved",{data:{
      sources:[{id:asset.id,version:asset.version,name:"我的成片"}],idempotencyKey:crypto.randomUUID(),
    }});
    await expect(saved).toBeOK();
    const [{id,version}] = (await saved.json()).data;
    await expect(await page.request.delete(members+"/"+guest.id)).toBeOK();
    expect((await other.request.get(jobs+"/"+jobId)).status()).toBe(403);
    expect((await other.request.get(history,{params:{projectId}})).status()).toBe(403);
    expect((await other.request.get(history+"/"+asset.id)).status()).toBe(404);
    const denied = await other.request.get(raw,{headers:{Range:"bytes=0-31"}});
    expect([403,404]).toContain(denied.status());
    expect(denied.headers()["content-range"]).toBeUndefined();
    const sequel = (await (await other.request.post("/api/workspaces/projects",{data:{name:"第二集"}})).json()).data.id;
    await placeFixtures(other,sequel,path,[{id,version}],true);
    const copy = JSON.parse((await read({page:other,projectId:sequel})).text);
    expect(copy.nodes).toHaveLength(1);
    expect(copy.nodes[0].data).not.toHaveProperty("exportJobId");
    const media = await other.request.get("/api/workspaces/files/read",{
      params:{projectId:sequel,path:copy.nodes[0].data.outputs.video.value.url},
    });
    await expect(media).toBeOK();
    expect((await media.body()).equals(await original.body())).toBe(true);
    expect((await page.request.get("/api/workspaces/files/read",{params:{projectId:sequel,path}})).status()).toBe(403);
  } finally {
    await other.close();
  }
});

test("多选排序、裁剪和预览不写入原片，版本冲突不能追加假成片",async ({page})=>{
  await page.setViewportSize({width:1280,height:720});
  await configuredMember(page,"splice_conflict_128");
  const canvas = await prepare(page);
  const before = await read(canvas);
  const modal = await edit(page);
  await expect(modal.getByRole("button",{name:"开始拼接"})).toBeInViewport({ratio:1});
  await modal.getByRole("button",{name:"前移 红"}).press("Enter");
  await modal.getByRole("spinbutton",{name:/终点/}).fill("5");
  await expect(modal).toContainText("00:15");
  await modal.getByRole("button",{name:"播放预览"}).click();
  await expect(modal.getByLabel("拼接预览")).toHaveJSProperty("paused",false);
  await modal.getByRole("button",{name:"取消",exact:true}).click();
  await expect(modal).toBeHidden();
  expect(await read(canvas)).toEqual(before);
  await page.getByRole("button",{name:"拼接视频",exact:true}).click();
  await expect(modal).toContainText("00:18");
  const doc = JSON.parse(before.text);
  doc.nodes[0].position.x += 22;
  await write(canvas,before,doc);
  const receipt = page.waitForResponse(r=>new URL(r.url()).pathname===jobs);
  await modal.getByRole("button",{name:"开始拼接"}).click();
  expect((await receipt).status()).toBe(409);
  await expect(modal.getByRole("alert")).toBeVisible();
  expect(JSON.parse((await read(canvas)).text)).toEqual(doc);
  const listed = await page.request.get(history,{params:{projectId:canvas.projectId,origin:"composed"}});
  expect((await listed.json()).data.total).toBe(0);
});

async function replayWithoutOutput(canvas:Awaited<ReturnType<typeof prepare>>,receipt:import("@playwright/test").Response,status:"failed"|"cancelled") {
  const {page,projectId} = canvas;
  const {id} = (await receipt.json()).data;
  const request = receipt.request();
  const replay = await page.request.post(jobs,{
    headers:{"Idempotency-Key":(await request.headerValue("idempotency-key"))!},
    data:request.postDataJSON(),
  });
  await expect(replay).toBeOK();
  const job = (await replay.json()).data;
  expect(job).toMatchObject({id,replayed:true,status});
  expect(job.result ?? null).toBeNull();
  expect(job.outputAssetId ?? null).toBeNull();
  const listed = await page.request.get(history,{params:{projectId,origin:"composed"}});
  await expect(listed).toBeOK();
  expect((await listed.json()).data).toMatchObject({total:0,items:[]});
}

test("拼接受理后移除并同名重建画布，交付失败且重放不能写入替身",async ({page})=>{
  test.setTimeout(180_000);
  await configuredMember(page,"splice_failed_130");
  const canvas = await prepare(page);
  const {projectId,payload} = canvas;
  const modal = await edit(page);
  const submission = page.waitForResponse(r=>new URL(r.url()).pathname===jobs && r.request().method()==="POST");
  await modal.getByRole("button",{name:"开始拼接"}).click();
  const receipt = await submission;
  expect(receipt.status()).toBe(200);
  const {id,status} = (await receipt.json()).data;
  expect(["queued","running"]).toContain(status);
  await expect(await page.request.delete("/api/workspaces/files/remove",{data:{
    projectId,path,expectedFileId:payload.canvasFileId,expectedRevision:payload.canvasRevision,
  }})).toBeOK();
  const blank = {toonflowCanvas:true,nodes:[],edges:[],viewport:{x:0,y:0,zoom:1}};
  await expect(await page.request.put("/api/workspaces/files/write",{
    params:{projectId,path,exclusive:true},data:Buffer.from(JSON.stringify(blank)),
  })).toBeOK();
  const replacement = await read(canvas);
  expect(replacement.fileId).not.toBe(payload.canvasFileId);
  expect(JSON.parse(replacement.text)).toEqual(blank);
  await expect.poll(async()=> (await query(canvas,id)).status,{timeout:120_000}).toBe("failed");
  const failed = await query(canvas,id);
  expect(failed.errorCode).toBe("WRITE_FAILED");
  await expect(modal.getByRole("alert")).toContainText(failed.errorMessage);
  await replayWithoutOutput(canvas,receipt,"failed");
  expect(await read(canvas)).toEqual(replacement);
});

test("拼接取消以服务端终态为准，失败或取消不新增交付，主动重做换键",async ({page})=>{
  test.setTimeout(180_000);
  await configuredMember(page,"splice_cancel_128");
  const canvas = await prepare(page);
  const modal = await edit(page);
  const submit = () => page.waitForResponse(r=>new URL(r.url()).pathname===jobs && r.request().method()==="POST");
  const first = submit();
  await modal.getByRole("button",{name:"开始拼接"}).click();
  const receipt = await first;
  const job = (await receipt.json()).data;
  const cancellation = page.waitForResponse(r=>new URL(r.url()).pathname===jobs+"/"+job.id+"/cancel");
  await modal.getByRole("button",{name:"取消拼接"}).click();
  const terminal = (await (await cancellation).json()).data;
  expect(["cancelled","succeeded"]).toContain(terminal.status);
  if (terminal.status==="cancelled") {
    await expect(modal).toContainText("拼接已取消");
    expect(JSON.parse((await read(canvas)).text).nodes).toEqual(canvas.nodes);
    await replayWithoutOutput(canvas,receipt,"cancelled");
    const second = submit();
    await modal.getByRole("button",{name:"开始拼接"}).click();
    const retry = await second;
    expect(await retry.request().headerValue("idempotency-key")).not.toBe(await receipt.request().headerValue("idempotency-key"));
    const next = (await retry.json()).data;
    expect(next.id).not.toBe(job.id);
    await completed(canvas,next.id);
  }
  await expect(modal).toBeHidden({timeout:15_000});
  expect(JSON.parse((await read(canvas)).text).nodes.filter((n:Shot)=>n.data.origin==="composed")).toHaveLength(1);
});
