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
    "-t", String(seconds), "-c:v", "libx264", "-bf", "0", "-movflags", "+frag_keyframe+empty_moov", "-f", "mp4", "pipe:1",
  ]);

  const blue5s = await uploadFixture(page, projectId, "海景5秒.mp4", makeVideo("blue", 5), "video/mp4");
  const red4s = await uploadFixture(page, projectId, "灯塔4秒.mp4", makeVideo("red", 4), "video/mp4");
  const green8s = await uploadFixture(page, projectId, "海景8秒.mp4", makeVideo("green", 8), "video/mp4");
  // 同一条输入线供对白和背景音分别取用前 2 秒、9 秒。
  const tone = execFileSync("ffmpeg", [
    "-loglevel", "error", "-f", "lavfi", "-i", "sine=frequency=660:duration=9", "-c:a", "libvorbis", "-f", "ogg", "pipe:1",
  ]);
  const audioTone = await uploadFixture(page, projectId, "对白.ogg", tone, "audio/ogg");
  const [nBlue, nRed, nAudio] = await placeFixtures(page, projectId, path, [blue5s, red4s, audioTone], true);

  const read = async () => (await (await page.request.get("/api/workspaces/files/read", {
    params: { projectId, path, snapshot: true },
  })).json()).data;
  const write = async (doc: object, snapshot: { fileId: string; revision: string }) => expect(await page.request.put("/api/workspaces/files/write", {
    params: { projectId, path, expectedFileId: snapshot.fileId, expectedRevision: snapshot.revision },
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

  blueNode.data.label = "镜头 A";
  redNode.data.label = "镜头 B";
  audioNode.data.label = "对白 B";
  // 素材与两个剪辑器分列，避免第二张卡片遮挡第一张的操作区。
  doc.viewport.zoom = 0.7;
  blueNode.position = { x: 50, y: 40 };
  redNode.position = { x: 50, y: 440 };
  audioNode.position = { x: 430, y: 600 };
  doc.nodes.push(
    {
      id: "editor-1",
      type: "videoEditorNode",
      position: { x: 430, y: 40 },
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
        audioTracks: [
          { id: "voice", name: "A1 配音/对白", kind: "voice" },
          { id: "bgm", name: "A2 背景音乐", kind: "bgm" },
          { id: "sfx", name: "A3 音效", kind: "sfx" },
        ],
        audioClips: [
          {
            id: "voice-1",
            trackId: "voice",
            sourceNodeId: nAudio,
            name: "对白 B",
            adoptedVersion: 1,
            adoptedOutputUrl: audioUrl,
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
            sourceNodeId: nAudio,
            name: "背景音",
            adoptedVersion: 1,
            adoptedOutputUrl: audioUrl,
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
      position: { x: 830, y: 40 },
      data: { label: "第 2 集剪辑器" },
    },
  );
  doc.edges.push(
    { id: "e-a", source: nBlue, target: "editor-1", sourceHandle: "video", targetHandle: "in" },
    { id: "e-b", source: nRed, target: "editor-1", sourceHandle: "video", targetHandle: "in" },
    { id: "e-aud", source: nAudio, target: "editor-1", sourceHandle: "audio", targetHandle: "in" },
  );
  // 先采用蓝色 5 秒片段，随后只替换上游节点的输出，原剪辑仍持有已采用版本。
  await write(doc, first);
  const [nGreen] = await placeFixtures(page, projectId, path, [green8s]);
  const second = await read();
  const updated = JSON.parse(second.text);
  const green = updated.nodes.find((n: { id: string }) => n.id === nGreen).data.outputs.video.value;
  const greenUrl = green.url;
  const shot = updated.nodes.find((n: { id: string }) => n.id === nBlue);
  shot.data.outputs.video.value = green;
  shot.data.version = 2;
  updated.nodes = updated.nodes.filter((n: { id: string }) => n.id !== nGreen);
  await write(updated, second);

  const historyBefore = (await (await page.request.get("/api/asset-library/generation-history", {
    params: { projectId },
  })).json()).data.total as number;

  await page.goto("/#/workspace?projectId=" + projectId);
  await expect(page.getByText("第 1 集剪辑器")).toBeVisible();

  // 打开第 1 集全屏剪辑器，验证 1280×720 关键控件可达与真实 <video> 帧渲染
  const editor1Card = page.getByLabel("第 1 集剪辑器", { exact: true });
  await expect(editor1Card.getByText("上游有新版本，可替换")).toBeVisible();
  await editor1Card.getByRole("button", { name: "打开剪辑器", exact: true }).click();
  const modal = page.getByRole("dialog", { name: "第 1 集剪辑器 · 全屏剪辑工作区" });
  await expect(modal).toBeVisible();
  expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBeLessThanOrEqual(1280);
  await expect(modal.getByRole("button", { name: "返回画布", exact: true })).toBeInViewport();
  await expect(modal.getByRole("button", { name: "导出成片到画布", exact: true })).toBeInViewport();

  // 真实 <video> 当前仍使用已采用的 5 秒蓝色素材（未自动覆盖为 8 秒绿色）
  const stageVideo = modal.locator("video");
  await expect.poll(() => stageVideo.evaluate((v: HTMLVideoElement) => v.readyState)).toBeGreaterThan(1);
  const frame = () => stageVideo.evaluate((video: HTMLVideoElement) => {
    if (video.readyState < 2) return;
    const context = document.createElement("canvas").getContext("2d")!;
    context.drawImage(video, 0, 0);
    const [r, g, b] = context.getImageData(40, 40, 1, 1).data;
    const color = b > g && b > r ? "blue" : g > r && g > b ? "green" : "other";
    return { color, durationMs: Math.round(video.duration * 1000) };
  });
  await expect.poll(frame).toEqual({ color: "blue", durationMs: 5000 });

  // 点击「采用新版本」后更新为 8 秒绿色素材
  await modal.getByRole("button", { name: /采用新版本.*镜头 A/ }).click();
  await expect.poll(frame).toEqual({ color: "green", durationMs: 8000 });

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
  expect(savedEd1.data.videoClips[1]).toMatchObject({ adoptedVersion: 2, trimEndSec: 8, sourceDurationSec: 8 });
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

test("导出 60s 与 45s 成片及重试去重、生成历史合成详情、复用提示词与项目隔离 (#120)", async ({ page, browser }) => {
  test.setTimeout(180_000);
  await page.setViewportSize({ width: 1280, height: 720 });
  await configuredMember(page, "export_owner_120");
  const projectId = (await (await page.request.post("/api/workspaces/projects", {
    data: { name: "成片导出与复用验收" },
  })).json()).data.id as number;
  const path = "成片测试.json";
  const history = "/api/asset-library/generation-history";
  const jobs = "/api/compositions";
  const read = async () => {
    const response = await page.request.get("/api/workspaces/files/read", { params: { projectId, path, snapshot: true } });
    expect(response.status()).toBe(200);
    return (await response.json()).data;
  };
  const clips = [];
  for (const color of ["blue", "red"]) {
    const bytes = execFileSync("ffmpeg", [
      "-loglevel", "error", "-f", "lavfi", "-i", `color=c=${color}:size=160x90:rate=24`, "-t", "30",
      "-c:v", "libx264", "-bf", "0", "-movflags", "+frag_keyframe+empty_moov", "-f", "mp4", "pipe:1",
    ]);
    clips.push(await uploadFixture(page, projectId, color + ".mp4", bytes, "video/mp4"));
  }
  const sources = await placeFixtures(page, projectId, path, clips, true);
  const snap = await read();
  const doc = JSON.parse(snap.text);
  doc.viewport = { x: 0, y: 0, zoom: 0.75 };
  const videoClips = sources.map((sourceNodeId, i) => {
    const node = doc.nodes.find((n: { id: string }) => n.id === sourceNodeId);
    node.data.label = i === 0 ? "开场" : "尾声";
    node.position = { x: 50, y: 40 + i * 380 };
    doc.edges.push({ id: "e" + i, source: sourceNodeId, target: "ed-export", sourceHandle: "video", targetHandle: "in" });
    return {
      id: "v" + i, sourceNodeId, sourceName: node.data.label, adoptedVersion: 1, adoptedMimeType: "video/mp4",
      adoptedOutputUrl: node.data.outputs.video.value.url, trimStartSec: 0, trimEndSec: 30, sourceDurationSec: 30,
      volume: 100, muted: false,
    };
  });
  doc.nodes.push({
    id: "ed-export", type: "videoEditorNode", position: { x: 440, y: 40 },
    data: {
      label: "第一集剪辑器", draftInitialized: true, videoClips, audioClips: [],
      audioTracks: [{ id: "voice", name: "对白", kind: "voice" }],
      subtitles: [{ id: "sub-1", text: "第一集字幕", startTimeSec: 0, durationSec: 3, offsetFromLinkedSec: 0, linkedClipId: "v0" }],
      exportSettings: { resolution: "1080P", fps: 24, format: "mp4" },
    },
  });
  await expect(await page.request.put("/api/workspaces/files/write", {
    params: { projectId, path, expectedFileId: snap.fileId, expectedRevision: snap.revision },
    data: Buffer.from(JSON.stringify(doc)), headers: { "Content-Type": "application/octet-stream" },
  })).toBeOK();

  await page.goto("/#/workspace?projectId=" + projectId);
  await page.getByRole("button", { name: "打开剪辑器", exact: true }).click();
  const modal = page.getByRole("dialog", { name: "第一集剪辑器 · 全屏剪辑工作区" });
  const button = (name: string) => modal.getByRole("button", { name, exact: true });
  const submit = async (name: string) => {
    const response = page.waitForResponse(r => new URL(r.url()).pathname === jobs && r.request().method() === "POST");
    await button(name).click();
    const receipt = await response;
    expect(receipt.status()).toBe(200);
    await expect(button("查看画布成片")).toBeVisible({ timeout: 60_000 });
    return { request: receipt.request(), job: (await receipt.json()).data };
  };
  const first = await submit("导出成片到画布");
  expect(first.request.postDataJSON().durationMs).toBe(60_000);
  await button("视频片段 尾声").click();
  const trim = modal.getByRole("slider", { name: "出点裁剪" });
  for (let i = 0; i < 5; i++) await trim.press("PageDown");
  await expect(modal).toContainText("草稿 0:45");

  // 让服务器真正接单，只丢弃回包。等作业已交付再重放，确保重试不会基于新画布另建作业。
  let acceptedId = "";
  await page.route("**/api/compositions", async route => {
    const receipt = await route.fetch();
    expect(receipt.status()).toBe(200);
    acceptedId = (await receipt.json()).data.id;
    await route.abort("connectionreset");
  }, { times: 1 });
  const lost = page.waitForRequest(r => new URL(r.url()).pathname === jobs && r.method() === "POST");
  await button("导出成片到画布").click();
  const original = await lost;
  const payload = original.postDataJSON();
  expect(payload.durationMs).toBe(45_000);
  expect(payload.idempotencyKey).not.toBe(first.request.postDataJSON().idempotencyKey);
  expect(await original.headerValue("idempotency-key")).toBe(payload.idempotencyKey);
  const alert = modal.getByRole("alert", { name: "导出结果待确认" });
  await expect(alert).toContainText("暂时无法确认导出结果");
  expect(acceptedId).toBeTruthy();
  expect(acceptedId).not.toBe(first.job.id);
  await expect.poll(async () => {
    const response = await page.request.get(jobs + "/" + acceptedId);
    return (await response.json()).data.status;
  }, { timeout: 60_000 }).toBe("succeeded");
  await expect(alert).not.toContainText(/导出失败|未新增/);
  await expect(button("导出成片到画布")).toBeDisabled();
  const replay = await submit("重试导出");
  expect(replay.request.postDataJSON()).toEqual(payload);
  expect(await replay.request.headerValue("idempotency-key")).toBe(payload.idempotencyKey);
  expect(replay.job).toMatchObject({ id: acceptedId, replayed: true, status: "succeeded" });
  const nodes = JSON.parse((await read()).text).nodes.filter((n: { data: { origin?: string } }) => n.data.origin === "composed");
  expect(nodes).toHaveLength(2);
  const second = nodes.find((n: { id: string }) => n.id === replay.job.result.exportedNodeId);
  expect(second.data.exportJobId).toBe(acceptedId);
  const listed = await page.request.get(history, { params: { projectId, mediaType: "video", origin: "composed" } });
  expect((await listed.json()).data).toMatchObject({ total: 2, items: [
    { id: replay.job.result.assetId, durationMs: 45_000 }, { durationMs: 60_000 },
  ] });

  await button("查看画布成片").click();
  const panel = page.getByRole("region", { name: second.data.label + " 视频提示词面板", exact: true });
  const prompt = panel.getByRole("textbox", { name: "视频提示词", exact: true });
  await expect(prompt).toHaveValue("");
  await prompt.fill("基于成片续写下一镜头");
  await expect(page.getByText("已保存", { exact: true })).toBeVisible();
  await page.getByRole("button", { name: "素材库", exact: true }).click();
  const library = page.getByRole("dialog", { name: "素材库", exact: true });
  await library.getByRole("button", { name: "生成历史", exact: true }).click();
  await library.getByRole("button", { name: "视频", exact: true }).click();
  await expect(library.getByLabel("来源：合成")).toHaveCount(2);
  await library.getByRole("button", { name: /^查看 第一集剪辑器/ }).filter({ has: page.getByText("1:00", { exact: true }) }).click();
  const detail = page.getByRole("dialog", { name: "生成详情", exact: true });
  for (const field of ["1920 × 1080", "24 fps", "MP4"]) await expect(detail).toContainText(field);
  await expect(detail).not.toContainText("原始提示词");
  await expect(detail.getByRole("button", { name: "去画布编辑", exact: true })).toHaveCount(0);
  await expect(detail.getByRole("button", { name: "定位到画布", exact: true })).toBeVisible();
  await detail.getByRole("button", { name: "打开剪辑器", exact: true }).click();
  await expect(modal).toContainText("草稿 0:45");
  const other = await browser.newPage();
  try {
    await configuredMember(other, "export_revoked_120");
    expect((await other.request.get(history, { params: { projectId } })).status()).toBe(403);
  } finally {
    await other.close();
  }
});
