import { editableCanvas } from "./canvasFixture";
import { chooseOption } from "./selection";
import { createServer } from "node:http";
import { expect, test, type Page } from "../browserTest";
import { configuredMember } from "./account";
import { placeFixtures, uploadFixture } from "./placement";

async function prepare(page: Page, account: string, source?: string) {
  await configuredMember(page, account);
  if (source) await expect(await page.request.post("/api/providers/media/add", { data:{source} })).toBeOK();
  const created = await page.request.post("/api/workspaces/projects", { data: { name: "分镜" } });
  const id = (await created.json()).data.id;
  const asset = await uploadFixture(page, id);
  await placeFixtures(page, id, "分镜.json", [asset], true);
  await page.goto("/#/workspace?projectId=" + id);
  const button = (name: string) => page.getByRole("button", { name, exact: true });
  await button("添加图片节点").click();
  const prompt = page.getByRole("textbox",{name:"创作提示词"});
  async function mention() {
    await prompt.press("@");
    await button("图片 · 夏禾").click({timeout:5000});
  }
  return { id, button, prompt, mention };
}

test("画布提及仅绑定所选副本，保留粘贴、同名手写文字和重复提及位置", async ({page}) => {
  const {button, prompt, mention} = await prepare(page, "mentions_88");
  await page.context().grantPermissions(["clipboard-read","clipboard-write"]);
  const text = "🌙 @夏禾\n图片1 夏禾";
  await page.evaluate(value => navigator.clipboard.writeText(value), text);
  await prompt.press("Control+v");
  await expect(prompt).toHaveValue(text);
  await expect(button("图片 · 夏禾")).toHaveCount(0);
  await mention();
  await page.keyboard.insertText("和");
  await mention();
  await expect(prompt).toHaveValue(text+"@夏禾和@夏禾");
  const bound = button("移除参考 夏禾");
  await expect(bound).toHaveCount(1);
  await expect(bound.locator("img")).toHaveJSProperty("naturalWidth", 1);
  await page.getByLabel("创作提示词").press("Escape");
  const saved = () => expect(page.getByText("已保存",{exact:true})).toBeVisible();
  await saved();
  await page.reload();
  const edge = page.getByLabel("夏禾 → 图片",{exact:true});
  await expect(edge).toHaveCount(1);
  await button("重命名 夏禾").click();
  await page.getByLabel("资产名称").fill("青禾子");
  await button("确定").click();
  await page.getByRole("heading",{name:"图片",exact:true}).click();
  const renamed = text+"@青禾子和@青禾子";
  await expect(prompt).toHaveValue(renamed);
  await prompt.focus();
  await prompt.press("Control+End");
  await prompt.press("Backspace");
  await expect(prompt).toHaveValue(text+"@青禾子和");
  await page.getByLabel("创作提示词").press("Escape");
  await expect(page.getByLabel("青禾子 → 图片",{exact:true})).toHaveCount(1);
  await page.getByRole("heading",{name:"图片",exact:true}).click();
  await prompt.press("Control+End");
  await prompt.press("ArrowLeft");
  await prompt.press("Backspace");
  await expect(prompt).toHaveValue(text+"和");
  await page.getByLabel("创作提示词").press("Escape");
  await expect(page.getByLabel("青禾子 → 图片",{exact:true})).toHaveCount(0);
  await button("撤销").click();
  await button("撤销").click();
  await button("删除 青禾子").click();
  await page.getByRole("heading",{name:"图片",exact:true}).click();
  await expect(prompt).toHaveValue(text+"和");
  await page.getByLabel("创作提示词").press("Escape");
  await button("撤销").click();
  await page.getByRole("heading",{name:"图片",exact:true}).click();
  await expect(prompt).toHaveValue(renamed);
});

test("画布提及的图片预览、供应商实际请求和历史原文", async ({page}) => {
  const calls: unknown[] = [];
  const pixel = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=";
  const provider = createServer(async (req,res) => {
    let raw = "";
    for await (const part of req) raw += part;
    calls.push(JSON.parse(raw));
    res.setHeader("Content-Type","application/json");
    res.end(JSON.stringify({images:[pixel]}));
  });
  await new Promise<void>(resolve => provider.listen(0,"127.0.0.1",resolve));
  try {
    const address = provider.address();
    if (!address || typeof address === "string") throw new Error("测试供应商启动失败");
    const {button, prompt, mention} = await prepare(page,"mentions_image_88",JSON.stringify({
      id:"sketch", label:"画册", baseUrl:"http://127.0.0.1:"+address.port,
      endpoints:{ image:{ path:"/create",b64Path:"images", inputFormat:"modelVerseImage",body:{prompt:"{{prompt}}"} } },
      models:[{id:"v1", label:"描摹",type:"image",mode:["singleImage"]}],
    }));
    await chooseOption(page, "模型", "描摹");
    await prompt.fill("  🌙 @夏禾\n");
    await mention();
    await page.keyboard.insertText("和");
    await mention();
    await button("更多设置").click();
    await page.getByText("模型输入预览").click();
    const text = "  🌙 @夏禾\n图1和图1";
    await expect(page.getByLabel("模型收到的文字")).toHaveJSProperty("textContent",text);
    const image = page.getByRole("img",{name:"图 1 · 夏禾 · 参考图"});
    await expect(image).toBeInViewport({ratio:1});
    const bytes = await image.evaluate(async (img:HTMLImageElement) => {
      const blob = await (await fetch(img.src)).blob();
      return "data:image/png;base64,"+btoa(String.fromCharCode(...new Uint8Array(await blob.arrayBuffer())));
    });
    expect(calls).toHaveLength(0);
    await page.screenshot({path:".tmp/react/mention-input.png", animations:"disabled"});
    const rejected: number[] = [];
    await page.route("**/api/ai/media/tasks",async route => {
      const request = route.request().postDataJSON();
      for (const patch of [{prompt:"错位"},{images:[{path:"assets/canvas-media/unknown"}]},{subjects:[]}]) {
        const response = await page.request.post("/api/ai/media/tasks",{
          data:{...request, ...patch, idempotencyKey:crypto.randomUUID()},
        });
        rejected.push(response.status());
      }
      await route.continue();
    });
    const sent = page.waitForRequest(r => r.method()==="POST" && r.url().endsWith("/api/ai/media/tasks"));
    await button("生成").click();
    const request = (await sent).postDataJSON();
    await expect.poll(() => calls).toEqual([{prompt:text,image:bytes}]);
    await expect(page.getByRole("img",{name:"图片",exact:true})).toBeVisible();
    await page.getByLabel("创作提示词").press("Escape");
    await page.getByLabel("创作提示词").press("Escape");
    expect(rejected).toEqual([409,409,400]);
    await expect(page.getByText("已保存",{exact:true})).toBeVisible();
    await button("素材库").click();
    await button("生成历史").click();
    await page.getByRole("region",{name:"生成历史"}).getByRole("button",{name:/^查看 /}).click();
    await expect(page.getByLabel("提示词原文")).toHaveJSProperty("textContent","  🌙 @夏禾\n@夏禾和@夏禾");
    const stale = await page.request.post("/api/ai/media/tasks",{data:{...request,idempotencyKey:crypto.randomUUID()}});
    expect(stale.status()).toBe(409);
    expect(calls).toHaveLength(1);
  } finally {
    provider.closeAllConnections();
    provider.close();
  }
});

test("画布提及拒绝错位、越界、重叠和缺失连线", async ({page}) => {
  const {id, mention, button} = await prepare(page, "mentions_invalid_88");
  await mention();
  await page.getByLabel("创作提示词").press("Escape");
  await expect(page.getByText("已保存",{exact:true})).toBeVisible();
  const {doc,writeStatus:write} = await editableCanvas(page,id,"分镜.json");
  expect(await write({...doc,edges:[]})).toBe(400);
  const data = doc.nodes[1].data;
  const ref = data.mentions[0];
  for (const mentions of [[{...ref,start:1}],[{...ref,end:7}],[ref,ref],[{...ref,sourceId:"unknown"}]]) {
    data.mentions = mentions;
    expect(await write(doc)).toBe(400);
  }
});

test("画布提及拖线、单击断线、键盘断线与撤销", async ({page}) => {
  await page.setViewportSize({width:1280,height:720});
  await configuredMember(page,"mentions_drag_88");
  const id = (await (await page.request.post("/api/workspaces/projects",{data:{name:"连接"}})).json()).data.id;
  await placeFixtures(page,id,"分镜.json",[await uploadFixture(page,id)],true);
  await page.goto("/#/workspace?projectId="+id);
  const button = (name: string) => page.getByRole("button",{name,exact:true});
  const source = page.getByLabel("夏禾输出");
  await expect(source).toBeVisible();
  await page.mouse.dblclick(1040,340);
  await page.getByRole("menuitem",{name:"图片"}).click();
  await page.getByLabel("创作提示词").press("Escape");
  const start = (await source.boundingBox())!;
  const end = (await page.getByLabel("图片输入").boundingBox())!;
  await page.mouse.move(start.x+6,start.y+6);
  await page.mouse.down();
  await page.mouse.move(end.x+6,end.y+6,{steps:12});
  await page.mouse.up();
  const edge = page.getByLabel("夏禾 → 图片",{exact:true});
  await expect(edge).toBeVisible();
  await page.getByRole("heading",{name:"图片",exact:true}).click();
  const prompt = page.getByRole("textbox",{name:"创作提示词"});
  await expect(prompt).toHaveValue("@夏禾");
  await prompt.press("Control+End");
  await page.keyboard.insertText(" 夏禾 ");
  await prompt.press("@");
  await button("图片 · 夏禾").click();
  await page.getByLabel("创作提示词").press("Escape");
  for (const key of ["click","Delete"]) {
    await edge.locator("path.react-flow__edge-interaction").click();
    if (key === "click") await button("断开连线").click();
    else await page.keyboard.press(key);
    await expect(edge).toHaveCount(0);
    await page.getByRole("heading",{name:"图片",exact:true}).click();
    await expect(prompt).toHaveValue(" 夏禾 ");
    await page.getByLabel("创作提示词").press("Escape");
    await button("撤销").click();
    await expect(edge).toBeVisible();
    await page.getByRole("heading",{name:"图片",exact:true}).click();
    await expect(prompt).toHaveValue("@夏禾 夏禾 @夏禾");
    await page.getByLabel("创作提示词").press("Escape");
  }
});
