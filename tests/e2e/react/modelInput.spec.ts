import { chooseOption } from "./selection";
import { expect, test } from "@playwright/test";
import { dressScene, recordingProvider } from "./modelInput";

test("主体模型输入逐项对应真实请求，保留固定图片、重复提及与不同主体", async ({page}) => {
  const provider = await recordingProvider();
  try {
    await dressScene(page, "subject_input_93", provider.baseUrl);
    await page.getByRole("button",{name:"编辑图片生成"}).click();
    await chooseOption(page, "生成模型", "水彩 · 画室");
    const preview = page.getByLabel("模型收到的文字");
    await expect(preview).toBeHidden();
    await page.getByText("模型输入预览").click();
    const text = "插画 夏禾（图 1、图 2，短发）穿青衣（图 3、图 4），夏禾（图 1、图 2，短发）回眸";
    await expect(preview).toHaveText(text + " · 1:1", {timeout:6000});
    await chooseOption(page, "画面比例", "4:3");
    await expect(preview).toHaveText(text + " · 4:3");
    const images = [];
    for (const name of ["图 1 · 夏禾 · 主图", "图 2 · 夏禾 · 辅助图 1", "图 3 · 青衣 · 主图", "图 4 · 青衣 · 辅助图 1"]) {
      const image = page.getByRole("img", {name});
      await expect(image).toBeVisible();
      images.push(await image.evaluate(async (img:HTMLImageElement) => {
        const bytes = await (await fetch(img.src)).arrayBuffer();
        return "data:image/png;base64," + btoa(String.fromCharCode(...new Uint8Array(bytes)));
      }));
    }
    expect(images[0]).not.toBe(images[1]);
    expect(images).toEqual([images[0],images[1],images[1],images[0]]);
    expect(provider.requests).toHaveLength(0);
    await page.screenshot({path:".tmp/react/model-input.png",animations:"disabled"});
    await page.getByRole("button",{name:"生成图片",exact:true}).click();
    await expect.poll(() => provider.requests).toEqual([{prompt:text + " · 4:3",images,ratio:"4:3",n:1}]);
  } finally { provider.close(); }
});

test("主体模型输入超过三张上限时保留四图、说明来源且无法少传", async ({page}) => {
  const provider = await recordingProvider();
  try {
    const { read, prompt } = await dressScene(page,"subject_limit_93",provider.baseUrl);
    await page.getByRole("button",{name:"编辑图片生成"}).click();
    const response = page.waitForResponse(r => r.url().endsWith("/api/ai/media/preview"));
    await chooseOption(page, "生成模型", "速写 · 画室");
    await page.getByText("模型输入预览").click();
    const preview = await response;
    const body = preview.request().postDataJSON();
    const { fields, problem } = (await preview.json()).data;
    expect(problem).toMatch(/夏禾.*2.*青衣.*2.*4.*3/);
    await expect(page.getByRole("alert")).toHaveText(problem);
    await expect(page.getByRole("button",{name:"生成图片",exact:true})).toBeDisabled();
    await expect(page.getByLabel("原始提示词")).toHaveValue(prompt);
    expect((await read()).nodes.at(-1).data.mentions).toHaveLength(3);
    expect(fields.images).toHaveLength(4);
    for (const images of [fields.images,fields.images.slice(0,3)]) {
      const submit = await page.request.post("/api/ai/media/tasks",{
        data:{...body,...fields,images,idempotencyKey:crypto.randomUUID()},
      });
      expect(submit.status()).toBe(400);
    }
    expect(provider.requests).toHaveLength(0);
  } finally { provider.close(); }
});

test("主体模型输入支持整份导入且使用副本身份", async ({page}) => {
  const provider = await recordingProvider();
  try {
    const { projectId, path, read, write } = await dressScene(page,"subject_embed_93",provider.baseUrl);
    const snapshot = async () => (await (await page.request.get("/api/workspaces/files/read",{
      params:{projectId,path,snapshot:true},
    })).json()).data.revision;
    const expectedFileId = (await (await page.request.get("/api/workspaces/files/stat",{params:{projectId,path}})).json()).data.id;
    const expectedUserId = (await (await page.request.get("/api/auth/me")).json()).data.id;
    const saved = await page.request.post("/api/asset-library/subjects", {data:{
      projectId,path,nodeId:"xia",expectedUserId,expectedFileId,expectedRevision:await snapshot(),folderId:"root",name:"小夏",
    }});
    await expect(saved).toBeOK();
    const { id, version } = (await saved.json()).data;
    const url = "/api/asset-library/placements";
    const plan = await page.request.post(url+"/prepare",{data:{
      projectId,path,create:false,expectedFileId,expectedRevision:await snapshot(),sources:[],savedSubject:{id,version},idempotencyKey:crypto.randomUUID(),
    }});
    await expect(plan).toBeOK();
    await expect(await page.request.post(url,{data:{token:(await plan.json()).data.token,confirm:true}})).toBeOK();
    const doc = await read();
    const copy = doc.nodes.at(-1);
    expect(copy.data.subject.images[0].sourceId).toBeUndefined();
    doc.nodes.push({id:"second",type:"imageGenerationNode",position:{x:1000,y:480},data:{
      label:"第二幕",model:JSON.stringify(["atelier","sketch"]),prompt:"@小夏",
      mentions:[{sourceId:copy.id,start:0,end:3}],ratio:"1:1",n:1,
    }});
    doc.edges.push({id:"second-in",source:copy.id,target:"second",sourceHandle:"subject",targetHandle:"in"});
    await write(doc);
    const request = {projectId,mediaType:"image",providerId:"atelier",modelId:"sketch",ratio:"1:1",n:1,
      canvasInput:{path,nodeId:"second",revision:await snapshot()}};
    const result = await page.request.post("/api/ai/media/preview",{data:request});
    await expect(result).toBeOK();
    const preview = (await result.json()).data;
    expect(preview.fields.mode).toEqual(["imageReference:3"]);
    expect(preview.text).toBe("插画 小夏（图 1、图 2，短发） · 1:1");
    expect(preview.images).toEqual(copy.data.subject.images.map(({file}: {file:object}, i:number) =>
      ({sourceId:copy.id,name:"小夏",role:i ? "辅助图 1":"主图",file})));
    expect(provider.requests).toHaveLength(0);
    await expect(await page.request.post("/api/ai/media/tasks",{
      data:{...request,...preview.fields,idempotencyKey:crypto.randomUUID()},
    })).toBeOK();
    await expect.poll(() => provider.requests).toHaveLength(1);
    expect(provider.requests[0]).toEqual({prompt:preview.text,ratio:"1:1",n:1,images:[expect.any(String),expect.any(String)]});
  } finally { provider.close(); }
});

test("分镜编排三组待输入镜头接入同一剪辑器，局部改第二镜不影响其他镜头与正文且零提交", async ({ page }) => {
  const provider = await recordingProvider();
  try {
    const { projectId, write, read } = await dressScene(page, "storyboard_three_116", provider.baseUrl);
    const scene = {
      toonflowCanvas: true,
      viewport: { x: 0, y: 0, zoom: 0.7 },
      nodes: [
        { id: "script", type: "textNode", position: { x: 40, y: 120 }, data: { label: "分镜脚本" } },
        { id: "cut", type: "videoEditorNode", position: { x: 1120, y: 160 }, data: { label: "第 1 集剪辑器" } },
        ...[1, 2, 3].flatMap(n => [
          {
            id: `img-${n}`,
            type: "imageGenerationNode",
            position: { x: 380, y: (n - 1) * 280 },
            data: { label: `镜头 0${n} 图片`, shotNumber: `0${n}`, prompt: `海面 0${n}`, mentions: [], fileInputs: [] },
          },
          {
            id: `vid-${n}`,
            type: "videoGenerationNode",
            position: { x: 740, y: (n - 1) * 280 },
            data: {
              label: `镜头 0${n} 视频`,
              shotNumber: `0${n}`,
              prompt: `推镜 0${n}`,
              mentions: [],
              fileInputs: [{ sourceId: `img-${n}`, role: "参考图" }],
            },
          },
        ]),
      ],
      edges: [1, 2, 3].flatMap(n => [
        { id: `e-iv-${n}`, source: `img-${n}`, target: `vid-${n}`, sourceHandle: "image", targetHandle: "in" },
        { id: `e-vc-${n}`, source: `vid-${n}`, target: "cut", sourceHandle: "video", targetHandle: "in" },
      ]),
    };
    await write(scene);
    await page.setViewportSize({ width: 1440, height: 900 });
    await page.goto("/#/workspace?projectId=" + projectId);

    for (const n of [1, 2, 3]) {
      await expect(page.getByRole("heading", { name: `镜头 0${n} 图片`, exact: true })).toBeVisible();
      await expect(page.getByRole("heading", { name: `镜头 0${n} 视频`, exact: true })).toBeVisible();
    }
    await expect(page.getByText("生成中")).toHaveCount(0);
    await expect(page.getByText("等待输入").first()).toBeVisible();

    await page.getByRole("heading", { name: "镜头 02 视频", exact: true }).click();
    const panel = page.getByRole("region", { name: "镜头 02 视频 视频提示词面板" });
    await expect(panel).toBeVisible();
    await expect(panel.getByRole("button", { name: "提交视频生成" })).toBeDisabled();
    await panel.getByRole("textbox", { name: "视频提示词" }).fill("改为航拍俯冲 02");
    await expect(page.getByText("已保存", { exact: true })).toBeVisible();

    await page.reload();
    const saved = await read();
    expect(saved.nodes.find((n: { id: string }) => n.id === "vid-1").data.prompt).toBe("推镜 01");
    expect(saved.nodes.find((n: { id: string }) => n.id === "vid-2").data.prompt).toBe("改为航拍俯冲 02");
    expect(saved.nodes.find((n: { id: string }) => n.id === "vid-3").data.prompt).toBe("推镜 03");
    expect(saved.nodes.find((n: { id: string }) => n.id === "script").data.label).toBe("分镜脚本");
    expect(provider.requests).toHaveLength(0);
  } finally {
    provider.close();
  }
});
