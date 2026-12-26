import { expect, test, type Page } from "@playwright/test";
import { configuredMember } from "./account";

const button = (page: Page, name: string) => page.getByRole("button", { name, exact: true });
const body = (page: Page) => page.getByRole("textbox", { name: "编辑文本内容" });

async function project(page: Page, username: string) {
  await configuredMember(page, username);
  const response = await page.request.post("/api/workspaces/projects", {data: {name: "剧本"}});
  await expect(response).toBeOK();
  const projectId: number = (await response.json()).data.id;
  async function read(path: string) {
    const response = await page.request.get("/api/workspaces/files/read", {params: {projectId, path}});
    await expect(response).toBeOK();
    return response.text();
  }
  return {
    projectId, read,
    canvas: async () => JSON.parse(await read("画布1.json")),
    open: () => page.goto("/#/workspace?projectId=" + projectId),
  };
}

test("剧本正文从文本节点居中和全屏编辑，重开恢复焦点、视角和同一文件", async ({page}) => {
  const files = await project(page, "script_writer_75");
  await page.setViewportSize({width: 1280, height: 720});
  await files.open();
  await button(page, "添加文本节点").click();
  await button(page, "缩小").click();
  const node = page.getByRole("group", {name: "文本", exact: true});
  const edit = button(page, "编辑剧本");
  await expect(edit).toBeVisible();
  await expect(page.getByText("已保存", {exact:true})).toBeVisible();
  const before = await node.boundingBox();
  await edit.click();
  const dialog = page.getByRole("dialog", {name: "编辑剧本"});
  await expect(body(page)).toBeFocused();
  const box = (await dialog.boundingBox())!;
  expect(box.width).toBeLessThan(1280);
  expect(box.x + box.width / 2).toBeCloseTo(640, 0);
  expect(box.y + box.height / 2).toBeCloseTo(360, 0);
  await page.keyboard.insertText("夜班列车进站。");
  await page.screenshot({path: ".tmp/react/scriptDark.png", animations: "disabled"});
  await button(page, "全屏写作").click();
  await expect.poll(() => dialog.boundingBox()).toEqual({x:0, y:0, width:1280, height:720});
  await expect(body(page)).toBeFocused();
  await page.keyboard.press("Enter");
  await page.keyboard.insertText("夏禾推开车门。");
  await button(page, "关闭编辑器").click();
  await expect(edit).toBeFocused();
  await expect(node).toContainText("夏禾推开车门。");
  expect(await node.boundingBox()).toEqual(before);
  const {nodes} = await files.canvas();
  expect(nodes).toHaveLength(1);
  const path = "assets/" + nodes[0].id + "/content.md";
  expect(nodes[0].data.textPath).toBe(path);
  expect(await files.read(path)).toBe("夜班列车进站。\n夏禾推开车门。");
  await edit.press("Enter");
  await expect(body(page)).toBeFocused();
  await expect(body(page)).toContainText("夜班列车进站。");
  await body(page).press("Control+End");
  await page.keyboard.insertText("雨停了。");
  await expect(dialog.getByText("已保存")).toBeVisible();
  await page.reload();
  await expect(node).toContainText("雨停了。");
  expect((await files.canvas()).nodes).toEqual(nodes);
  expect(await files.read(path)).toBe("夜班列车进站。\n夏禾推开车门。雨停了。");
});

test("剧本正文两名成员从菜单节点并发编辑，冲突保留本页草稿，放弃后重读先保存的版本", async ({ page, browser }) => {
  test.setTimeout(90000);
  const files = await project(page, "script_owner_75");
  const other = await browser.newPage();
  try {
    const {username} = await configuredMember(other, "script_editor_75");
    await expect(await page.request.post("/api/workspaces/projects/" + files.projectId + "/members", {
      data: { username, role: "editor" },
    })).toBeOK();
    await files.open();
    await expect(button(page, "添加文本节点")).toBeVisible();
    await page.mouse.dblclick(340, 340);
    await page.getByRole("menuitem", {name:"文本", exact:true}).click();
    await button(page, "编辑剧本").click();
    await expect(body(page)).toBeFocused();
    await page.keyboard.insertText("第一幕");
    await button(page, "关闭编辑器").click();
    await expect(button(page, "编辑剧本")).toBeFocused();
    const {nodes} = await files.canvas();
    const path = nodes[0].data.textPath;
    await other.goto(page.url());
    for (const member of [page, other]) {
      await button(member, "编辑剧本").click();
      await expect(body(member)).toHaveText("第一幕");
      await body(member).press("Control+End");
    }
    await page.keyboard.insertText("，车站");
    await expect.poll(() => files.read(path)).toBe("第一幕，车站");
    await other.keyboard.insertText("，站台");
    await expect(other.getByRole("alert")).toContainText("正文版本冲突");
    await expect(body(other)).toHaveText("第一幕，站台");
    await other.keyboard.press("Escape");
    await expect(body(other)).toBeVisible();
    await button(other, "放弃修改").click();
    await button(other, "取消").click();
    await expect(body(other)).toHaveText("第一幕，站台");
    await button(other, "放弃修改").click();
    await button(other, "确认放弃").click();
    await expect(button(other, "编辑剧本")).toBeFocused();
    await expect(other.getByRole("group", {name:"文本", exact:true})).toContainText("第一幕，车站");
    await button(other, "编辑剧本").click();
    await expect(body(other)).toHaveText("第一幕，车站");
    expect(await files.read(path)).toBe("第一幕，车站");
    expect((await files.canvas()).nodes).toEqual(nodes);
    const listing = await other.request.get("/api/workspaces/files/list", {
      params: {projectId: files.projectId, path: "assets/" + nodes[0].id},
    });
    expect((await listing.json()).data.entries).toMatchObject([{name: "content.md"}]);
  } finally {
    await other.close();
  }
});

test("剧本正文重开读取长文完整快照，保持 Markdown 源文与当前预览一致", async ({page}) => {
  const files = await project(page, "script_existing_75");
  const path = "assets/script/content.md";
  const initial = "# 第一场\r\n\r\n" + "  列车驶进车站，**夏禾**等在站台。  \r\n".repeat(180) + "车门打开。";
  const node = { id: "script", type: "textNode", position: { x: 260, y: 210 }, data: { label: "列车", textPath: path } };
  const scene = { toonflowCanvas: true, viewport: { x: 0, y: 0, zoom: 1 }, nodes: [node], edges: [] };
  async function put(path: string, text: string, expectedRevision?: string) {
    const params = {projectId: files.projectId, path, ...(expectedRevision ? {expectedRevision} : {exclusive:true})};
    await expect(await page.request.put("/api/workspaces/files/write", {
      params, headers: {"Content-Type":"application/octet-stream"}, data: Buffer.from(text),
    })).toBeOK();
  }
  await put(path, initial);
  await put("画布1.json", JSON.stringify(scene));
  await files.open();
  await button(page, "设置").click();
  await page.getByText("浅色", {exact:true}).click();
  await expect(page.locator("body")).toHaveCSS("color-scheme", "light");
  await page.keyboard.press("Escape");
  const card = page.getByRole("group", {name:"列车", exact:true});
  await expect(card).toContainText("第一场");
  await button(page, "编辑剧本").click();
  await expect(body(page)).toContainText("车门打开。");
  await button(page, "预览").click();
  await expect(page.getByRole("heading", {name: "第一场"})).toBeVisible();
  await button(page, "编辑").click();
  await expect(body(page)).toBeFocused();
  await button(page, "全屏写作").click();
  await expect(button(page, "退出全屏")).toBeVisible();
  await page.screenshot({path: ".tmp/react/scriptLight.png", animations: "disabled"});
  await button(page, "退出全屏").click();
  await body(page).press("Control+End");
  await page.keyboard.insertText("她抬起头。");
  await page.keyboard.press("Escape");
  await expect(button(page, "编辑剧本")).toBeFocused();
  expect(await files.read(path)).toBe(initial + "她抬起头。");
  const snapshot = await page.request.get("/api/workspaces/files/read", {params:{projectId: files.projectId, path, snapshot:true}});
  await put(path, "第二场，雨停。", (await snapshot.json()).data.revision);
  await button(page, "编辑剧本").click();
  await expect(body(page)).toHaveText("第二场，雨停。");
  await button(page, "关闭编辑器").click();
  await expect(card).toContainText("第二场，雨停。");
  expect(await files.canvas()).toEqual(scene);
});
