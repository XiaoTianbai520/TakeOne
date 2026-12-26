import { readFileSync } from "node:fs";
import { expect, test, type Page } from "@playwright/test";
import { configuredMember } from "./account";
import { placeFixtures, uploadFixture } from "./placement";

async function canvas(page: Page, account: string) {
  await configuredMember(page, account);
  const projectId = (await (await page.request.post("/api/workspaces/projects", { data: { name: "夏日" } })).json()).data.id;
  const params = { projectId, path: "夏日.json" };
  const read = async () => (await page.request.get("/api/workspaces/files/read", { params })).json();
  const write = (data: object, path = params.path) => page.request.put("/api/workspaces/files/write", {
    params: {projectId,path}, data: Buffer.from(JSON.stringify(data)), headers: { "Content-Type": "application/octet-stream" },
  });
  const place = async (sources: {id: string; version: number}[]) => {
    await placeFixtures(page, projectId, params.path, sources, true);
    return read();
  };
  return { projectId, read, write, place, open: () => page.goto("/#/workspace?projectId=" + projectId) };
}

function connect(source: string, target: string, sourceHandle = "subject") {
  return { id: source + "-" + target, source, target, sourceHandle, targetHandle: "in" };
}

test("主体断连后可撤销恢复上游已换下的固定产物，仅接受原来源", async ({page}) => {
  const { projectId, place, write, read } = await canvas(page, "subject_undo_91");
  const doc = await place([await uploadFixture(page, projectId, "旧图.png"), await uploadFixture(page, projectId, "新图.png")]);
  const [source, other] = doc.nodes;
  const ref = { sourceId: source.id, file: source.data.outputs.image.value };
  const subject = { category: "角色", description: "夏日", images: [ref] };
  doc.nodes.push({id:"xia",type:"subjectNode",position:{x:500,y:150},data:{label:"夏禾", subject}});
  doc.edges = [connect(source.id, "xia", "image")];
  await expect(await write(doc)).toBeOK();
  source.data.outputs = other.data.outputs;
  await expect(await write(doc)).toBeOK();
  const before = await read();
  const target = "副本.json";
  await expect(await page.request.post("/api/workspaces/files/copy", {
    data: {projectId, path:"夏日.json", target},
  })).toBeOK();
  subject.images = [];
  doc.edges = [];
  await expect(await write(doc, target)).toBeOK();
  await expect(await write(before, target)).toBeOK();
  await expect(await write(doc)).toBeOK();
  ref.sourceId = other.id;
  subject.images = [ref];
  doc.edges = [connect(other.id, "xia", "image")];
  expect((await write(doc)).status()).toBe(400);
  await expect(await write(before)).toBeOK();
  expect((await read()).nodes[2].data.subject).toEqual(before.nodes[2].data.subject);
});

const button = (page: Page, name: string) => page.getByRole("button", {name, exact:true});
const mention = (sourceId: string, start: number) => ({sourceId, start, end: start + 3});
const saved = (page: Page) => expect(page.getByText("已保存", {exact:true})).toBeVisible();

async function scene(page: Page, video: boolean, shared = false) {
  const { projectId, place, read, write, open } = await canvas(page, shared ? "subject_shared_91" : video ? "subject_video_91" : "subject_image_91");
  const sources = [await uploadFixture(page, projectId, "站台.png")];
  const fixture = (name: string) => readFileSync("tests/e2e/react/fixtures/" + name);
  if (video) {
    sources.push(await uploadFixture(page, projectId, "片段.webm", fixture("blue-2.webm"), "video/webm"));
  } else {
    sources.push(await uploadFixture(page, projectId, "正面.png"),
      await uploadFixture(page, projectId, "侧面.png"),
      await uploadFixture(page, projectId, "音色.ogg", fixture("tone-2.ogg"), "audio/ogg"));
  }
  const doc = await place(sources);
  const input = (index: number, target: string, kind = "image") => {
    const source = doc.nodes[index];
    source.position = {x:100, y:[735, 65, 285, 505][index]};
    doc.edges.push(connect(source.id, target, kind));
    const {url, mimeType} = source.data.outputs[kind].value;
    return {sourceId: source.id, file: {url, mimeType}};
  };
  const station = {category:"场景",description:"",images:[input(0,"station")]};
  const refs = video ? {images:[], video:input(1,"xia","video")}
    : {images:[input(1,"xia"), input(2,"xia")], voice:input(3,"xia","audio")};
  const subject = {category:"角色", description:"蓝裙", ...refs};
  doc.nodes.push(
    {id:"station",type:"subjectNode",position:{x:620,y:590},data:{label:"车站",subject:station}},
    {id:"xia",type:"subjectNode",position:{x:620,y:180},data:{label:"夏禾",subject}},
    {id:"shot1",type:"videoGenerationNode",position:{x:1140,y:110},data:{
      label:"远景", prompt:"🌿 @夏禾\n@夏禾与@夏禾！", mentions:[mention("xia",7),mention("xia",11)],
      generation:{owner:987654,key:"locked"},
    }},
    {id:"shot2",type:"videoGenerationNode",position:{x:1140,y:500},data:{
      label:"特写", prompt:"转向@夏禾，@车站", mentions:[mention("xia",2),mention("station",6)],
    }}
  );
  doc.edges.push(connect("xia","shot1"),connect("xia","shot2"),connect("station","shot2"));
  if (shared) {
    station.images.push(input(1, "station"));
    const copy = {category:"风格",description:"复古",images:[input(1,"style")]};
    doc.nodes.push({id:"style",type:"subjectNode",position:{x:620,y:900},data:{label:"夏天",subject:copy}});
    const shot = doc.nodes.find((node:{id:string}) => node.id === "shot1");
    shot.data.mentions.push(mention("style", shot.data.prompt.length));
    shot.data.prompt += "@夏天";
    doc.edges.push(connect("style","shot1"));
  }
  await expect(await write(doc)).toBeOK();
  await open();
  await expect(page.getByLabel("夏禾输出")).toBeVisible();
  const before = await read();
  async function restore() {
    await button(page,"撤销").click();
    await saved(page);
    const after = await read();
    expect(after.nodes).toEqual(before.nodes);
    expect(after.edges).toEqual(before.edges);
  }
  async function unlink(name: string, keyboard: boolean) {
    const edge = page.getByLabel(name, {exact:true});
    await edge.locator("path.react-flow__edge-interaction").click();
    if (keyboard) await page.keyboard.press("Delete");
    else await button(page,"断开连线").click();
    await expect(edge).toHaveCount(0);
    await saved(page);
    return read();
  }
  return { before, read, restore, unlink, station, subject };
}

function checkShots(nodes: {id:string;data:object}[]) {
  expect(nodes.find(n => n.id === "shot1")!.data).toEqual({
    label:"远景", prompt:"🌿 @夏禾\n与！", mentions:[], generation:{owner:987654,key:"locked"},
  });
  expect(nodes.find(n => n.id === "shot2")!.data).toEqual({
    label:"特写",prompt:"转向，@车站",mentions:[mention("station",3)],
  });
}

for (const video of [false, true]) test("主体断连与撤销保留车站和手写文字 · " + (video ? "单视频两出" : "三入两出"), async ({page}) => {
  test.setTimeout(90000);
  const {before, read, unlink, restore, station, subject} = await scene(page, video);
  const input = video ? "片段" : "正面";
  const remaining = before.edges.filter((edge:{source:string;target:string}) => edge.target !== "xia" && edge.source !== "xia");
  expect(before.edges.length - remaining.length).toBe(video ? 3 : 5);
  function draft(doc: typeof before) {
    expect(doc.edges).toEqual(remaining);
    expect(doc.nodes.at(-3).data).toEqual({label:"夏禾",subject:{category:"角色",description:"蓝裙",images:[]}});
    expect(doc.nodes.at(-4).data.subject).toEqual(station);
    checkShots(doc.nodes);
  }
  for (const key of [false,true]) {
    const doc = await unlink(input + " → 夏禾", key);
    expect(doc.nodes).toHaveLength(before.nodes.length);
    draft(doc);
    await expect(page.getByLabel("夏禾输出")).toHaveCount(0);
    await restore();
  }
  await button(page,"删除 " + input).click();
  await saved(page);
  const removed = await read();
  draft(removed);
  expect(removed.nodes).toHaveLength(before.nodes.length - 1);
  await restore();

  if (!video) {
    for (const title of ["侧面","音色"]) {
      const doc = await unlink(title + " → 夏禾", true);
      expect(doc.edges).toHaveLength(before.edges.length - 1);
      const refs = doc.nodes.at(-3).data.subject;
      expect(refs.images).toEqual(title === "侧面" ? subject.images.slice(0,1) : subject.images);
      expect(refs.voice).toEqual(title === "音色" ? undefined : subject.voice);
      expect(doc.nodes.slice(-2)).toEqual(before.nodes.slice(-2));
      await restore();
    }
    const doc = await unlink("夏禾 → 远景", false);
    expect(doc.edges).toHaveLength(before.edges.length - 1);
    expect(doc.nodes.at(-2).data.prompt).toEqual("🌿 @夏禾\n与！");
    expect(doc.nodes.at(-1)).toEqual(before.nodes.at(-1));
    await restore();
    await button(page,"删除 夏禾").click();
    await saved(page);
    const deleted = await read();
    expect(deleted.nodes).toHaveLength(before.nodes.length - 1);
    expect(deleted.edges).toEqual(remaining);
    checkShots(deleted.nodes);
    await restore();
  }
  await unlink(input + " → 夏禾", true);
  async function drag(from: string, to: string) {
    const start = (await page.getByLabel(from + "输出").boundingBox())!;
    const end = (await page.getByLabel(to + "输入").boundingBox())!;
    await page.mouse.move(start.x + 5,start.y + 5);
    await page.mouse.down();
    await page.mouse.move(end.x + 5,end.y + 5,{steps:14});
    await page.mouse.up();
  }
  await drag(input, "夏禾");
  await expect(page.getByLabel("夏禾输出")).toBeVisible();
  await saved(page);
  const reconnected = await read();
  expect(reconnected.edges).toHaveLength(remaining.length + 1);
  checkShots(reconnected.nodes);
  await drag("夏禾", "特写");
  await expect(page.getByLabel("夏禾 → 特写",{exact:true})).toBeVisible();
  await saved(page);
  expect((await read()).nodes.at(-1).data).toEqual({
    label:"特写",prompt:"转向，@车站@夏禾",mentions:[mention("station",3),mention("xia",6)],
  });
});

test("主体断连删除共用主图，其他主体仅失去辅助图", async ({page}) => {
  const {before, read, restore} = await scene(page, false, true);
  await page.getByRole("heading",{name:"正面",exact:true}).click();
  await expect(page.getByRole("group",{name:"正面",exact:true})).toHaveClass(/selected/);
  await page.keyboard.press("Delete");
  await expect(page.getByLabel("正面输出")).toHaveCount(0);
  await saved(page);
  const after = await read();
  expect(after.nodes).toHaveLength(before.nodes.length - 1);
  const subject = (id:string) => after.nodes.find((node:{id:string}) => node.id === id).data.subject;
  expect(subject("xia")).toEqual({category:"角色",description:"蓝裙",images:[]});
  expect(subject("style")).toEqual({category:"风格",description:"复古",images:[]});
  expect(subject("station").images).toEqual([before.nodes[4].data.subject.images[0]]);
  expect(after.edges).toEqual(expect.arrayContaining([
    connect(before.nodes[0].id, "station", "image"),connect("station", "shot2"),
  ]));
  expect(after.edges).toHaveLength(2);
  checkShots(after.nodes);
  await restore();
});
