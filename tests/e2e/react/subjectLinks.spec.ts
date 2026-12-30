import { readFileSync } from "node:fs";
import { expect, test, type Page } from "../browserTest";
import { configuredMember } from "./account";
import { editableCanvas } from "./canvasFixture";
import { placeFixtureReceipt, placeFixtures, uploadFixture } from "./placement";

const path = "夏日.json";
async function canvas(page: Page, account: string) {
  await configuredMember(page, account);
  const projectId = (await (await page.request.post("/api/workspaces/projects", { data: { name: "夏日" } })).json()).data.id;
  const read = async () => (await editableCanvas(page, projectId, path)).doc;
  return { projectId, read, open: () => page.goto("/#/workspace?projectId=" + projectId) };
}

test("定向换图保留独立副本，拒绝串用其他节点的结果身份，撤销仍能读到原图", async ({page}) => {
  const {projectId, read, open} = await canvas(page, "subject_undo_91");
  const original = await uploadFixture(page,projectId,"旧图.png");
  const next = await uploadFixture(page,projectId,"新图.png");
  const [source, other] = await placeFixtures(page,projectId,path,[original,next],true);
  const {doc,write,writeStatus} = await editableCanvas(page,projectId,path);
  const copied = structuredClone(doc.nodes[0]);
  copied.data.label = "旧图副本";
  copied.id = "copy";
  copied.position = {x:80,y:490};
  doc.nodes.push(copied);
  await write(doc);
  const invalid = structuredClone(doc);
  invalid.nodes[1].data.outputs = copied.data.outputs;
  expect(await writeStatus(invalid)).toBe(409);
  await placeFixtureReceipt(page, projectId, path, [next], false, source);
  const before = await read();
  expect(before.nodes[0].data.outputs).not.toEqual(copied.data.outputs);
  expect(before.nodes[1].id).toBe(other);
  expect(before.nodes[2]).toEqual(copied);
  await open();
  await page.getByRole("button",{name:"删除 旧图副本",exact:true}).click();
  await expect.poll(async()=> (await read()).nodes).toEqual(before.nodes.slice(0,2));
  await page.getByRole("button",{name:"撤销",exact:true}).click();
  await expect.poll(async()=> (await read()).nodes).toEqual(before.nodes);
  await page.reload();
  await expect(page.getByRole("img",{name:"旧图副本",exact:true})).toHaveJSProperty("naturalWidth",1);
});

for (const video of [false,true]) test("断线仅移除该目标的重复提及，删除、撤销、重连保留普通文字和其他参考 · "+(video?"视频":"图片"),async ({page})=>{
  const {projectId,read,open} = await canvas(page,"links_130_"+Number(video));
  const upload = video
    ? await uploadFixture(page,projectId,"夏禾.webm",readFileSync("tests/e2e/react/fixtures/blue-2.webm"),"video/webm")
    : await uploadFixture(page,projectId,"夏禾.png");
  const [source,station] = await placeFixtures(page,projectId,path,[upload,await uploadFixture(page,projectId,"车站.png")],true);
  const {doc,write} = await editableCanvas(page,projectId,path);
  doc.viewport = {x:0,y:0,zoom:1};
  doc.nodes[0].position = {x:100,y:135};
  doc.nodes[1].position = {x:100,y:540};
  const prompt = "🌿 @夏禾\n与@车站！@夏禾 夏禾";
  for (const [index,id] of ["shot1","shot2"].entries()) {
    doc.nodes.push({id,type:"videoNode",position:{x:860,y:140+390*index},width:304,height:178,
      data:{label:index?"远景":"特写",parameters:{},prompt,mentions:[
        {sourceId:source,start:3,end:6},{sourceId:station,start:8,end:11},{sourceId:source,start:12,end:15},
      ]}});
    for (const ref of [source,station]) doc.edges.push({id:ref+"-"+id,source:ref,target:id});
  }
  await write(doc);
  await open();
  const button = (name:string) => page.getByRole("button",{name,exact:true});
  const edge = page.getByLabel("夏禾 → 特写",{exact:true});
  const assertDetached = (node:{data:object}) => expect(node.data).toEqual({label:"特写",parameters:{},
    prompt:"🌿 \n与@车站！ 夏禾",mentions:[{sourceId:station,start:5,end:8}]});
  const undo = async () => {
    await button("撤销").click();
    await expect.poll(read).toMatchObject({nodes:doc.nodes,edges:doc.edges});
    await expect(edge).toBeVisible();
  };
  await page.getByRole("heading",{name:"特写",exact:true}).click();
  await button("移除参考 夏禾").click();
  await expect(edge).toHaveCount(0);
  await page.getByLabel("创作提示词").press("Escape");
  await expect.poll(async()=> (await read()).edges).toEqual(doc.edges.filter((e:{source:string;target:string})=>e.source!==source||e.target!=="shot1"));
  const detached = await read();
  assertDetached(detached.nodes[2]);
  expect(detached.nodes[3]).toEqual(doc.nodes[3]);
  expect(detached.nodes.slice(0,2)).toEqual(doc.nodes.slice(0,2));
  await undo();
  await button("删除 夏禾").click();
  await expect.poll(async()=> (await read()).nodes.length).toBe(3);
  const removed = await read();
  assertDetached(removed.nodes[1]);
  expect(removed.nodes[2].data).toEqual({...removed.nodes[1].data,label:"远景"});
  expect(removed.edges).toEqual(doc.edges.filter((e:{source:string})=>e.source===station));
  await undo();
  await page.getByRole("heading",{name:"特写",exact:true}).click();
  await button("移除参考 夏禾").click();
  await button("添加参考").click();
  await button((video?"视频":"图片")+" · 夏禾").click();
  await expect(edge).toBeVisible();
  await page.getByLabel("创作提示词").press("Escape");
  await expect(page.getByText("已保存",{exact:true})).toBeVisible();
  const rebound = await read();
  expect(rebound.edges).toHaveLength(4);
  expect(rebound.nodes[3]).toEqual(doc.nodes[3]);
  expect(rebound.nodes[2].data).toEqual({label:"特写",parameters:{},
    prompt:"🌿 \n与@车站！ 夏禾@夏禾",mentions:[
      {sourceId:station,start:5,end:8},{sourceId:source,start:12,end:15},
    ]});
  await page.reload();
  await expect(edge).toBeVisible();
  await expect(page.getByLabel("夏禾 → 远景",{exact:true})).toBeVisible();
  await expect(page.getByLabel("车站 → 特写",{exact:true})).toBeVisible();
  await expect(page.getByLabel("车站 → 远景",{exact:true})).toBeVisible();
});
