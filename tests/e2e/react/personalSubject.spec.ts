import { readFileSync } from "node:fs";
import { expect, test } from "../browserTest";
import { configuredMember } from "./account";
import { placeFixtures, uploadFixture } from "./placement";

test("直接图片和音频独立存入个人库，跨文件夹改名后分享需确认，原画布保持不变", async ({ page }) => {
  test.setTimeout(120000);
  await configuredMember(page, "personal_subject_92");
  await page.setViewportSize({ width: 1280, height: 800 });
  const projectId = (await (await page.request.post("/api/workspaces/projects", { data: { name: "第一集" } })).json()).data.id;
  const path = "分镜.json";
  const read = async () => (await page.request.get("/api/workspaces/files/read", { params: {projectId, path} })).json();
  const list = async () => (await (await page.request.get("/api/asset-library/saved")).json()).data;
  const button = (name: string) => page.getByRole("button", { name, exact: true });
  const input = (name: string) => page.getByRole("textbox", { name, exact: true });
  const sample = readFileSync("tests/e2e/react/fixtures/tone-2.ogg");
  await placeFixtures(page, projectId, path, [
    await uploadFixture(page, projectId,"正面.png"), await uploadFixture(page, projectId,"侧面.png"),
    await uploadFixture(page, projectId,"声音.ogg",sample,"audio/ogg"),
  ], true);
  await page.goto("/#/workspace?projectId=" + projectId);
  const before = await read();
  await expect(button("添加主体节点")).toHaveCount(0);
  expect((await page.request.get("/api/asset-library/subjects")).status()).toBe(404);
  for (const node of before.nodes) {
    await page.getByRole("heading", { name: node.data.label, exact: true }).click();
    const saved = page.waitForResponse(r => r.url().endsWith("/api/asset-library/saved/from-canvas"));
    await button("保存").click();
    const receipt = await saved;
    expect(receipt.status()).toBe(200);
    const payload = receipt.request().postDataJSON();
    expect(payload).toMatchObject({ nodeId:node.id, canvas:{projectId,path},
      resultId:node.data.outputs[node.type.slice(0,-4)].value.resultId });
    const item = (await receipt.json()).data;
    expect(item.folderId).toBeNull();
    const replay = await page.request.post("/api/asset-library/saved/from-canvas", {data:payload});
    expect((await replay.json()).data).toEqual(item);
    await page.getByLabel("创作提示词").press("Escape");
  }
  expect((await list()).total).toBe(3);
  expect((await read()).nodes).toEqual(before.nodes);
  await button("素材库").click();
  await button("我保存的").click();
  await expect(button("主体")).toHaveCount(0);
  for (const [name, folder] of [["正面", "演员"], ["侧面", "衣橱"]]) {
    await button("查看 " + name).click();
    await button("移动或改名").click();
    await page.getByRole("dialog",{name:"移动或改名"}).getByRole("button",{name:"新建文件夹"}).click();
    await input("文件夹名称").fill(folder);
    await button("创建").click();
    await input("素材名称").fill("夏禾");
    await button("确认修改").click();
    await expect(page.getByRole("dialog",{name:"个人素材详情"})).toContainText(folder);
    await button("关闭详情").click();
  }
  await expect(button("查看 夏禾")).toHaveCount(2);
  await button("查看 声音").click();
  const detail = page.getByRole("dialog",{name:"个人素材详情"});
  await expect(detail.getByRole("slider",{name:"音频波形"})).toHaveAttribute("aria-disabled","false");
  await button("添加到画布").click();
  const plan = page.getByRole("dialog",{name:"确认添加到画布"});
  await expect(plan).toContainText("声音");
  await button("取消").click();
  expect((await read()).nodes).toEqual(before.nodes);
  await button("添加到画布").click();
  await button("确认分享并添加").click();
  await expect(plan).toHaveCount(0);
  const after = await read();
  expect(after.nodes.slice(0,-1)).toEqual(before.nodes);
  const copy = after.nodes.at(-1);
  expect(copy).toMatchObject({type:"audioNode",data:{label:"声音 1",prompt:"",mentions:[]}});
  expect(after.edges).toEqual(before.edges);
  const file = await page.request.get("/api/workspaces/files/read",{params:{projectId,path:copy.data.outputs.audio.value.url}});
  expect(await file.body()).toEqual(sample);
  expect((await (await page.request.get("/api/asset-library/generation-history")).json()).data.total).toBe(0);
});

test("个人视频移动和放入保留可播放的独立视频", async ({ page }) => {
  await configuredMember(page, "personal_video_92");
  const projectId = (await (await page.request.post("/api/workspaces/projects", { data: { name: "雨夜" } })).json()).data.id;
  const path = "雨夜.json";
  await placeFixtures(page, projectId, path, [
    await uploadFixture(page, projectId, "雨夜.webm", readFileSync("tests/e2e/react/fixtures/blue-2.webm"), "video/webm"),
  ], true);
  const button = (name: string) => page.getByRole("button", { name, exact: true });
  const detail = page.getByRole("dialog", {name:"个人素材详情"});
  await page.goto("/#/workspace?projectId=" + projectId);
  await page.getByRole("heading", {name:"雨夜",exact:true}).click();
  await button("保存").click();
  await expect(page.getByRole("toolbar",{name:"作品操作"}).getByText("已保存")).toBeVisible();
  await button("素材库").click();
  await button("我保存的").click();
  await button("查看 雨夜").click();
  await expect.poll(() => detail.locator("video").evaluate((v: HTMLVideoElement) => v.duration)).toBe(2);
  await button("移动或改名").click();
  await page.getByRole("dialog", { name:"移动或改名" }).getByRole("button", {name:"新建文件夹"}).click();
  await page.getByRole("textbox", {name:"文件夹名称"}).fill("场景");
  await button("创建").click();
  await page.getByRole("textbox", {name:"素材名称"}).fill("街灯");
  await button("确认修改").click();
  await expect(detail).toContainText("场景");
  await expect(detail).toContainText("街灯");
  await button("添加到画布").click();
  await expect(page.getByRole("dialog", {name:"确认添加到画布"})).toContainText("街灯");
  await button("确认分享并添加").click();
  await expect(page.getByLabel("画布",{exact:true}).getByRole("article")).toHaveCount(2);
  await page.reload();
  const copy = page.getByRole("group", { name:"街灯", exact:true });
  await expect.poll(() => copy.locator("video").evaluate((v: HTMLVideoElement) => v.duration)).toBe(2);
  const canvas = await (await page.request.get("/api/workspaces/files/read", { params: {projectId, path} })).json();
  expect(canvas.edges).toEqual([]);
  expect(canvas.nodes.at(-1)).toMatchObject({ type:"videoNode",data:{outputs:{video:{value:{mimeType:"video/webm",durationMs:2000}}}} });
  expect(canvas.nodes.at(-1).data).not.toHaveProperty("subject");
  await page.goto("/#/home?view=library&tab=uploads");
  await page.getByRole("checkbox", { name: "选择 雨夜.webm" }).check({ force: true });
  await button("保存到素材库").click();
  await button("确认保存").click();
  await button("我保存的").click();
  const search = page.getByLabel("搜索素材名称");
  await search.fill("街灯");
  await expect(button("查看 街灯")).toBeVisible();
  await expect(button("查看 雨夜.webm")).toHaveCount(0);
  await search.fill("不存在的素材");
  await expect(page.getByText("没有匹配的素材")).toBeVisible();
  await search.fill("街灯");
  await page.getByRole("checkbox", { name: "选择 街灯" }).check({ force: true });
  await search.fill("雨夜");
  await page.getByRole("checkbox", { name: "选择 雨夜.webm" }).check({ force: true });
  await search.clear();
  await button("查看 街灯").click();
  await button("关闭详情").click();
  await expect(page.getByRole("checkbox", { name: "选择 街灯" })).toBeChecked();
  await expect(page.getByRole("checkbox", { name: "选择 雨夜.webm" })).toBeChecked();
  await page.screenshot({ path: ".tmp/react/home-library-mixed.png", animations: "disabled" });
  await button("移至文件夹").click();
  await page.getByRole("dialog", { name:"移至文件夹" }).getByRole("button", { name:"新建文件夹" }).click();
  await page.getByLabel("文件夹名称").fill("混合收藏");
  await button("创建").click();
  await button("确认移动").click();
  await expect(page.getByRole("status")).toHaveText("已移动 2 项");
  await page.getByRole("button", { name: /筛选文件夹/ }).click();
  await page.getByRole("option", { name: "混合收藏" }).click();
  await expect(button("查看 街灯")).toBeVisible();
  await expect(button("查看 雨夜.webm")).toBeVisible();
  await page.screenshot({ path: ".tmp/react/home-library-moved.png", animations: "disabled" });
});
