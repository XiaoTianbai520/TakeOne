import { waitForCompletedTask } from "../mediaTask";
import { chooseOption } from "./selection";
import { createServer } from "node:http";
import { expect, test, type Page } from "../browserTest";
import { editableCanvas } from "./canvasFixture";
import { configuredMember } from "./account";
import { placeFixtures, uploadFixture } from "./placement";

const button = (page: Page, name: string) => page.getByRole("button", { name, exact: true });

async function setup(page: Page, username: string) {
  await configuredMember(page, username);
  const projectId = (await (await page.request.post("/api/workspaces/projects", {data: {name: "山间"}})).json()).data.id;
  const source = await uploadFixture(page, projectId, "正面.png");
  const path = "山间.json";
  const ids = await placeFixtures(page, projectId, path, [source], true);
  const suffix = "?projectId=" + projectId + "&path=" + encodeURIComponent(path);
  const read = async () => (await page.request.get("/api/workspaces/files/read" + suffix)).json();
  const { writeStatus: write } = await editableCanvas(page, projectId, path);
  return { projectId, read, write, ids };
}

test("图片主体服务端校验草稿、图像来源和字段边界", async ({page}) => {
  const {read, write, ids} = await setup(page, "subject_api_89");
  const doc = await read();
  const file = doc.nodes[0].data.outputs.image.value;
  const subject = {category:"角色",description:"", images: [] as {sourceId:string;file:unknown}[]};
  const node = {id:"s",type:"subjectNode",position:{x:0,y:0},data:{label:"夏",subject}};
  doc.nodes.push(node);
  expect(await write(doc)).toBe(200);
  expect(await write({...doc,edges:[{id:"out",source:"s",target:ids[0],sourceHandle:"subject",targetHandle:"in"}]})).toBe(400);
  node.data.label = "";
  expect(await write(doc)).toBe(400);
  node.data.label = "夏".repeat(21);
  expect(await write(doc)).toBe(400);
  node.data.label = "夏".repeat(20);
  subject.description = "禾".repeat(1000);
  subject.images.push({sourceId:ids[0],file});
  doc.edges.push({id:"in",source:ids[0],target:"s",sourceHandle:"image",targetHandle:"in"});
  expect(await write(doc)).toBe(200);
  for (const patch of [{category:"自定义"}, {description:"禾".repeat(1001)}, {images:Array(5).fill(subject.images[0])}, {custom:{}}]) {
    expect(await write({...doc,nodes:[doc.nodes[0],{...node,data:{...node.data,subject:{...subject,...patch}}}]})).toBe(400);
  }
  expect(await write({...doc,edges:[]})).toBe(400);
  subject.images[0].file = {url:"https://example.invalid/private.png",mimeType:"image/png"};
  expect(await write(doc)).toBe(400);
  expect((await read()).nodes[1].data.subject.images[0].file).toEqual(file);
});

test("图片主体设置草稿、取消和上游节点", async ({page}) => {
  test.setTimeout(100000);
  const {projectId,read} = await setup(page,"subject_form_89");
  for (const title of ["侧面","背面","全身","三视图"]) await uploadFixture(page, projectId, title+".png");
  await page.goto("/#/workspace?projectId=" + projectId);
  await button(page,"添加主体节点").click();
  const saved = page.getByText("已保存", { exact: true });
  const nodes = page.locator(".react-flow__node");
  await expect(nodes).toHaveCount(2);
  await expect(saved).toBeVisible();
  await page.reload();
  await button(page,"添加素材").click();
  const name = page.getByRole("textbox",{name:"主体名称"});
  const description = page.getByRole("textbox",{name:"主体描述"});
  const save = button(page,"保存");
  await expect(save).toBeDisabled();
  await button(page,"+ 图片").click();
  await button(page,"我上传的").click();
  await button(page,"添加 侧面.png").click();
  await save.click();
  const sharing = page.getByRole("dialog",{name:"确认添加到画布"});
  await expect(sharing).toContainText("图片参考");
  await sharing.getByRole("button",{name:"取消",exact:true}).click();
  await button(page,"取消").click();
  await expect(nodes).toHaveCount(2);
  expect((await read()).edges).toHaveLength(0);
  await button(page,"添加素材").click();
  await button(page,"+ 图片").click();
  await button(page,"添加 正面").click();
  await name.fill("    ");
  await expect(save).toBeDisabled();
  await name.fill("夏");
  await expect(save).toBeEnabled();
  await name.fill("夏".repeat(21));
  await expect(save).toBeDisabled();
  await name.fill("  " + "夏".repeat(20) + "  ");
  await expect(save).toBeEnabled();
  await description.fill("禾".repeat(1001));
  await expect(save).toBeDisabled();
  await description.fill("禾".repeat(1000));
  await expect(save).toBeEnabled();
  for (const title of ["侧面","背面","全身"]) {
    await button(page,"+ 图片").click();
    await button(page,"我上传的").click();
    await button(page,"添加 "+title+".png").click();
  }
  await expect(button(page,"+ 图片")).toBeDisabled();
  await button(page,"设为主图 侧面.png").click();
  await page.screenshot({ path: ".tmp/react/subject-dark.png", animations: "disabled" });
  await save.click();
  await button(page,"确认分享并添加").click();
  await expect(nodes).toHaveCount(5);
  await expect(saved).toBeVisible();
  const doc = await read();
  const subject = doc.nodes[1];
  expect(subject.data.label).toEqual("夏".repeat(20));
  expect(subject.data.subject.description).toEqual("禾".repeat(1000));
  expect(subject.data.subject.images.map((ref:{sourceId:string})=>ref.sourceId))
    .toEqual([doc.nodes[2].id,doc.nodes[0].id,doc.nodes[3].id,doc.nodes[4].id]);
  expect(doc.edges).toHaveLength(4);
  for (const node of doc.nodes.slice(2)) expect(node.position.x).toBeLessThan(subject.position.x);
  await page.reload();
  await expect(nodes).toHaveCount(5);
  await button(page,"主体设置").click();
  await expect(page.getByRole("img",{name:"主图 侧面",exact:true})).toBeVisible();
  await button(page,"移除 侧面").click();
  await button(page,"取消").click();
  await expect(nodes).toHaveCount(5);
  await button(page,"复制 " + "夏".repeat(20)).click();
  await expect(nodes).toHaveCount(6);
  await expect(saved).toBeVisible();
  expect((await read()).edges).toHaveLength(8);
});

test("图片主体通过拖线固定已选生成图",async ({page}) => {
  test.setTimeout(90000);
  const {projectId, read, write} = await setup(page, "subject_drag_89");
  const pixel = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=";
  const provider = createServer((_, response) => {
    response.setHeader("Content-Type","application/json");
    response.end(JSON.stringify({images:[pixel]}));
  });
  await new Promise<void>(resolve => provider.listen(0,"127.0.0.1",resolve));
  try {
    const address = provider.address();
    if (!address || typeof address === "string") throw new Error("测试供应商启动失败");
    const source = JSON.stringify({
      id:"subject",label:"测试",baseUrl:"http://127.0.0.1:" + address.port,
      endpoints:{image:{path:"/create",b64Path:"images",body:{text:"{{prompt}}"}}},
      models:[{id:"v1",label:"图",type:"image"}],
    });
    await expect(await page.request.post("/api/providers/media/add",{data:{source}})).toBeOK();
    const idempotencyKey = crypto.randomUUID();
    await expect(await page.request.post("/api/ai/media/tasks",{data:{
      projectId, idempotencyKey, providerId:"subject",modelId:"v1",mediaType:"image",prompt:"侧脸",
    }})).toBeOK();
    const result = await waitForCompletedTask(page.request, { projectId, idempotencyKey });
    const asset = result.resultAssets[0];
    const doc = await read();
    doc.nodes.push({id:"gen",type:"imageGenerationNode",position:{x:90,y:300},data:{label:"侧脸",outputs:{
      image:{dataType:"IMAGE",value:{url:result.resultFiles[0],mimeType:asset.mimeType,assetId:asset.assetId}},
    }}});
    doc.nodes[0].position = {x:890,y:180};
    expect(await write(doc)).toBe(200);
    await page.setViewportSize({width:1280,height:720});
    await page.goto("/#/workspace?projectId=" + projectId);
    await button(page,"设置").click();
    await page.getByText("浅色",{exact:true}).click();
    await page.keyboard.press("Escape");
    await button(page,"添加主体节点").click();
    await expect(page.getByLabel("主体输出")).toHaveCount(0);
    const left = await page.getByLabel("侧脸输出").boundingBox();
    const right = await page.getByLabel("主体输入").boundingBox();
    await page.mouse.move(left!.x + 5,left!.y + 5);
    await page.mouse.down();
    await page.mouse.move(right!.x + 5,right!.y + 5,{steps:12});
    await page.mouse.up();
    await expect(page.getByLabel("主体输出")).toBeVisible();
    await expect(page.getByText("已保存", {exact:true})).toBeVisible();
    await expect.poll(() => page.getByRole("img",{name:"主体",exact:true})
      .evaluate((img:HTMLImageElement)=>img.naturalWidth)).toBe(1);
    const pinned = (await read()).nodes[2].data.subject.images[0];
    expect(pinned.file.url).toBe("assets/canvas-media/" + asset.assetId);
    await page.reload();
    await button(page,"主体设置").click();
    await expect(button(page,"保存")).toBeInViewport({ratio:1});
    await expect.poll(() => page.getByRole("img",{name:"主图 侧脸"}).evaluate((img:HTMLImageElement)=>img.naturalWidth)).toBe(1);
    await page.screenshot({path:".tmp/react/subject-light.png",animations:"disabled"});
    await button(page,"取消").click();
    // 已选产物仍由主体持有，再次生成只改变上游选中结果。
    await button(page,"编辑图片生成").click();
    await chooseOption(page, "生成模型", "图 · 测试");
    await page.getByRole("textbox",{name:"原始提示词"}).fill("回眸");
    await button(page,"生成图片").click();
    const replacement = async () => (await read()).nodes[1].data.outputs.image.value.assetId;
    await expect.poll(replacement).not.toBe(asset.assetId);
    await button(page,"关闭编辑").click();
    await expect(page.getByText("上游有新结果",{exact:true})).toBeVisible();
    await expect(page.locator("html")).toHaveAttribute("data-theme","light");
    await page.screenshot({path:".tmp/react/subject-update-light.png",animations:"disabled"});
    await button(page,"设置").click();
    await page.getByText("深色",{exact:true}).click();
    await page.keyboard.press("Escape");
    await expect(button(page,"更新")).toBeInViewport({ratio:1});
    await expect(page.locator("html")).toHaveAttribute("data-theme","dark");
    await page.screenshot({path:".tmp/react/subject-update-dark.png",animations:"disabled"});
    await button(page,"保留").click();
    await expect(page.getByText("上游有新结果",{exact:true})).toHaveCount(0);
    expect((await read()).nodes[2].data.subject.images[0]).toEqual(pinned);
    await page.reload();
    await expect(button(page,"更新")).toBeVisible();
    await expect(page.getByText("上游有新结果",{exact:true})).toHaveCount(0);
    await button(page,"更新").click();
    await expect(page.getByText("已保存",{exact:true})).toBeVisible();
    expect((await read()).nodes[2].data.subject.images[0].file.url).toBe("assets/canvas-media/" + await replacement());
    await button(page,"撤销").click();
    await expect(page.getByText("已保存",{exact:true})).toBeVisible();
    expect((await read()).nodes[2].data.subject.images[0]).toEqual(pinned);
  } finally {
    provider.closeAllConnections();
    provider.close();
  }
});

test("图片主体引用当前画布的截帧节点", async ({ page }) => {
  const { projectId, read, write } = await setup(page, "subject_frame_89");
  const frame = crypto.randomUUID();
  const path = "assets/" + frame + "/frame.png";
  const doc = await read();
  const file = (url: string) => page.request.get("/api/workspaces/files/read", { params: { projectId, path: url } });
  const bytes = await (await file(doc.nodes[0].data.outputs.image.value.url)).body();
  const created = await page.request.put("/api/workspaces/files/write", {
    params: { projectId, path, exclusive:true }, data: bytes, headers: {"Content-Type":"application/octet-stream"},
  });
  await expect(created).toBeOK();
  const { id: expectedFileId, revision: expectedRevision } = (await created.json()).data;
  doc.nodes.push({id:frame,type:"imageNode",position:{x:100,y:180},data:{label:"关键帧",outputs:{
    image:{dataType:"IMAGE",value:{url:path,mimeType:"image/png"}},
  }}});
  expect(await write(doc)).toBe(200);
  await page.goto("/#/workspace?projectId=" + projectId);
  await button(page,"添加主体节点").click();
  await button(page,"添加素材").click();
  await button(page,"+ 图片").click();
  await page.getByRole("textbox",{name:"筛选图片"}).fill("关键");
  await expect(button(page,"添加 正面")).toHaveCount(0);
  await button(page,"添加 关键帧").click();
  await button(page,"保存").click();
  await expect(page.getByText("已保存",{exact:true})).toBeVisible();
  const pinned = (await read()).nodes[2].data.subject.images[0];
  expect(pinned.sourceId).toBe(frame);
  expect(pinned.file.url).toMatch(/^assets\/canvas-media\//);
  await expect(await page.request.delete("/api/workspaces/files/remove", {
    data: { projectId, path, expectedFileId, expectedRevision },
  })).toBeOK();
  expect(await (await file(pinned.file.url)).body()).toEqual(bytes);
});
