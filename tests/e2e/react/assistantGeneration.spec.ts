import { readFileSync } from "node:fs";
import { createServer } from "node:http";
import { expect, test } from "../browserTest";
import { placeFixtures, uploadFixture } from "./placement";
import { completed, dialog, jobs } from "./spliceFixture";
import { editableCanvas } from "./canvasFixture";
import { configuredMember } from "./account";

const pixel = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=";
const prompt = "  @夏禾，停在月台前。\n远景  ".repeat(18);

const modes = ["成功","上游失败","取消剩余","手动","取消上游","等待中改稿","回执丢失"];
for (const mode of modes)
  test("三镜头审核编辑、刷新、编排、权限与生成 " + mode, async ({ page, browser }) => {
  test.setTimeout(180000);
  const peer = await browser.newPage();
  const sent: string[] = [];
  let releaseImage!: () => void;
  const imageReady = new Promise<void>(resolve => { releaseImage = resolve; });
  const prompts: string[] = [];
  const catalogs: string[][] = [];
  let sequence = 0;
  let requested: { name: string; args: Record<string, unknown> } | undefined;
  const model = createServer(async (req, res) => {
    let raw = "";
    req.setEncoding("utf8");
    for await (const chunk of req) raw += chunk;
    if (req.url === "/draw" || req.url === "/video") {
      const image = req.url === "/draw";
      sent.push(image ? "image" : raw.includes("少女") ? "dependent" : "video");
      if (image && mode !== "手动") await imageReady;
      const fail = image && mode === "上游失败";
      res.writeHead(fail ? 400 : 200, { "Content-Type": "application/json" });
      res.end(JSON.stringify(fail ? {error:"图片生成失败"} : image ? { images: [pixel] }
        : {result:readFileSync("tests/e2e/react/fixtures/blue.mp4").toString("base64")}));
      return;
    }
    const request = JSON.parse(raw);
    if (request.messages.at(-1).role === "user") prompts.push(JSON.stringify(request.messages.at(-1)));
    catalogs.push(request.tools.map((t: {function:{name:string}}) => t.function.name));
    const invoke = request.messages.at(-1).role === "user";
    const args = { providerId: "sketch", modelId: "v1", prompt, ratio: "16:9", size: "2K" };
    const tool = { index: 0, id: "gen_" + (++sequence), type: "function", function: { name: requested?.name ?? "generateImage", arguments: JSON.stringify(requested?.args ?? args) } };
    res.writeHead(200, { "Content-Type": "text/event-stream" });
    for (const choice of [
      { delta: { role: "assistant", ...(invoke ? { tool_calls: [tool] } : { content: "收到结果" }) }, finish_reason: null },
      { delta: {}, finish_reason: invoke ? "tool_calls" : "stop" },
    ]) res.write("data: " + JSON.stringify({
      id: "chatcmpl-gen", object: "chat.completion.chunk", created: Math.floor(Date.now() / 1000),
      model: "studio", choices: [{ index: 0, ...choice }],
    }) + "\n\n");
    res.end("data: [DONE]\n\n");
  });
  await new Promise<void>(resolve => model.listen(0, "127.0.0.1", resolve));
  try {
    const address = model.address();
    if (!address || typeof address === "string") throw new Error("测试模型启动失败");
    const baseUrl = "http://127.0.0.1:" + address.port;
    await configuredMember(page, "assistant_gen_" + modes.indexOf(mode));
    await expect(await page.request.put("/api/settings/save", { data: { settings: { providers: [{
      id: "local", label: "测试模型", protocol: "openai-completions", apiUrl: baseUrl + "/v1",
      apiKey: "local-only", enabled: true, models: [{ id: "studio", label: "测试助手" }],
    }] } } })).toBeOK();
    const source = JSON.stringify({
      id: "sketch", label: "场景", baseUrl,
      endpoints: { image: { path: "/draw", b64Path: "images", body: {
        prompt: "{{prompt}}", n: "{{n}}", size: "{{size}}", ratio: "{{ratio}}",
      } }, video: { path: "/video", b64Path:"result", inputFormat:"mediaContent", body: { content:"{{mediaContent}}", duration: "{{duration}}", resolution: "{{resolution}}" } }, audio: { path: "/draw", body: { prompt: "{{prompt}}" } } },
      modelEndpoints: { trace: { path: "/trace", b64Path: "images", inputFormat: "modelVerseImage", body: { prompt: "{{prompt}}" } } },
      models: [
        { id: "trace", label: "描摹", type: "image", mode: ["singleImage"] },
        { id: "clip", label: "镜头", type: "video", mode: ["text", ["imageReference:1"]], durationResolutionMap:[{duration:[5,6],resolution:["720p"]}] },
        { id: "voice", label: "旁白", type: "audio", mode: ["text"] },
        { id: "v1", label: "绘图", type: "image", mode: ["text"], imageSizes: ["2K"], imageRatios: ["16:9"] }],
    });
    await expect(await page.request.post("/api/providers/media/add", { data: { source } })).toBeOK();
    const created = await page.request.post("/api/workspaces/projects", { data: { name: "分镜" } });
    const projectId = (await created.json()).data.id;
    const colleague = await configuredMember(peer, "assistant_peer_" + modes.indexOf(mode));
    await expect(await page.request.post("/api/workspaces/projects/" + projectId + "/members", {
      data: { username: colleague.username },
    })).toBeOK();
    const [sourceId] = await placeFixtures(page, projectId, "镜头.json", [await uploadFixture(page, projectId)], true);
    // 打开助手可以早于画布加载，输入的第一条指令也必须绑定到当前画布。
    let release!: () => void;
    const loaded = new Promise<void>(resolve => { release = resolve; });
    await page.route("**/api/workspaces/files/list?*", async route => {
      await loaded;
      await route.continue();
    }, { times: 1 });
    await page.goto("/#/workspace?projectId=" + projectId);
    const button = (name: string) => page.getByRole("button", { name, exact: true });
    await button("打开助手").click();
    const descriptions = ["雨夜列车驶入站台。", "少女撑伞等待。", "列车停稳后，她收伞走向车门。"];
    const read = async () => (await page.request.get("/api/workspaces/files/read", { params:{projectId,path:"镜头.json"} })).json();
    requested = {name:"draftScript",args:{text:descriptions.join("")}};
    await page.getByRole("textbox", {name:"消息",exact:true}).fill("写一个雨夜在车站等迟来列车的短剧，三镜头。");
    try { await expect(button("发送消息")).toBeDisabled(); } finally { release(); }
    await button("发送消息").click();
    await expect(button("确认剧本")).toBeEnabled({timeout:30000});
    expect(catalogs[0]).toContain("draftScript");
    expect(catalogs[0]).not.toContain("draftStoryboard");
    expect(catalogs[0]).not.toContain("arrangeStoryboard");
    await expect(page.getByRole("region",{name:"分镜清单"})).toHaveCount(0);
    expect(sent).toEqual([]);
    await button("编辑剧本").click();
    const edit = page.getByRole("textbox", {name:"编辑文本内容"});
    await expect(edit).toBeFocused();
    await edit.press("Control+End");
    await page.keyboard.insertText("站台响起汽笛。");
    await button("关闭编辑器").click();
    await expect(page.getByRole("region",{name:"剧本审核"})).toContainText("站台响起汽笛。");
    requested = {name:"draftStoryboard",args:{shots:descriptions.map(description => ({description,duration:5}))}};
    const approval = page.waitForRequest(r => r.url().endsWith("/api/agent") && r.method()==="POST");
    await button("确认剧本").click();
    const scriptApproval = (await approval).postDataJSON();
    const card = page.getByRole("region", {name:"分镜清单"});
    await expect(card).toBeVisible({ timeout:30000 });
    await expect(button("确认编排")).toBeEnabled();
    if (mode === "成功") {
      const stale = structuredClone(scriptApproval);
      stale.canvas.confirmedScript.revision = "999999";
      expect((await page.request.post("/api/agent",{data:stale})).ok()).toBe(false);
      expect((await peer.request.post("/api/agent",{data:scriptApproval})).ok()).toBe(false);
    }
    expect(prompts.at(-1)).toContain("站台响起汽笛。");
    expect(catalogs.at(-1)).toContain("draftStoryboard");
    const before = await read();
    expect(before.nodes[0].id).toEqual(sourceId);
    expect(before.nodes.slice(1).map((n:{type:string}) => n.type)).toEqual(["textNode"]);
    descriptions[1] = "中景，少女撑伞望向列车。";
    await card.getByLabel("镜头 2 描述").fill(descriptions[1]);
    await card.getByLabel("镜头 2 时长").fill("6");
    await button("上移镜头 2").click();
    await expect(card.getByLabel("镜头 1 描述")).toHaveValue(descriptions[1]);
    await button("下移镜头 1").click();
    await page.reload();
    await button("打开助手").click();
    await expect(card.getByLabel("镜头 2 描述")).toHaveValue(descriptions[1]);
    await expect(card.getByLabel("镜头 2 时长")).toHaveValue("6");
    await expect(button("开始全部生成")).toHaveCount(0);
    expect(sent).toHaveLength(0);
    requested = {name:"arrangeStoryboard",args:{shots:descriptions.map((prompt,index) => ({
      video:{providerId:"sketch",modelId:"clip",prompt,parameters:{resolution:"720p"}},
      ...(index === 1 && {image:{providerId:"sketch",modelId:"v1",prompt,parameters:{size:"2K",ratio:"16:9"}}}),
    }))}};
    const post = page.waitForRequest(r => r.url().endsWith("/api/agent") && r.method()==="POST");
    await button("确认编排").click();
    const confirmed = (await post).postDataJSON();
    expect(confirmed.canvas.confirmedStoryboard.shots[1]).toEqual({description:descriptions[1],duration:6});
    await expect(button("停止执行")).toBeHidden({timeout:30000});
    const doc = await read();
    await expect(page.getByText(/arrangeStoryboard · 失败/)).toHaveCount(0);
    expect(doc.nodes).toHaveLength(6);
    expect(doc.nodes.slice(2).map((n:{type:string})=>n.type)).toEqual(["videoNode","imageNode","videoNode","videoNode"]);
    expect(doc.nodes[4].data.parameters.duration).toBe(6);
    expect(doc.nodes[4].data.prompt).toContain(descriptions[1]);
    expect(doc.edges).toEqual([expect.objectContaining({source:doc.nodes[3].id,target:doc.nodes[4].id})]);
    for (const catalog of catalogs) {
      for (const tool of ["generateImage","generateVideo","generateAudio","generateStoryboard","generateMediaBatch",
        "composeVideo","subAgent","runPipeline","memory","memoryOperator"]) expect(catalog).not.toContain(tool);
    }
    expect(catalogs.at(-1)).toContain("arrangeStoryboard");
    for (const name of ["draftStoryboard", "writeCanvasText", "addNode", "nodeTools", "moveNodes", "renameNodes"]) {
      expect(catalogs.at(-1)).not.toContain(name);
    }
    expect(sent).toHaveLength(0);
    expect((await peer.request.post("/api/agent",{data:confirmed})).ok()).toBe(false);
    await page.reload();
    await expect(button("切换画布")).toContainText("镜头");
    expect((await read()).edges).toEqual(doc.edges);
    if (mode !== "手动") {
      await button("打开助手").click();
      const start = button("开始全部生成");
      await expect(start).toBeEnabled({timeout:20000});
      const intercept = mode === "回执丢失";
      if (intercept) {
        await page.route("**/api/ai/media/plans/*/start",async route => {
          const first = await route.fetch();
          expect(first.ok()).toBe(true);
          await route.abort("connectionreset");
        }, {times:1});
      }
      const reply = page.waitForRequest(r => r.url().endsWith("/start") && r.method() === "POST");
      await start.click();
      const receipt = await reply;
      const replay = receipt.postDataJSON();
      await expect(button("取消剩余任务")).toBeVisible({timeout:15000});
      if (intercept) await expect(page.getByRole("region",{name:"本次生成"}).getByRole("alert")).toHaveCount(0);
      expect((await peer.request.post(receipt.url(),{data:replay})).ok()).toBe(false);
      expect((await page.request.post(receipt.url(),{data:{...replay,nodeIds:["other"]}})).ok()).toBe(false);
      expect((await page.request.post(receipt.url(),{data:replay})).ok()).toBe(true);
      await expect.poll(() => sent.length,{timeout:25000}).toBe(3);
      expect(sent.slice().sort()).toEqual(["image","video","video"]);
      await page.reload();
      await button("打开助手").click();
      const progress = page.getByRole("region",{name:"本次生成"});
      await expect(progress).toContainText("等待上游");
      await expect(start).toHaveCount(0);
      if (mode === "取消上游") {
        const key = (await read()).nodes[3].data.generation.key;
        const query = await page.request.get("/api/ai/media/requests/"+key,{params:{projectId}});
        const taskId = (await query.json()).data.taskId;
        const cancelled = await page.request.post("/api/ai/media/tasks/"+taskId+"/cancel");
        expect((await cancelled.json()).data.status).toBe("cancelled");
      }
      if (mode === "等待中改稿") {
        const latest = await editableCanvas(page,projectId,"镜头.json");
        latest.doc.nodes[4].data.prompt += " 不得沿用旧授权";
        await latest.write(latest.doc);
      }
      if (mode === "取消剩余") {
        await button("取消剩余任务").click();
        await expect(progress).toContainText("已取消");
      }
      releaseImage();
      await expect(button("取消剩余任务")).toHaveCount(0,{timeout:35000});
      if (mode === "成功" || intercept) {
        expect(sent.at(-1)).toBe("dependent");
        expect(sent).toHaveLength(4);
        await expect(progress.getByText(/已完成/)).toHaveCount(4);
        const generated = await read();
        expect(generated.nodes[4].data.outputs?.video?.value?.url).toBeTruthy();
        if (mode === "成功") {
          await button("收起助手").click();
          await button("适应画布").click();
          await expect(page.getByText("已保存",{exact:true})).toBeVisible();
          // 从最下方开始多选，避免首个节点展开的创作面板遮挡下方节点。
          for (const name of ["镜头 3 视频","镜头 1 视频","镜头 2 视频"]) {
            await page.getByRole("heading",{name,exact:true}).click({modifiers:["Control"]});
          }
          await button("拼接视频").click({timeout:10000});
          const modal = dialog(page);
          const shot = (name:string) => modal.getByRole("button",{name,exact:true});
          await shot("镜头 3 视频").dragTo(shot("镜头 1 视频"));
          await shot("镜头 1 视频").click();
          await modal.getByRole("spinbutton",{name:/起点/}).fill("0.2");
          await shot("播放预览").click();
          await expect(modal.getByLabel("拼接预览")).toHaveJSProperty("paused",false);
          const posted = page.waitForResponse(r => new URL(r.url()).pathname === jobs && r.request().method()==="POST");
          await shot("开始拼接").click();
          const job = await completed({page,projectId}, (await (await posted).json()).data.id);
          await expect(await page.request.get("/api/asset-library/assets/"+job.outputAssetId+"/raw")).toBeOK();
          const exported = await read();
          expect(exported.nodes.slice(0,6)).toEqual(generated.nodes);
          expect(exported.nodes[6].data.origin).toBe("composed");
          expect(sent).toHaveLength(4);
        }
      } else {
        expect(sent).toHaveLength(3);
        await expect(progress).toContainText(mode === "取消剩余" ? "已取消" : "已跳过");
        expect((await read()).nodes[4].data.outputs?.video).toBeUndefined();
        if (mode === "上游失败" || mode === "取消上游") await expect(progress.getByText(/已完成/)).toHaveCount(2);
        if (mode === "等待中改稿") await expect(progress).toContainText("输入、权限或模型已变化");
      }
      return;
    }
    await button("快速搜索").click();
    await page.getByLabel("搜索画布节点").fill("镜头 2 视频");
    await page.keyboard.press("Enter");
    await expect(page.getByText(/等待输入/).first()).toBeVisible();
    await expect(button("生成")).toBeDisabled();
    await expect(page.getByLabel("创作提示词")).toBeEditable();
    await button("快速搜索").click();
    await page.getByLabel("搜索画布节点").fill("镜头 2 图片");
    await page.keyboard.press("Enter");
    const panel = page.getByRole("region",{name:"镜头 2 图片 图片提示词面板"});
    await expect(panel).toBeVisible({timeout:5000});
    await button("生成").click({timeout:5000});
    await expect.poll(() => sent.length,{timeout:30000}).toBe(1);
    await expect.poll(async () => (await read()).nodes[3].data.outputs?.image?.value?.url,{timeout:30000}).toBeTruthy();
    expect((await read()).nodes[4].data.outputs?.video).toBeUndefined();
    expect(sent).toHaveLength(1);
  } finally {
    releaseImage();
    await peer.close();
    model.close();
  }
});
