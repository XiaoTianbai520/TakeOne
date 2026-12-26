import { execFileSync } from "node:child_process";
import { readFileSync } from "node:fs";
import { createServer } from "node:http";
import { expect, test } from "@playwright/test";
import { configuredMember } from "./account";
import { placeFixtures, uploadFixture } from "./placement";

test("对话合成固定分镜与配音，交付和项目文件均可重开播放下载", async ({ page, browser }) => {
  test.setTimeout(120000);
  const params = { path: "分镜.json", projectId: 0 };
  const movie = "合成样片.webm";
  const button = (name: string) => page.getByRole("button", { name, exact: true });
  let voice = "";
  let result = "";
  const generated: string[] = [];
  const provider = createServer(async (req, res) => {
    let body = "";
    for await (const bytes of req) body += bytes;
    const data = JSON.parse(body);
    if (req.url === "/clip") {
      generated.push(data.prompt);
      const color = data.prompt === "海" ? "blue" : "red";
      const clip = execFileSync("ffmpeg", ["-loglevel","error","-f","lavfi","-i","color=c=" + color + ":size=160x90:rate=15",
        "-t","1","-c:v","libx264","-movflags","+frag_keyframe+empty_moov","-f","mp4","pipe:1"]);
      res.setHeader("Content-Type", "application/json");
      res.end(JSON.stringify({ result: clip.toString("base64") }));
      return;
    }
    const last = data.messages.at(-1);
    const action = last.role === "user";
    if (!action) result = JSON.stringify(last.content).replaceAll("\\", "");
    const args = { name: "合成样片", clipsJson: JSON.stringify([{nodeId:"sea"},{nodeId:"sun"}]),
      audioJson: JSON.stringify([{nodeId:voice, durationMs:700,volume:0},{nodeId:voice,durationMs:1200}]), outputJson: JSON.stringify({format:"webm"}) };
    const delta = action ? { tool_calls: [{ index: 0, id: "call_compose_107", type: "function",
      function: { name: "composeVideo", arguments: JSON.stringify(args) } }] } : { content: "提交结束" };
    res.writeHead(200, { "Content-Type": "text/event-stream" });
    for (const choice of [{ delta: { role: "assistant", ...delta }, finish_reason: null },
      { delta: {}, finish_reason: action ? "tool_calls" : "stop" }]) {
      res.write("data: " + JSON.stringify({id:"chatcmpl-compose",object:"chat.completion.chunk",
        created:Math.floor(Date.now()/1000),model:"studio",choices:[{index:0,...choice}]}) + "\n\n");
    }
    res.end("data: [DONE]\n\n");
  });
  await new Promise<void>(resolve => provider.listen(0,"127.0.0.1",resolve));
  const other = await browser.newPage();
  try {
    const address = provider.address();
    if (!address || typeof address === "string") throw new Error("测试模型启动失败");
    const baseUrl = "http://127.0.0.1:" + address.port;
    await configuredMember(page,"movie_107");
    await expect(await page.request.put("/api/settings/save", {data:{settings:{providers:[{
      id:"local",label:"测试模型",protocol:"openai-completions",apiUrl:baseUrl+"/v1",
      apiKey:"local-only",enabled:true,models:[{id:"studio",label:"测试助手"}],
    }]}}})).toBeOK();
    const source = JSON.stringify({id:"studio",label:"测试分镜",baseUrl,
      endpoints:{video:{path:"/clip",b64Path:"result",body:{prompt:"{{prompt}}"}}},
      models:[{id:"clip",label:"镜头",type:"video"}]});
    await expect(await page.request.post("/api/providers/media/add",{data:{source}})).toBeOK();
    const projectId = params.projectId = (await (await page.request.post("/api/workspaces/projects",
      {data:{name:"分镜合成"}})).json()).data.id;
    const sound = await uploadFixture(page,projectId,"对白.ogg",readFileSync("tests/e2e/react/fixtures/tone-2.ogg"),"audio/ogg");
    [voice] = await placeFixtures(page,projectId,params.path,[sound],true);
    const read = async () => (await (await page.request.get("/api/workspaces/files/read",{params:{...params,snapshot:true}})).json()).data;
    const write = async (doc:object,expectedRevision:string) => expect(await page.request.put("/api/workspaces/files/write",{
      params:{...params,expectedRevision},data:Buffer.from(JSON.stringify(doc)),headers:{"Content-Type":"application/octet-stream"},
    })).toBeOK();
    const first = await read();
    const doc = JSON.parse(first.text);
    for (const [id,prompt] of [["sun","落日"],["sea","海"]]) {
      const idempotencyKey = crypto.randomUUID();
      const data = {projectId,idempotencyKey,providerId:"studio",modelId:"clip",mediaType:"video",prompt};
      await expect(await page.request.post("/api/ai/media/tasks",{data})).toBeOK();
      const task = async () => (await (await page.request.get("/api/ai/media/tasks/by-key",{params:{projectId,idempotencyKey}})).json()).data;
      await expect.poll(async () => (await task()).status).toBe("completed");
      const {resultFiles,resultAssets} = await task();
      const value = {url:resultFiles[0],mimeType:resultAssets[0].mimeType,assetId:resultAssets[0].assetId};
      doc.nodes.push({id,type:"videoGenerationNode",position:{x:doc.nodes.length*350,y:200},
        data:{label:prompt,prompt,outputs:{video:{dataType:"VIDEO",value}}}});
    }
    await write(doc,first.revision);
    await page.goto("/#/workspace?projectId="+projectId);
    await expect(button("切换画布")).toContainText("分镜");
    await button("打开助手").click();
    await page.getByRole("textbox",{name:"消息",exact:true}).fill("按海、落日的顺序合成，加上对白");
    await button("发送消息").click();
    await expect.poll(() => result,{timeout:30000}).not.toBe("");
    const jobId = result.match(/"jobId":"([a-f0-9-]+)"/)?.[1];
    expect(jobId,result).toBeTruthy();
    const before = await read();
    const after = JSON.parse(before.text);
    after.nodes = after.nodes.slice(1,2);
    await write(after,before.revision);
    const jobUrl = "/api/compositions/"+jobId;
    const job = async () => (await (await page.request.get(jobUrl)).json()).data;
    await expect.poll(async () => (await job()).status,{timeout:30000}).not.toMatch(/queued|running/);
    const completed = await job();
    expect(completed.status,completed.errorMessage).toBe("succeeded");
    expect(completed.inputs.map((i:{sourceNodeId:string})=>i.sourceNodeId)).toEqual(["sea","sun",voice,voice]);
    expect(completed.inputs[0].sourceCanvasId).toBe(first.fileId);
    const delivery = button("打开成片 "+movie);
    await delivery.click();
    const preview = page.getByRole("dialog",{name:"预览项目文件"});
    const video = preview.locator("video");
    await expect.poll(() => video.evaluate((v:HTMLVideoElement)=>v.readyState)).toBeGreaterThan(1);
    const colorAt = async (seconds:number) => video.evaluate(async (v:HTMLVideoElement,time)=>{
      const seek = new Promise(resolve => v.onseeked=resolve);
      v.currentTime=time;
      await seek;
      const ctx=document.createElement("canvas").getContext("2d")!;
      ctx.drawImage(v,0,0);
      const [r,,b]=ctx.getImageData(40,40,1,1).data;
      return r>b?"red":"blue";
    },seconds);
    expect(await colorAt(0.35)).toBe("blue");
    expect(await colorAt(1.35)).toBe("red");
    const download = page.waitForEvent("download");
    await preview.getByRole("link",{name:"下载"}).click();
    const file = await download;
    expect(file.suggestedFilename()).toBe(movie);
    const bytes = readFileSync(await file.path());
    const audio = execFileSync("ffmpeg",["-loglevel","error","-i",await file.path(),"-map","0:a","-f","s16le","pipe:1"]);
    // 配音首段静音，下一段才发声。若误从零叠加，前半秒会有声音。
    const pcm = new Int16Array(audio.buffer, audio.byteOffset, audio.byteLength/2);
    expect(pcm.slice(0,48000).every(sample=>Math.abs(sample)<8)).toBe(true);
    expect(pcm.slice(96000).some(sample=>Math.abs(sample)>100)).toBe(true);
    expect(completed.request.canvas).toEqual({id:first.fileId,revision:before.revision});
    await button("关闭预览").click();
    await page.reload();
    await button("快速打开").click();
    await button("打开 "+movie).click();
    await expect.poll(() => video.evaluate((v:HTMLVideoElement)=>v.readyState)).toBeGreaterThan(1);
    const url = (await preview.getByRole("link",{name:"下载"}).getAttribute("href"))!;
    expect(await (await page.request.get(url)).body()).toEqual(bytes);
    await button("关闭预览").click();
    await button("打开助手").click();
    await expect(delivery).toBeVisible();
    const members = "/api/workspaces/projects/"+projectId+"/members";
    const guest = await configuredMember(other,"movie_guest_107");
    await expect(await page.request.post(members,{data:{username:guest.username}})).toBeOK();
    await expect(await other.request.get(url)).toBeOK();
    const history = "/api/asset-library/generation-history";
    const openingId = doc.nodes.find((node: { id: string }) => node.id === "sea").data.outputs.video.value.assetId;
    const shot = (await (await other.request.get(history + "/" + openingId)).json()).data;
    const original = await other.request.get("/api/asset-library/assets/" + openingId + "/raw");
    await expect(original).toBeOK();
    const saved = await other.request.post("/api/asset-library/saved", { data: {
      sources: [{ id: openingId, version: shot.version, name: "海上开场" }], idempotencyKey: crypto.randomUUID(),
    } });
    await expect(saved).toBeOK();
    const [{ id, version }] = (await saved.json()).data;
    await expect(await page.request.delete(members+"/"+guest.id)).toBeOK();
    for(const endpoint of [jobUrl,url]) expect((await other.request.get(endpoint)).status()).toBe(403);
    // 离组后只能复用本人保存的独立分镜，原项目的交付和历史都不再可取。
    expect((await other.request.get(history + "/" + openingId)).status()).toBe(404);
    const sequel = (await (await other.request.post("/api/workspaces/projects", { data: { name: "第二集" } })).json()).data.id;
    const path = "第二集.json";
    await placeFixtures(other, sequel, path, [{ id, version }], true);
    const readSequel = (path: string) => other.request.get("/api/workspaces/files/read", { params: { projectId: sequel, path } });
    const copy = await (await readSequel(path)).json();
    expect(copy.nodes).toHaveLength(1);
    const media = await readSequel(copy.nodes[0].data.outputs.video.value.url);
    await expect(media).toBeOK();
    expect(await media.body()).toEqual(await original.body());
    expect(generated).toEqual(["落日", "海"]);
    expect((await page.request.get("/api/workspaces/files/read", { params: { projectId: sequel, path } })).status()).toBe(403);
    await expect(await page.request.delete("/api/workspaces/files/remove",{data:{projectId,path:movie}})).toBeOK();
    await delivery.click();
    await expect(preview.getByRole("alert")).toBeVisible();
    await expect(video).toHaveCount(0);
    await button("关闭预览").click();
    await expect(await page.request.put("/api/workspaces/files/write",{
      params:{projectId,path:movie,exclusive:true},data:bytes,headers:{"Content-Type":"application/octet-stream"},
    })).toBeOK();
    await delivery.click();
    await expect(preview.getByRole("alert")).toContainText("文件版本冲突");
    await expect(video).toHaveCount(0);
  } finally {
    provider.closeAllConnections();
    provider.close();
    await other.close();
  }
});
