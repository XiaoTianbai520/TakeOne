import { createServer } from "node:http";
import { expect, test } from "../browserTest";
import { configuredMember } from "./account";
import { placeFixtures } from "./placement";
import { completed, edit, history, jobs, path, prepare, query, read, write, type Shot } from "./spliceFixture";

test("助手仅凭本轮授权拼接，交付重开、撤权隔离与私人保存的独立成片", async ({page,browser})=>{
  test.setTimeout(180_000);
  let step = 0;
  const replies:string[] = [];
  const calls:string[] = [];
  const args:Record<string,unknown> = {};
  const provider = createServer(async (req,res)=>{
    let body = "";
    req.setEncoding("utf8");
    for await (const bytes of req) body += bytes;
    const last = JSON.parse(body).messages.at(-1);
    if (last.role === "tool") replies.push(JSON.stringify(last.content).replaceAll("\\",""));
    const name = ["getCompositionInputs","composeVideo"][step++];
    const delta = name ? { tool_calls:[{index:0,id:"call_compose_"+step,type:"function",
      function:{name,arguments:JSON.stringify(step===1 ? {} : args)}}]} : {content:"提交结束"};
    res.writeHead(200,{"Content-Type":"text/event-stream"});
    for (const choice of [{delta:{role:"assistant",...delta},finish_reason:null},
      {delta:{},finish_reason:name?"tool_calls":"stop"}]) {
      res.write("data: "+JSON.stringify({id:"chatcmpl-compose",object:"chat.completion.chunk",
        created:Math.floor(Date.now()/1000),model:"studio",choices:[{index:0,...choice}]})+"\n\n");
    }
    res.end("data: [DONE]\n\n");
  });
  await new Promise<void>(resolve=>provider.listen(0,"127.0.0.1",resolve));
  const other = await browser.newPage();
  try {
    const address = provider.address();
    if (!address || typeof address === "string") throw new Error("测试模型启动失败");
    await configuredMember(page,"movie_128");
    await expect(await page.request.put("/api/settings/save",{data:{settings:{providers:[{
      id:"local",label:"测试模型",protocol:"openai-completions",apiUrl:"http://127.0.0.1:"+address.port+"/v1",
      apiKey:"local-only",enabled:true,models:[{id:"studio",label:"测试助手"}],
    }]}}})).toBeOK();
    const canvas = await prepare(page);
    const {projectId,payload} = canvas;
    const {canvasFileId,canvasRevision,clips,aspectRatio,keepOriginalAudio} = payload;
    Object.assign(args,{canvasFileId,canvasRevision,clips,aspectRatio,keepOriginalAudio});
    page.on("request",req=>{
      const pathname = new URL(req.url()).pathname;
      if (req.method()==="POST" && [jobs,"/api/ai/media/tasks"].includes(pathname)) calls.push(pathname);
    });
    const button = (name:string)=>page.getByRole("button",{name,exact:true});
    await button("打开助手").click();
    await page.getByRole("textbox",{name:"消息",exact:true}).fill("不要生成视频，请拼接视频，依次为绿、红、蓝，红段裁去开头两秒。");
    await button("发送消息").click();
    await expect(page.getByText("提交结束")).toBeVisible({timeout:30_000});
    expect(replies[0]).toContain(canvasFileId);
    for(const clip of clips) expect(replies[0]).toContain(clip.resultId);
    const jobId = replies[1]?.match(/"jobId":"([a-f0-9-]+)"/)?.[1];
    expect(jobId,replies.join("\n")).toBeTruthy();
    const job = await completed(canvas,jobId!);
    const delivery = button("在画布查看成片");
    await delivery.click();
    await expect(page.getByRole("region",{name:"拼接视频 视频提示词面板"})).toBeVisible();
    await expect(page.getByRole("status").filter({hasText:"已保存"})).toBeVisible();
    await page.reload();
    await button("打开助手").click();
    await expect(delivery).toBeVisible();
    await delivery.click();
    await expect(page.getByRole("region",{name:"拼接视频 视频提示词面板"})).toBeVisible();
    expect(calls).toEqual([]);
    const doc = JSON.parse((await read(canvas)).text);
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
    expect(asset).toMatchObject({assistant:true,origin:"composed",canLocateOnCanvas:true});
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
    provider.closeAllConnections();
    provider.close();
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
