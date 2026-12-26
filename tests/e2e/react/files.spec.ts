import { expect, test, type Page } from "@playwright/test";
import { configuredMember } from "./account";

const button = (page: Page, name: string) => page.getByRole("button", { name, exact: true });
async function project(page: Page, username: string) {
  await configuredMember(page, username);
  const response = await page.request.post("/api/workspaces/projects", { data: { name: "制作资料" } });
  await expect(response).toBeOK();
  const projectId: number = (await response.json()).data.id;
  async function read(path: string) {
    const response = await page.request.get("/api/workspaces/files/read", { params: { projectId, path, snapshot: true } });
    await expect(response).toBeOK();
    return (await response.json()).data as { text: string; revision: string };
  }
  async function write(path: string, text: string | Buffer, expectedRevision?: string) {
    await expect(
      await page.request.put("/api/workspaces/files/write", {
        params: { projectId, path, ...(expectedRevision ? { expectedRevision } : { exclusive: true }) },
        headers: { "Content-Type": "application/octet-stream" },
        data: Buffer.from(text),
      }),
    ).toBeOK();
  }
  return { projectId, read, write, open: () => page.goto("/#/workspace?projectId=" + projectId) };
}

test("项目文件快速打开跨画布定位已有节点，编辑独立文档与预览图片不生成节点", async ({ page }) => {
  const files = await project(page, "file_reader_76");
  await page.setViewportSize({ width: 1280, height: 720 });
  const scene = { toonflowCanvas: true, viewport: { x: 0, y: 0, zoom: 1 }, nodes: [], edges: [] };
  const node = { id: "station", type: "textNode", position: { x: 3000, y: 2000 }, data: { label: "夜班列车" } };
  await files.write("1.json", JSON.stringify(scene));
  await files.write("2.json", JSON.stringify({ ...scene, nodes: [node] }));
  await files.write("撰稿/故事.md", "# 站台");
  await files.write(
    "参考.png",
    Buffer.from("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=", "base64"),
  );
  await files.open();
  await button(page, "快速打开").click();
  await page.getByLabel("搜索文件与节点").fill("夜班");
  await button(page, "定位 夜班列车 · 2.json").click();
  await expect(page.getByRole("group", { name: "夜班列车", exact: true })).toBeInViewport();
  await page.keyboard.press("Control+p");
  await page.getByLabel("搜索文件与节点").fill("故事");
  await expect(button(page, "打开 撰稿/故事.md")).toBeVisible();
  await page.keyboard.press("Enter");
  const body = page.getByRole("textbox", { name: "编辑文本内容" });
  await expect(body).toHaveText("# 站台");
  await body.press("Control+End");
  await page.keyboard.insertText("落日");
  await button(page, "关闭编辑器").click();
  await button(page, "快速打开").click();
  await button(page, "打开 参考.png").click();
  const img = page.getByRole("img", { name: "参考.png" });
  await expect.poll(() => img.evaluate((node) => (node as HTMLImageElement).naturalWidth)).toBe(1);
  await button(page, "关闭预览").click();
  await page.reload();
  await expect(page.getByRole("group", { name: "夜班列车", exact: true })).toBeInViewport();
  expect((await files.read("撰稿/故事.md")).text).toBe("# 站台落日");
  expect(JSON.parse((await files.read("1.json")).text)).toEqual(scene);
  expect(JSON.parse((await files.read("2.json")).text).nodes).toEqual([node]);
});

test("项目文件全文搜索定位正文，预览取消、按文件替换与同名重建冲突保留先保存的内容", async ({ page }) => {
  const files = await project(page, "file_search_76");
  const path = "剧本/雨夜.md";
  const text = "雨夜\r\n# Taxi 出发\r\nTAXI 进站";
  await files.write(path, text);
  await files.write("灯光.txt", "Taxi");
  await files.write("日程.md", "Taxi");
  await files.open();
  await button(page, "设置").click();
  await page.getByText("浅色", { exact: true }).click();
  await page.keyboard.press("Escape");
  await expect(button(page, "设置")).toBeFocused();
  await page.keyboard.press("Control+Shift+f");
  await page.getByLabel("查找文本").fill("taxi");
  await button(page, "搜索").click();
  await expect(page.getByText("3 个文件，4 处匹配")).toBeVisible();
  await button(page, "打开 剧本/雨夜.md 第 3 行第 1 列").click();
  await expect.poll(() => page.evaluate(() => window.getSelection()?.toString())).toBe("TAXI");
  await button(page, "关闭编辑器").click();
  await button(page, "快速打开").click();
  await button(page, "全文搜索").click();
  await page.getByLabel("查找文本").fill("taxi");
  await button(page, "搜索").click();
  await page.getByLabel("替换文本").fill("出租车$1");
  await page.getByLabel("选择替换 日程.md").press("Space");
  await button(page, "预览替换").click();
  await expect(page.getByText("替换 2 个文件中的 3 处匹配？")).toBeVisible();
  await page.screenshot({ path: ".tmp/react/filesLight.png", animations: "disabled" });
  await button(page, "取消替换").click();
  expect((await files.read(path)).text).toBe(text);
  await button(page, "预览替换").click();
  await expect(await page.request.delete("/api/workspaces/files/remove", { data: { projectId: files.projectId, path: "灯光.txt" } })).toBeOK();
  await files.write("灯光.txt", "已改稿");
  await button(page, "确认替换").click();
  await expect(page.getByRole("alert")).toContainText("版本冲突");
  await expect(page.getByText("已替换", { exact: true })).toBeVisible();
  expect((await files.read(path)).text).toBe("雨夜\r\n# 出租车$1 出发\r\n出租车$1 进站");
  expect((await files.read("灯光.txt")).text).toBe("已改稿");
  expect((await files.read("日程.md")).text).toBe("Taxi");
});

test("项目文件管理可创建、改名、复制并确认删除，冲突不会误删", async ({ page }) => {
  const files = await project(page, "file_manager_76");
  await files.write("原文.md", "日落");
  await files.open();
  await button(page, "快速打开").click();
  await button(page, "文件管理").click();
  await expect(button(page, "打开 原文.md")).toBeVisible();
  await page.screenshot({ path: ".tmp/react/filesDark.png", animations: "disabled" });
  async function command(name: string, value: string) {
    await button(page, name).click();
    await page.getByLabel("目标路径").fill(value);
    await button(page, "确认" + name).click();
    await expect(button(page, "确认" + name)).toBeHidden();
  }
  await command("新建文件夹", "资料");
  await button(page, "进入 资料").click();
  await command("新建文件", "资料/夜戏.md");
  await expect(button(page, "打开 资料/夜戏.md")).toBeVisible();
  await button(page, "上级目录").click();
  await page.getByLabel("选择 原文.md").press("Space");
  await command("复制", "资料/日落.md");
  expect((await files.read("资料/日落.md")).text).toBe("日落");
  await page.getByLabel("选择 原文.md").press("Space");
  await command("移动或重命名", "黄昏.md");
  await page.getByLabel("选择 黄昏.md").press("Space");
  await button(page, "删除").click();
  await button(page, "取消").click();
  const saved = await files.read("黄昏.md");
  await button(page, "删除").click();
  await files.write("黄昏.md", "同事已保存", saved.revision);
  await button(page, "确认删除").click();
  await expect(page.getByRole("alert")).toContainText("版本冲突");
  expect((await files.read("黄昏.md")).text).toBe("同事已保存");
  await button(page, "取消").click();
  await button(page, "刷新文件").click();
  await page.getByLabel("选择 黄昏.md").press("Space");
  await button(page, "删除").click();
  await button(page, "确认删除").click();
  await expect(button(page, "确认删除")).toBeHidden();
  await expect(button(page, "打开 黄昏.md")).toBeHidden();
  expect((await page.request.get("/api/workspaces/files/read", { params: { projectId: files.projectId, path: "黄昏.md" } })).status()).toBe(404);
});

test("项目文件成员被移除后不能写回，媒体下载拒绝同名重建记录", async ({ page, browser }) => {
  const files = await project(page, "files_access_76");
  const { projectId, write, read } = files;
  const member = await browser.newPage();
  try {
    const { username, id } = await configuredMember(member, "files_member_76");
    const members = "/api/workspaces/projects/" + projectId + "/members";
    await expect(await page.request.post(members, { data: { username, role: "editor" } })).toBeOK();
    await write("视频.mp4", Buffer.from("version a"));
    const params = { projectId, path: "视频.mp4" };
    const view = await member.request.get("/api/workspaces/files/stat", { params });
    await expect(view).toBeOK();
    const source = (await view.json()).data;
    const guarded = { ...params, expectedFileId: source.id, expectedRevision: source.revision };
    await expect(await member.request.get("/api/workspaces/files/read", { params: guarded })).toBeOK();
    await expect(await page.request.delete("/api/workspaces/files/remove", { data: guarded })).toBeOK();
    await write(params.path, Buffer.from("version b"));
    expect((await member.request.get("/api/workspaces/files/read", { params: guarded })).status()).toBe(409);
    expect((await member.request.delete("/api/workspaces/files/remove", { data: guarded })).status()).toBe(409);
    const path = "剧本.md";
    await write(path, "第一版");
    const snapshot = await read(path);
    await expect(await page.request.delete(members + "/" + id)).toBeOK();
    expect(
      (
        await member.request.put("/api/workspaces/files/write", {
          params: { projectId, path, expectedRevision: snapshot.revision },
          headers: { "Content-Type": "application/octet-stream" },
          data: Buffer.from("不可写"),
        })
      ).status(),
    ).toBe(403);
    expect((await member.request.get("/api/workspaces/files/read", { params })).status()).toBe(403);
    expect((await read(path)).text).toBe("第一版");
  } finally {
    await member.close();
  }
});
