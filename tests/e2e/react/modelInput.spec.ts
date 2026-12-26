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
