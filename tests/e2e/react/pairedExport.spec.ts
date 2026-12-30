import { execFileSync } from "node:child_process";
import { join } from "node:path";
import { mkdirSync, readFileSync, writeFileSync } from "node:fs";
import { expect, test, type Page } from "../browserTest";
import { configuredMember } from "./account";
import { completed, dialog, edit, history, jobs, path, prepare, read, withMovie, write, type Canvas, type Shot } from "./spliceFixture";

function inspect(bytes: Buffer, muted: boolean) {
  withMovie(file => {
    writeFileSync(file,bytes,{flag:"wx"});
    const streams = JSON.parse(execFileSync("ffprobe",["-v","error","-show_entries",
      "stream=codec_type,width,height,avg_frame_rate,duration,nb_frames","-of","json",file],{encoding:"utf8"})).streams;
    const video = streams.find((s:{codec_type:string})=>s.codec_type==="video");
    expect(video).toMatchObject({width:1080,height:muted ? 1080 : 1920,avg_frame_rate:"30/1",nb_frames:"480"});
    expect(Math.abs(+video.duration-16)).toBeLessThanOrEqual(1/30);
    const sound = streams.find((s:{codec_type:string})=>s.codec_type==="audio");
    expect(!!sound).toBe(!muted);
    // 解码每一帧的中央竖条，逐帧检查拼接点与上下补黑。
    const pixels = execFileSync("ffmpeg",["-v","error","-i",file,"-vf","crop=4:ih:540:0",
      "-pix_fmt","rgb24","-f","rawvideo","pipe:1"],{maxBuffer:16*1024*1024});
    const stride = 4*3*video.height;
    expect(pixels.length).toBe(480*stride);
    const frame = (index:number, y=video.height/2) => {
      const offset = index*stride + y*4*3;
      const [r,g,b] = pixels.subarray(offset,offset+3);
      if (r>200 && g<40 && b<40) return "red";
      if (g>200 && r<40 && b<40) return "green";
      if (b>200 && r<40 && g<40) return "blue";
      return Math.max(r,g,b)<20 ? "black" : "other";
    };
    const colors = [3,179,180,299,300,477].map(i=>frame(i));
    expect(colors).toEqual(["green","green","red","red","blue","blue"]);
    for (let i=0;i<480;i++) {
      const center = i<180?"green":i<300?"red":"blue";
      const bars = center==="red" || (center==="blue" && video.height===1920);
      const edge = bars ? "black" : center;
      expect([frame(i,24),frame(i),frame(i,video.height-24)],"第 "+i+" 帧").toEqual([edge,center,edge]);
    }
    const soundHz: number[] = [];
    if (!muted) {
      const bytes = execFileSync("ffmpeg",["-v","error","-i",file,"-map","0:a:0","-ac","1","-ar","8000","-f","s16le","pipe:1"]);
      const pcm = new Int16Array(bytes.buffer,bytes.byteOffset,bytes.byteLength/2);
      expect(Math.abs(pcm.length/8000-16)).toBeLessThanOrEqual(1/30);
      expect(pcm.slice(0,Math.floor(5.966*8000)).every(sample=>Math.abs(sample)<12)).toBe(true);
      // 起音和收尾都要落在对应画面的第一帧或最后一帧内。
      for (const index of [180,299,300,479]) {
        const samples = pcm.slice(Math.floor(index*8000/30),Math.floor((index+1)*8000/30));
        expect(samples.some(value=>Math.abs(value)>500),"第 "+index+" 帧无声").toBe(true);
      }
      for (const [at,freq] of [[6.04,440],[9.75,440],[10.04,880],[15.75,880]]) {
        const slice = pcm.slice(Math.round(at*8000),Math.round((at+0.2)*8000));
        const crossings = slice.filter((sample,i)=>i>0 && slice[i-1]<0 && sample>=0).length;
        soundHz.push(crossings*5);
        expect(Math.abs(crossings*5-freq)).toBeLessThanOrEqual(10);
      }
    }
    const directory = process.env.PAIRED_WITNESS;
    if (directory) {
      mkdirSync(directory, { recursive: true });
      writeFileSync(join(directory, "probe-" + video.height + ".json"),
        JSON.stringify({ streams, colors, muted, soundHz }, null, 2));
    }
  });
}

async function delivered(canvas:Canvas, id:string, muted=false) {
  const {page,projectId} = canvas;
  const {result,outputAssetId} = await completed(canvas,id);
  await expect(dialog(page)).toBeHidden({timeout:15_000});
  await expect(page.getByRole("textbox",{name:"创作提示词"})).toHaveValue("");
  await expect(page.getByRole("status").filter({hasText:"已保存"})).toBeVisible();
  const snap = await read(canvas);
  const doc = JSON.parse(snap.text);
  expect(result).toMatchObject({assetId:outputAssetId,canvasFileId:snap.fileId,canvasPath:path,
    width:1080,height:muted?1080:1920,format:"mp4",fps:30});
  expect(BigInt(snap.revision)).toBeGreaterThanOrEqual(BigInt(result.canvasRevision));
  expect(Math.abs(result.durationMs-16000)).toBeLessThanOrEqual(34);
  const node:Shot = doc.nodes.find((n:Shot)=>n.id===result.exportedNodeId);
  expect(node).toMatchObject({type:"videoNode",data:{origin:"composed",exportJobId:id,prompt:""}});
  await expect(page.getByRole("region",{name:node.data.label+" 视频提示词面板",exact:true})).toBeVisible();
  expect(doc.edges).toEqual([]);
  const media = node.data.outputs.video.value;
  expect(media).toMatchObject({url:expect.stringMatching(/^assets\/canvas-media\//),mimeType:"video/mp4",durationMs:result.durationMs});
  expect(media).not.toHaveProperty("assetId");
  const file = await page.request.get("/api/workspaces/files/read",{params:{projectId,path:media.url}});
  await expect(file).toBeOK();
  const bytes = await file.body();
  inspect(bytes,muted);
  return {node,result,bytes};
}

// Chromium 仅在服务器已发回真实成功响应后断开本次连接。浏览器没有收到作业身份，重试必须复用原键。
async function loseReceipt({ page }: Canvas) {
  const cdp = await page.context().newCDPSession(page);
  try {
    await cdp.send("Fetch.enable", { patterns: [{ urlPattern: new URL(jobs, page.url()).href, requestStage: "Response" }] });
    const receipt = new Promise<{ id: string; replayed: boolean }>((resolve, reject) => {
      cdp.once("Fetch.requestPaused", async event => {
        try {
          expect(event.request.method).toBe("POST");
          expect(event.responseStatusCode).toBe(200);
          const { requestId } = event;
          const response = await cdp.send("Fetch.getResponseBody", { requestId });
          const body = response.base64Encoded ? Buffer.from(response.body, "base64").toString("utf8") : response.body;
          await cdp.send("Fetch.failRequest", { requestId, errorReason: "ConnectionReset" });
          resolve(JSON.parse(body).data);
        } catch (error) {
          reject(error);
        }
      });
    });
    const [lost, request] = await Promise.all([
      receipt,
      page.waitForRequest(r => new URL(r.url()).pathname === jobs && r.method() === "POST"),
      dialog(page).getByRole("button", { name: "开始拼接", exact: true }).click(),
    ]);
    await expect(dialog(page).getByRole("button", { name: "重试拼接" })).toBeVisible();
    expect(lost.replayed).toBe(false);
    const payload = request.postDataJSON();
    const key = await request.headerValue("idempotency-key");
    expect(key).toMatch(/^[\w.:-]{8,128}$/);
    return { id: lost.id, payload, key };
  } finally {
    await cdp.detach();
  }
}


async function retryAfterDelivery(canvas:Canvas,lost:Awaited<ReturnType<typeof loseReceipt>>) {
  const {page} = canvas;
  const finished = await completed(canvas,lost.id);
  expect(finished.result.canvasRevision).not.toBe(lost.payload.canvasRevision);
  const notice = dialog(page).getByRole("alert");
  await expect(notice).toContainText("暂时无法确认拼接结果");
  await expect(notice).not.toContainText(/未新增|拼接失败/);
  await expect(dialog(page).getByRole("button",{name:"开始拼接"})).toBeDisabled();
  const response = page.waitForResponse(r=>new URL(r.url()).pathname===jobs && r.request().method()==="POST");
  await dialog(page).getByRole("button",{name:"重试拼接"}).click();
  const replay = await response;
  expect(replay.status()).toBe(200);
  expect(await replay.request().headerValue("idempotency-key")).toBe(lost.key);
  expect(replay.request().postDataJSON()).toEqual(lost.payload);
  expect((await replay.json()).data).toMatchObject({id:lost.id,replayed:true,result:finished.result});
  return delivered(canvas,lost.id,true);
}

async function openHistory(page:Page, movie:Awaited<ReturnType<typeof delivered>>,count:number) {
  await page.getByRole("button",{name:"素材库",exact:true}).click();
  const lib = page.getByRole("dialog",{name:"素材库",exact:true});
  for (const name of ["生成历史","视频","合成"]) await lib.getByRole("button",{name,exact:true}).click();
  await expect(lib.getByLabel("来源：合成")).toHaveCount(count);
  const response = page.waitForResponse(r=>new URL(r.url()).pathname===history+"/"+movie.result.assetId);
  await lib.getByRole("button",{name:"查看 拼接视频",exact:true}).first().click();
  const item = (await (await response).json()).data;
  expect(item).toMatchObject({origin:"composed",id:movie.result.assetId,canvasPath:path,canvasFileId:movie.result.canvasFileId,
    exportedNodeId:movie.node.id,canLocateOnCanvas:true,originalPrompt:null,modelLabel:null});
  expect(JSON.stringify(item)).not.toMatch(/"(objectKey|videoClips|audioClips|trimStartMs|inputs|sourceEditorNodeId|canOpenEditor)"/);
  const detail = page.getByRole("dialog",{name:"生成详情",exact:true});
  for (const field of ["1080 × "+movie.result.height,"30 fps","MP4","视频拼接","0:16"]) await expect(detail).toContainText(field);
  await expect(detail).not.toContainText(/原始提示词|模型|剪辑器|草稿/);
  await expect(detail.getByRole("button",{name:"去画布编辑"})).toHaveCount(0);
  await expect(detail.getByRole("button",{name:"定位到画布"})).toBeVisible();
  const video = detail.locator("video");
  await expect.poll(()=>video.evaluate((v:HTMLVideoElement)=>v.duration)).toBeCloseTo(16,1);
  await video.evaluate((v:HTMLVideoElement)=>v.play());
  await expect(video).toHaveJSProperty("paused",false);
  const download = page.waitForEvent("download");
  await detail.getByRole("link",{name:"下载",exact:true}).click();
  const file = await download;
  expect(readFileSync(await file.path()).equals(movie.bytes)).toBe(true);
  if (process.env.PAIRED_WITNESS) {
    await file.saveAs(join(process.env.PAIRED_WITNESS, "download-" + movie.result.height + ".mp4"));
  }
  return detail;
}

test("拼接真实三段视频，裁头后交付 16 秒，移除原片后从历史下载并独立放回",async ({page})=>{
  test.setTimeout(180_000);
  await configuredMember(page,"export_first_128");
  const canvas = await prepare(page,true);
  const {projectId,payload} = canvas;
  const actions:string[] = [];
  page.on("request",req=>{
    const pathname=new URL(req.url()).pathname;
    if(req.method()==="POST" && [jobs,"/api/ai/media/tasks"].includes(pathname)) actions.push(pathname);
  });
  const modal = await edit(page);
  const start = Date.now();
  await modal.getByRole("button",{name:"播放预览"}).click();
  const video = modal.getByLabel("拼接预览");
  for(const width of [180,320,240]) await expect(video).toHaveJSProperty("videoWidth",width,{timeout:9000});
  await expect(modal.getByRole("button",{name:"播放预览"})).toBeVisible({timeout:9000});
  expect(Math.abs(Date.now() - start - 16_000)).toBeLessThan(1500);
  expect(actions).toEqual([]);
  const submit = page.waitForResponse(r=>new URL(r.url()).pathname===jobs);
  await modal.getByRole("button",{name:"开始拼接"}).click();
  const response = await submit;
  expect(response.status()).toBe(200);
  expect(response.request().postDataJSON()).toEqual(payload);
  const key = (await response.request().headerValue("idempotency-key"))!;
  expect(key).toMatch(/^[\w.:-]{8,128}$/);
  const job = (await response.json()).data;
  expect(job.replayed).toBe(false);
  const movie = await delivered(canvas,job.id);
  const retry = await page.request.post(jobs,{data:payload,headers:{"Idempotency-Key":key}});
  expect((await retry.json()).data).toMatchObject({id:job.id,replayed:true,result:movie.result});
  const detail = await openHistory(page,movie,1);
  await detail.getByRole("button",{name:"定位到画布"}).click();
  await expect(detail).toBeHidden();
  const prompt = page.getByRole("textbox",{name:"创作提示词"});
  await expect(prompt).toHaveValue("");
  await prompt.fill("基于成片续写下一镜头");
  await expect(page.getByRole("status").filter({hasText:"已保存"})).toBeVisible();
  const snap = await read(canvas);
  const doc = JSON.parse(snap.text);
  const movies = doc.nodes.filter((n:Shot)=>n.data.origin==="composed");
  expect(movies).toHaveLength(1);
  expect(movies[0].data.prompt).toBe("基于成片续写下一镜头");
  expect(movies[0].data.outputs).toEqual(movie.node.data.outputs);
  expect(doc.nodes.filter((n:Shot)=>!n.data.origin)).toEqual(canvas.nodes);
  await write(canvas,snap,{...doc,nodes:movies});
  await page.reload();
  await expect(page.getByRole("article").filter({has:page.getByRole("heading",{name:"拼接视频"})})).toHaveCount(1);
  await openHistory(page,movie,1);
  await detail.getByRole("button",{name:"添加到画布"}).click();
  await page.getByRole("button",{name:"确认添加",exact:true}).click();
  await expect(detail).toBeHidden();
  const restored = JSON.parse((await read(canvas)).text);
  expect(restored.nodes).toHaveLength(2);
  expect(restored.edges).toEqual([]);
  const copy = restored.nodes.find((n:Shot)=>n.id!==movie.node.id);
  expect(copy).toMatchObject({type:"videoNode",data:{origin:"composed",prompt:""}});
  expect(copy.data).not.toHaveProperty("exportJobId");
  const file = await page.request.get("/api/workspaces/files/read",{params:{projectId,path:copy.data.outputs.video.value.url}});
  await expect(file).toBeOK();
  expect((await file.body()).equals(movie.bytes)).toBe(true);
  const listed = await page.request.get(history,{params:{projectId,mediaType:"video",origin:"composed"}});
  expect((await listed.json()).data.total).toBe(1);
  expect(actions).toEqual([jobs]);
});

test("裁剪错误不会提交或改写输入，修正为一毫秒片段后按原值交付", async ({page}) => {
  test.setTimeout(180_000);
  await configuredMember(page,"export_ms_128");
  const canvas = await prepare(page);
  const submitted: unknown[] = [];
  page.on("request", request => {
    if (request.method() === "POST" && new URL(request.url()).pathname === jobs) submitted.push(request.postDataJSON());
  });
  const modal = await edit(page);
  const start = modal.getByRole("spinbutton",{name:/起点/});
  const end = modal.getByRole("spinbutton",{name:/终点/});
  const submit = modal.getByRole("button",{name:"开始拼接"});
  await start.fill("2.001");
  await start.press("ArrowUp");
  await expect(start).toHaveValue("2.101");
  await start.press("ArrowDown");
  await expect(start).toHaveValue("2.001");
  for (const value of ["","6.001","2.001","3..45","2.0019"]) {
    await end.fill(value);
    await end.press("Enter");
    await expect(end).toHaveValue(value);
    await expect(modal.getByRole("alert")).toBeVisible();
    await expect(submit).toBeDisabled();
  }
  await modal.getByRole("button",{name:"蓝",exact:true}).click();
  await expect(submit).toBeDisabled();
  await modal.getByRole("button",{name:"红",exact:true}).click();
  await expect(end).toHaveValue("2.0019");
  await end.fill("2.002");
  await expect(modal.getByRole("alert")).toHaveCount(0);
  await expect(modal).toContainText("00:00 / 00:12.001");
  expect(submitted).toEqual([]);
  const response = page.waitForResponse(r => new URL(r.url()).pathname === jobs && r.request().method() === "POST");
  await submit.click();
  const receipt = await response;
  expect(receipt.status()).toBe(200);
  const {payload} = canvas;
  expect(submitted).toEqual([{...payload,clips:[
    payload.clips[0],{...payload.clips[1],startMs:2001,endMs:2002},payload.clips[2],
  ]}]);
  const movie = await completed(canvas,(await receipt.json()).data.id);
  await expect(modal).toBeHidden({timeout:15_000});
  expect(Math.abs(movie.result.durationMs - 12_001)).toBeLessThanOrEqual(34);
});

test("静音方形成片丢失受理响应，等待已交付后按原键原包重试，唯一交付",async ({page})=>{
  test.setTimeout(180_000);
  await configuredMember(page,"export_lost_128");
  const canvas = await prepare(page);
  const modal = await edit(page);
  await modal.getByRole("button",{name:/画幅/}).click();
  await page.getByRole("option",{name:"1:1",exact:true}).click();
  await modal.getByText("保留原声",{exact:true}).click();
  const lost = await loseReceipt(canvas);
  expect(lost.payload).toEqual({...canvas.payload,keepOriginalAudio:false,aspectRatio:"1:1"});
  const snapshot = await read(canvas);
  expect(snapshot.revision).toBe(lost.payload.canvasRevision);
  const moved = JSON.parse(snapshot.text);
  moved.nodes[0].position.x += 20;
  await write(canvas,snapshot,moved);
  const movie = await retryAfterDelivery(canvas,lost);
  const doc = JSON.parse((await read(canvas)).text);
  expect(doc.nodes.filter((n:Shot)=>n.data.origin==="composed")).toEqual([movie.node]);
  expect(doc.nodes.filter((n:Shot)=>n.id!==movie.node.id)).toEqual(moved.nodes);
  const params = {projectId:canvas.projectId,mediaType:"video"};
  const generated = await page.request.get(history,{params:{...params,origin:"generated"}});
  expect((await generated.json()).data).toMatchObject({total:0,items:[]});
  await openHistory(page,movie,1);
});
