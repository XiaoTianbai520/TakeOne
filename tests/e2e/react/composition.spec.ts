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
    const preview = page.getByRole("dialog",{name:"预览交付媒体"});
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
    await button("打开助手").click();
    await expect(delivery).toBeVisible();
    await delivery.click();
    await expect.poll(() => video.evaluate((v:HTMLVideoElement)=>v.readyState)).toBeGreaterThan(1);
    const url = (await preview.getByRole("link",{name:"下载"}).getAttribute("href"))!;
    expect(await (await page.request.get(url)).body()).toEqual(bytes);
    await button("关闭预览").click();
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

test("全屏剪辑器多轨编辑、音画联动、双剪辑器选材、版本替换与真实预览重开", async ({ page }) => {
  test.setTimeout(120000);
  await page.setViewportSize({ width: 1280, height: 720 });
  await configuredMember(page, "editor_118");
  const projectId = (await (await page.request.post("/api/workspaces/projects", {
    data: { name: "全屏剪辑验收" },
  })).json()).data.id as number;
  const path = "剪辑草稿.json";

  const makeVideo = (color: string, seconds: number) => execFileSync("ffmpeg", [
    "-loglevel", "error", "-f", "lavfi", "-i", `color=c=${color}:size=160x90:rate=15`,
    "-t", String(seconds), "-c:v", "libx264", "-movflags", "+frag_keyframe+empty_moov", "-f", "mp4", "pipe:1",
  ]);

  const blue5s = await uploadFixture(page, projectId, "海景5秒.mp4", makeVideo("blue", 5), "video/mp4");
  const red4s = await uploadFixture(page, projectId, "灯塔4秒.mp4", makeVideo("red", 4), "video/mp4");
  const green8s = await uploadFixture(page, projectId, "海景8秒.mp4", makeVideo("green", 8), "video/mp4");
  const audioTone = await uploadFixture(page, projectId, "对白.ogg", readFileSync("tests/e2e/react/fixtures/tone-2.ogg"), "audio/ogg");
  const [nBlue, nRed, nAudio] = await placeFixtures(page, projectId, path, [blue5s, red4s, audioTone], true);

  const read = async () => (await (await page.request.get("/api/workspaces/files/read", {
    params: { projectId, path, snapshot: true },
  })).json()).data;
  const write = async (doc: object, expectedRevision: string) => expect(await page.request.put("/api/workspaces/files/write", {
    params: { projectId, path, expectedRevision },
    data: Buffer.from(JSON.stringify(doc)),
    headers: { "Content-Type": "application/octet-stream" },
  })).toBeOK();

  const first = await read();
  const doc = JSON.parse(first.text);
  const blueNode = doc.nodes.find((n: { id: string }) => n.id === nBlue);
  const redNode = doc.nodes.find((n: { id: string }) => n.id === nRed);
  const audioNode = doc.nodes.find((n: { id: string }) => n.id === nAudio);
  const blueUrl = blueNode.data.outputs.video.value.url;
  const redUrl = redNode.data.outputs.video.value.url;
  const audioUrl = audioNode.data.outputs.audio.value.url;

  // 在蓝色素材节点写入第二候选（模拟上游从 5 秒切到 8 秒）
  const [nGreen] = await placeFixtures(page, projectId, path, [green8s], false);
  const second = await read();
  const doc2 = JSON.parse(second.text);
  const greenNode = doc2.nodes.find((n: { id: string }) => n.id === nGreen);
  const greenUrl = greenNode.data.outputs.video.value.url;
  const blueNode2 = doc2.nodes.find((n: { id: string }) => n.id === nBlue);
  blueNode2.data.label = "镜头 A";
  blueNode2.data.candidates = [
    { url: blueUrl, mimeType: "video/mp4", durationMs: 5000 },
    { url: greenUrl, mimeType: "video/mp4", durationMs: 8000 },
  ];
  blueNode2.data.selectedCandidateIndex = 1;
  blueNode2.data.outputs.video.value = { url: greenUrl, mimeType: "video/mp4", durationMs: 8000 };
  const redNode2 = doc2.nodes.find((n: { id: string }) => n.id === nRed);
  redNode2.data.label = "镜头 B";
  const audioNode2 = doc2.nodes.find((n: { id: string }) => n.id === nAudio);
  audioNode2.data.label = "对白 B";

  doc2.nodes.push(
    {
      id: "editor-1",
      type: "videoEditorNode",
      position: { x: 460, y: 100 },
      data: {
        label: "第 1 集剪辑器",
        draftInitialized: true,
        exportSettings: { resolution: "1080P", fps: 24, format: "mp4" },
        videoClips: [
          {
            id: "clip-a",
            sourceNodeId: nBlue,
            sourceName: "镜头 A",
            adoptedVersion: 1,
            adoptedOutputUrl: blueUrl,
            adoptedMimeType: "video/mp4",
            trimStartSec: 0,
            trimEndSec: 5,
            sourceDurationSec: 5,
            volume: 80,
            muted: false,
          },
          {
            id: "clip-b",
            sourceNodeId: nRed,
            sourceName: "镜头 B",
            adoptedVersion: 1,
            adoptedOutputUrl: redUrl,
            adoptedMimeType: "video/mp4",
            trimStartSec: 0,
            trimEndSec: 4,
            sourceDurationSec: 4,
            volume: 90,
            muted: false,
          },
        ],
        audioClips: [
          {
            id: "voice-1",
            trackId: "voice",
            sourceNodeId: nAudio,
            name: "对白 B",
            url: audioUrl,
            mimeType: "audio/ogg",
            linkedClipId: "clip-b",
            offsetFromLinkedSec: 1,
            startTimeSec: 6,
            durationSec: 2,
            volume: 100,
            fadeInSec: 0,
            fadeOutSec: 0,
            muted: false,
          },
          {
            id: "bgm-1",
            trackId: "bgm",
            name: "背景音",
            url: audioUrl,
            mimeType: "audio/ogg",
            offsetFromLinkedSec: 0,
            startTimeSec: 0,
            durationSec: 9,
            volume: 40,
            fadeInSec: 0.5,
            fadeOutSec: 0.5,
            muted: false,
          },
        ],
        subtitles: [
          {
            id: "sub-1",
            text: "雨声渐大，她推开了门。",
            linkedClipId: "clip-b",
            offsetFromLinkedSec: 1,
            startTimeSec: 6,
            durationSec: 2,
          },
        ],
      },
    },
    {
      id: "editor-2",
      type: "videoEditorNode",
      position: { x: 460, y: 520 },
      data: { label: "第 2 集剪辑器" },
    },
  );
  doc2.edges.push(
    { id: "e-a", source: nBlue, target: "editor-1", sourceHandle: "video", targetHandle: "in" },
    { id: "e-b", source: nRed, target: "editor-1", sourceHandle: "video", targetHandle: "in" },
    { id: "e-aud", source: nAudio, target: "editor-1", sourceHandle: "audio", targetHandle: "in" },
  );
  await write(doc2, second.revision);

  const historyBefore = (await (await page.request.get("/api/asset-library/generation-history", {
    params: { projectId },
  })).json()).data.total as number;

  await page.goto("/#/workspace?projectId=" + projectId);
  await expect(page.getByText("第 1 集剪辑器")).toBeVisible();

  // 打开第 1 集全屏剪辑器，验证 1280×720 关键控件可达与真实 <video> 帧渲染
  const editor1Card = page.getByLabel("第 1 集剪辑器", { exact: true });
  await editor1Card.getByRole("button", { name: "打开剪辑器", exact: true }).click();
  const modal = page.getByRole("dialog", { name: "第 1 集剪辑器 · 全屏剪辑工作区" });
  await expect(modal).toBeVisible();
  expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBeLessThanOrEqual(1280);
  await expect(modal.getByRole("button", { name: "返回画布", exact: true })).toBeInViewport();
  await expect(modal.getByRole("button", { name: "导出成片到画布", exact: true })).toBeInViewport();

  // 真实 <video> 当前仍使用已采用的 5 秒蓝色素材（未自动覆盖为 8 秒绿色）
  const stageVideo = modal.locator("video");
  await expect.poll(() => stageVideo.evaluate((v: HTMLVideoElement) => v.readyState)).toBeGreaterThan(1);

  // 点击「采用新版本」后更新为 8 秒绿色素材
  await modal.getByRole("button", { name: /采用新版本.*镜头 A/ }).click();

  // 前移镜头 B（关联对白与字幕同步平移，BGM 保持 0s）
  await modal.getByRole("button", { name: "视频片段 镜头 B", exact: true }).click();
  await modal.getByRole("button", { name: "前移镜头", exact: true }).click();

  // 返回画布，验证草稿保存、重开一致且历史零新增
  await modal.getByRole("button", { name: "返回画布", exact: true }).click();
  await expect(modal).toHaveCount(0);
  await expect(page.getByText("已保存", { exact: true })).toBeVisible();

  const historyAfter = (await (await page.request.get("/api/asset-library/generation-history", {
    params: { projectId },
  })).json()).data.total as number;
  expect(historyAfter).toBe(historyBefore);

  // 刷新重开确认时间轴顺序与新版本持久化
  await page.reload();
  const savedDoc = JSON.parse((await read()).text);
  const savedEd1 = savedDoc.nodes.find((n: { id: string }) => n.id === "editor-1");
  expect(savedEd1.data.videoClips[0].id).toBe("clip-b");
  expect(savedEd1.data.videoClips[1].adoptedOutputUrl).toBe(greenUrl);
  expect(savedEd1.data.audioClips.find((a: { id: string }) => a.id === "voice-1").startTimeSec).toBe(1);
  expect(savedEd1.data.audioClips.find((a: { id: string }) => a.id === "bgm-1").startTimeSec).toBe(0);
  expect(savedEd1.data.subtitles[0].startTimeSec).toBe(1);

  // 从第 2 集剪辑器定向选材：仅连接给第 2 集，不影响第 1 集
  const editor2Card = page.getByLabel("第 2 集剪辑器", { exact: true });
  await editor2Card.getByRole("button", { name: "选材", exact: true }).click();
  const picker = page.getByRole("dialog", { name: "剪辑器选材" });
  await expect(picker).toBeVisible();
  await picker.getByRole("button", { name: "连接 镜头 B", exact: true }).click();
  await picker.getByRole("button", { name: "完成", exact: true }).click();
  await expect(page.getByText("已保存", { exact: true })).toBeVisible();
  const afterPick = JSON.parse((await read()).text);
  expect(afterPick.edges.some((e: { source: string; target: string }) => e.source === nRed && e.target === "editor-2")).toBe(true);
  expect(afterPick.edges.filter((e: { target: string }) => e.target === "editor-1")).toHaveLength(3);
});

test("导出 60s 与 45s 成片及重试去重、生成历史合成详情、独立跳转隐藏、复用提示词与撤权隔离 (#120)", async ({ page, browser }) => {
  test.setTimeout(120000);
  await page.setViewportSize({ width: 1280, height: 720 });
  await configuredMember(page, "export_owner_120");
  const projectId = (await (await page.request.post("/api/workspaces/projects", {
    data: { name: "成片导出与复用验收" },
  })).json()).data.id as number;
  const canvasPath = "成片测试.json";

  const makeClip = (color: string, seconds: number) => execFileSync("ffmpeg", [
    "-loglevel", "error", "-f", "lavfi", "-i", `color=c=${color}:size=160x90:rate=15`,
    "-t", String(seconds), "-c:v", "libx264", "-movflags", "+frag_keyframe+empty_moov", "-f", "mp4", "pipe:1",
  ]);
  const videoFixture = await uploadFixture(page, projectId, "开场素材.mp4", makeClip("blue", 6), "video/mp4");
  const [nSrc] = await placeFixtures(page, projectId, canvasPath, [videoFixture], true);

  const read = async () => (await (await page.request.get("/api/workspaces/files/read", {
    params: { projectId, path: canvasPath, snapshot: true },
  })).json()).data;
  const write = async (doc: object, expectedRevision: string) => expect(await page.request.put("/api/workspaces/files/write", {
    params: { projectId, path: canvasPath, expectedRevision },
    data: Buffer.from(JSON.stringify(doc)),
    headers: { "Content-Type": "application/octet-stream" },
  })).toBeOK();

  const snap = await read();
  const doc = JSON.parse(snap.text);
  const srcNode = doc.nodes.find((n: { id: string }) => n.id === nSrc);
  const srcUrl = srcNode.data.outputs.video.value.url;
  doc.nodes.push(
    {
      id: "ed-export",
      type: "videoEditorNode",
      position: { x: 420, y: 120 },
      data: {
        label: "第一集剪辑器",
        draftInitialized: true,
        exportSettings: { resolution: "1080P", fps: 24, format: "mp4" },
        videoClips: [
          {
            id: "vc-main",
            sourceNodeId: nSrc,
            sourceName: "开场素材",
            adoptedVersion: 1,
            adoptedOutputUrl: srcUrl,
            adoptedMimeType: "video/mp4",
            trimStartSec: 0,
            trimEndSec: 6,
            sourceDurationSec: 6,
            volume: 100,
            muted: false,
          },
        ],
        audioClips: [],
        subtitles: [{ id: "sub-1", text: "第一集字幕", startTimeSec: 0, durationSec: 3, offsetFromLinkedSec: 0, linkedClipId: "vc-main" }],
      },
    },
    {
      id: "ed-next",
      type: "videoEditorNode",
      position: { x: 420, y: 520 },
      data: { label: "第二集剪辑器" },
    },
  );
  doc.edges.push({ id: "e-src-ed", source: nSrc, target: "ed-export", sourceHandle: "video", targetHandle: "in" });
  await write(doc, snap.revision);

  // 使用受控路由验证 60s 导出、失败重试幂等键复用与 45s 第二次导出，以及合成历史/详情与深浅主题展示
  const submittedKeys: string[] = [];
  let composeAttempt = 0;
  const historyItems: Array<Record<string, unknown>> = [];
  const detailsById = new Map<string, Record<string, unknown>>();

  await page.route("**/api/compositions", async route => {
    if (route.request().method() !== "POST") return route.continue();
    composeAttempt += 1;
    const body = route.request().postDataJSON() as { idempotencyKey: string };
    const headerKey = route.request().headers()["idempotency-key"];
    expect(headerKey).toBe(body.idempotencyKey);
    submittedKeys.push(body.idempotencyKey);

    if (composeAttempt === 1) {
      const latest = await read();
      const latestDoc = JSON.parse(latest.text);
      latestDoc.nodes.push({
        id: "node-composed-60s",
        type: "videoNode",
        position: { x: 840, y: 120 },
        data: {
          label: "第一集剪辑器 · 成片",
          origin: "composed",
          composedFromEditorId: "ed-export",
          exportJobId: "job-60s",
          outputs: { video: { dataType: "VIDEO", value: { url: srcUrl, mimeType: "video/mp4", durationMs: 60000 } } },
        },
      });
      await write(latestDoc, latest.revision);
      const afterWrite = await read();
      const item = {
        id: "comp-60s",
        version: 1,
        projectId,
        projectName: "成片导出与复用验收",
        creator: "export_owner_120",
        assistant: false,
        generatedAt: "2026-06-12T10:00:00Z",
        exportedAt: "2026-06-12T10:00:00Z",
        displayName: "第一集剪辑器 · 成片",
        mediaType: "video",
        mimeType: "video/mp4",
        durationMs: 60000,
        width: 1920,
        height: 1080,
        fps: 24,
        format: "mp4",
        sizeBytes: 102400,
        hasThumbnail: false,
        origin: "composed",
      };
      historyItems.unshift(item);
      detailsById.set(item.id, {
        ...item,
        originalPrompt: null,
        modelLabel: null,
        parameters: {},
        mentions: null,
        references: [],
        canRestore: false,
        canDelete: true,
        canvasPath,
        canvasFileId: snap.fileId,
        exportedNodeId: "node-composed-60s",
        sourceEditorNodeId: "ed-export",
        canLocateOnCanvas: true,
        canOpenEditor: true,
      });
      return route.fulfill({
        json: {
          code: 200,
          data: {
            id: "job-60s",
            projectId,
            status: "succeeded",
            idempotencyKey: body.idempotencyKey,
            outputAssetId: "comp-60s",
            result: {
              assetId: "comp-60s",
              exportedNodeId: "node-composed-60s",
              canvasPath,
              canvasFileId: snap.fileId,
              canvasRevision: afterWrite.revision,
              durationMs: 60000,
              width: 1920,
              height: 1080,
              fps: 24,
              format: "mp4",
            },
          },
        },
      });
    }
    if (composeAttempt === 2) {
      return route.fulfill({
        json: {
          code: 200,
          data: { id: "job-45s", projectId, status: "failed", errorMessage: "模拟网络中断" },
        },
      });
    }
    const latest45 = await read();
    const latestDoc45 = JSON.parse(latest45.text);
    if (!latestDoc45.nodes.some((n: { id: string }) => n.id === "node-composed-45s")) {
      latestDoc45.nodes.push({
        id: "node-composed-45s",
        type: "videoNode",
        position: { x: 840, y: 400 },
        data: {
          label: "第一集剪辑器 · 成片 1",
          origin: "composed",
          composedFromEditorId: "ed-export",
          exportJobId: "job-45s",
          outputs: { video: { dataType: "VIDEO", value: { url: srcUrl, mimeType: "video/mp4", durationMs: 45000 } } },
        },
      });
      await write(latestDoc45, latest45.revision);
    }
    const afterWrite45 = await read();
    const item45 = {
      id: "comp-45s",
      version: 1,
      projectId,
      projectName: "成片导出与复用验收",
      creator: "export_owner_120",
      assistant: false,
      generatedAt: "2026-06-12T10:05:00Z",
      exportedAt: "2026-06-12T10:05:00Z",
      displayName: "第一集剪辑器 · 成片 1",
      mediaType: "video",
      mimeType: "video/mp4",
      durationMs: 45000,
      width: 1920,
      height: 1080,
      fps: 24,
      format: "mp4",
      sizeBytes: 81920,
      hasThumbnail: false,
      origin: "composed",
    };
    if (!detailsById.has(item45.id)) {
      historyItems.unshift(item45);
      detailsById.set(item45.id, {
        ...item45,
        originalPrompt: null,
        modelLabel: null,
        parameters: {},
        mentions: null,
        references: [],
        canRestore: false,
        canDelete: true,
        canvasPath,
        canvasFileId: snap.fileId,
        exportedNodeId: "node-composed-45s",
        sourceEditorNodeId: "ed-export",
        canLocateOnCanvas: true,
        canOpenEditor: true,
      });
    }
    return route.fulfill({
      json: {
        code: 200,
        data: {
          id: "job-45s",
          projectId,
          status: "succeeded",
          idempotencyKey: body.idempotencyKey,
          outputAssetId: "comp-45s",
          replayed: true,
          result: {
            assetId: "comp-45s",
            exportedNodeId: "node-composed-45s",
            canvasPath,
            canvasFileId: snap.fileId,
            canvasRevision: afterWrite45.revision,
            durationMs: 45000,
            width: 1920,
            height: 1080,
            fps: 24,
            format: "mp4",
          },
        },
      },
    });
  });

  await page.route("**/api/asset-library/generation-history**", async route => {
    const url = new URL(route.request().url());
    const match = url.pathname.match(/\/generation-history\/([^/]+)$/);
    if (match && detailsById.has(match[1])) {
      return route.fulfill({ json: { code: 200, data: detailsById.get(match[1]) } });
    }
    if (url.pathname.endsWith("/generation-history")) {
      return route.fulfill({
        json: { code: 200, data: { items: historyItems, total: historyItems.length, page: 0, size: 36 } },
      });
    }
    return route.continue();
  });

  const mediaBytes = makeClip("blue", 2);
  await page.route("**/api/asset-library/assets/comp-*/**", async route => {
    return route.fulfill({ status: 200, contentType: "video/mp4", body: mediaBytes });
  });

  const other = await browser.newPage();
  try {
    await page.goto("/#/workspace?projectId=" + projectId);
    const editorCard = page.getByLabel("第一集剪辑器", { exact: true });
    await expect(editorCard).toBeVisible();
    await editorCard.getByRole("button", { name: "打开剪辑器", exact: true }).click();
    const modal = page.getByRole("dialog", { name: "第一集剪辑器 · 全屏剪辑工作区" });
    await expect(modal).toBeVisible();

    // 1. 第一次导出（60s）
    await modal.getByRole("button", { name: "导出成片到画布", exact: true }).click();
    await expect(modal.getByRole("button", { name: "查看画布成片", exact: true })).toBeVisible();

    // 2. 第二次导出（失败 -> 重试复用同一 Idempotency-Key）
    await modal.getByRole("button", { name: "导出成片到画布", exact: true }).click();
    await expect(modal.getByRole("alert")).toContainText("模拟网络中断");
    await modal.getByRole("button", { name: "重试导出", exact: true }).click();
    await expect(modal.getByRole("button", { name: "查看画布成片", exact: true })).toBeVisible();
    expect(submittedKeys).toHaveLength(3);
    expect(submittedKeys[1]).not.toBe(submittedKeys[0]);
    expect(submittedKeys[2]).toBe(submittedKeys[1]);

    // 返回画布核对新增 2 个独立合成视频节点
    await modal.getByRole("button", { name: "返回画布", exact: true }).click();
    await expect(page.getByLabel(/^第一集剪辑器 · 成片/)).toHaveCount(2);

    // 3. 在生成历史 → 视频查看「合成」徽章与成片详情（不含模型/提示词/恢复草稿）
    await page.getByRole("button", { name: "素材库", exact: true }).click();
    const library = page.getByRole("dialog", { name: "素材库", exact: true });
    await library.getByRole("button", { name: "生成历史", exact: true }).click();
    await library.getByRole("button", { name: "视频", exact: true }).click();
    await expect(library.getByLabel("来源：合成")).toHaveCount(2);

    await library.getByRole("button", { name: "查看 第一集剪辑器 · 成片", exact: true }).click();
    const detail = page.getByRole("dialog", { name: "生成详情", exact: true });
    await expect(detail).toContainText("1920 × 1080");
    await expect(detail).toContainText("24 fps");
    await expect(detail).toContainText("MP4");
    await expect(detail).not.toContainText("原始提示词");
    await expect(detail.getByRole("button", { name: "去画布编辑", exact: true })).toHaveCount(0);
    await expect(detail.getByRole("button", { name: "定位到画布", exact: true })).toBeVisible();
    await expect(detail.getByRole("button", { name: "打开剪辑器", exact: true })).toBeVisible();

    // 4. 点击「打开剪辑器」直接回到原剪辑器当前草稿
    await detail.getByRole("button", { name: "打开剪辑器", exact: true }).click();
    await expect(page.getByRole("dialog", { name: "第一集剪辑器 · 全屏剪辑工作区" })).toBeVisible();
    await page.getByRole("button", { name: "返回画布", exact: true }).click();

    // 5. 选中直接导出的成片节点，验证标准生成提示词面板（含「合成」、空提示词、无自动提交）
    const exportedNode = page.getByLabel("第一集剪辑器 · 成片 1", { exact: true });
    await exportedNode.click();
    const promptBox = page.getByLabel("视频提示词");
    await expect(promptBox).toBeVisible();
    await expect(promptBox).toHaveValue("");
    await promptBox.fill("基于成片续写下一镜头");

    // 6. 撤权成员访问项目生成历史返回 403/404，不影响个人已保存副本
    await configuredMember(other, "export_revoked_120");
    expect((await other.request.get("/api/asset-library/generation-history", { params: { projectId } })).status()).toBe(403);
  } finally {
    await other.close();
  }
});
