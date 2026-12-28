import { expect, test, type Page } from "@playwright/test";
import { configuredMember } from "./account";

const button = (page: Page, name: string) => page.getByRole("button", { name, exact: true });
const body = (page: Page) => page.getByRole("textbox", { name: "编辑文本内容" });

async function project(page: Page, username: string) {
  await configuredMember(page, username);
  const response = await page.request.post("/api/workspaces/projects", { data: { name: "画布正文与分享" } });
  await expect(response).toBeOK();
  const projectId: number = (await response.json()).data.id;
  async function read(path: string) {
    const response = await page.request.get("/api/workspaces/files/read", { params: { projectId, path, snapshot: true } });
    await expect(response).toBeOK();
    return (await response.json()).data as { fileId: string; text: string; revision: string };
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

test("更多操作支持复制画布与自动整理，账号菜单进入我保存的，项目文件入口已移除", async ({ page }) => {
  const files = await project(page, "canvas_manage_112");
  await page.setViewportSize({ width: 1280, height: 720 });
  const node = { id: "story", type: "textNode", position: { x: 240, y: 180 }, data: { label: "第一集大纲", textPath: "assets/story/content.md" } };
  const scene = { toonflowCanvas: true, viewport: { x: 0, y: 0, zoom: 1 }, nodes: [node], edges: [] };
  await files.write("assets/story/content.md", "# 第一场\n雨夜站台。");
  await files.write("画布1.json", JSON.stringify(scene));

  await files.open();
  await expect(page.getByRole("group", { name: "第一集大纲", exact: true })).toBeVisible();
  await expect(button(page, "快速打开")).toHaveCount(0);

  // 「更多操作」只提供复制画布与自动整理画布
  await button(page, "更多操作").click();
  await expect(page.getByRole("menuitem", { name: "复制画布", exact: true })).toBeVisible();
  await expect(page.getByRole("menuitem", { name: "自动整理画布", exact: true })).toBeVisible();
  await expect(page.getByRole("menuitem", { name: /查看项目文件|查看空白画布|我保存的/ })).toHaveCount(0);

  // 复制画布后自动切换到独立副本，修改副本不影响原画布
  await page.getByRole("menuitem", { name: "复制画布", exact: true }).click();
  await expect(button(page, "切换画布")).toContainText("画布1 副本");
  await button(page, "编辑正文").click();
  await expect(body(page)).toContainText("雨夜站台。");
  await body(page).press("Control+End");
  await page.keyboard.insertText("副本改写。");
  await button(page, "关闭编辑器").click();
  expect((await files.read("assets/story/content.md")).text).toBe("# 第一场\n雨夜站台。");

  // 自动整理画布保留正文与节点
  await button(page, "更多操作").click();
  await page.getByRole("menuitem", { name: "自动整理画布", exact: true }).click();
  await expect(page.getByRole("group", { name: "第一集大纲", exact: true })).toContainText("副本改写。");

  // 账号菜单进入「我保存的」
  await button(page, "账号菜单").click();
  await page.getByRole("menuitem", { name: "我保存的", exact: true }).click();
  const library = page.getByRole("dialog", { name: "素材库", exact: true });
  await expect(library).toBeVisible();
  await expect(library.getByRole("button", { name: "我保存的", exact: true })).toHaveAttribute("aria-pressed", "true");
  await page.keyboard.press("Escape");
});

test("画布导入 Markdown 创建可编辑正文并保留原件，拒绝其他文档格式且不影响图片上传", async ({ page }) => {
  const files = await project(page, "md_import_112");
  await files.open();
  await expect(button(page, "上传到画布")).toBeVisible();

  // 拒绝非 Markdown 文档并说明原因
  const [badChooser] = await Promise.all([page.waitForEvent("filechooser"), button(page, "上传到画布").click()]);
  await badChooser.setFiles({ name: "旧大纲.docx", mimeType: "application/vnd.openxmlformats-officedocument.wordprocessingml.document", buffer: Buffer.from("not-md") });
  await expect(page.getByRole("alert")).toContainText("仅支持 Markdown");
  await button(page, "关闭").click();

  // 导入合法 Markdown
  const [mdChooser] = await Promise.all([page.waitForEvent("filechooser"), button(page, "上传到画布").click()]);
  await mdChooser.setFiles({ name: "原稿.md", mimeType: "text/markdown", buffer: Buffer.from("# 第一章\n列车靠站。\n# 终章\n归来🌙\n", "utf8") });
  const card = page.getByRole("group", { name: "原稿", exact: true });
  await expect(card).toBeVisible();
  await expect(card).toContainText("列车靠站。");

  // 修改正文不影响保留原件
  await button(page, "编辑正文").click();
  await body(page).press("Control+End");
  await page.keyboard.insertText("新补写。");
  await button(page, "关闭编辑器").click();
  const canvasDoc = JSON.parse((await files.read("画布1.json")).text);
  const importedNode = canvasDoc.nodes[0];
  expect((await files.read(importedNode.data.originalPath)).text).toBe("# 第一章\n列车靠站。\n# 终章\n归来🌙\n");
  expect((await files.read(importedNode.data.textPath)).text).toContain("新补写。");
});

test("私人 Markdown 附件标示本人与助手可读，拒绝其他文档，确认前不可见且取消无副作用", async ({ page, browser }) => {
  const files = await project(page, "private_share_112");
  const peer = await browser.newPage();
  try {
    const { username } = await configuredMember(peer, "private_peer_112");
    await expect(
      await page.request.post("/api/workspaces/projects/" + files.projectId + "/members", {
        data: { username, role: "editor" },
      }),
    ).toBeOK();

    await files.open();
    await button(page, "打开助手").click();

    // 拒绝非 Markdown 文档
    const [badChooser] = await Promise.all([page.waitForEvent("filechooser"), button(page, "添加附件").click()]);
    await badChooser.setFiles({ name: "保密.pdf", mimeType: "application/pdf", buffer: Buffer.from("%PDF-1.5") });
    await expect(page.getByRole("alert")).toContainText("仅支持 Markdown");

    // 添加私人 Markdown 附件
    const [mdChooser] = await Promise.all([page.waitForEvent("filechooser"), button(page, "添加附件").click()]);
    await mdChooser.setFiles({
      name: "私密设定.md",
      mimeType: "text/markdown",
      buffer: Buffer.from("# 第一章\n未公开设定\n# 终章\n可分享章节\n", "utf8"),
    });
    await expect(page.getByText("仅本人与助手可读")).toBeVisible();

    // 取消分享不得写入画布
    await button(page, "分享 私密设定.md 到画布").click();
    const shareDialog = page.getByRole("dialog", { name: "分享私人 Markdown 到画布" });
    await expect(shareDialog).toBeVisible();
    await shareDialog.getByRole("button", { name: "终章", exact: true }).click();
    await shareDialog.getByRole("button", { name: "画布1", exact: true }).click();
    await shareDialog.getByRole("button", { name: "下一步", exact: true }).click();

    const confirmDialog = page.getByRole("dialog", { name: "确认分享到画布" });
    await expect(confirmDialog).toContainText("可分享章节");
    await expect(confirmDialog).not.toContainText("未公开设定");
    await confirmDialog.getByRole("button", { name: "取消", exact: true }).click();
    expect(JSON.parse((await files.read("画布1.json")).text).nodes).toHaveLength(0);

    // 确认分享仅放入获准章节，同事可读该章节副本但无法读取未选内容
    await button(page, "分享 私密设定.md 到画布").click();
    await shareDialog.getByRole("button", { name: "终章", exact: true }).click();
    await shareDialog.getByRole("button", { name: "画布1", exact: true }).click();
    await shareDialog.getByRole("button", { name: "下一步", exact: true }).click();
    await confirmDialog.getByRole("button", { name: "确认分享到画布", exact: true }).click();

    await peer.goto(page.url());
    await expect(peer.getByRole("group", { name: "私密设定", exact: true })).toContainText("可分享章节");
    const sharedCanvas = JSON.parse((await files.read("画布1.json")).text);
    expect((await files.read(sharedCanvas.nodes[0].data.textPath)).text).toBe("# 终章\n可分享章节\n");
  } finally {
    await peer.close();
  }
});

test("项目成员被移除后不能读写正文与画布，同名重建拒绝冒充原文件", async ({ page, browser }) => {
  const files = await project(page, "files_access_112");
  const { projectId, write, read } = files;
  const member = await browser.newPage();
  try {
    const { username, id } = await configuredMember(member, "files_member_112");
    const members = "/api/workspaces/projects/" + projectId + "/members";
    await expect(await page.request.post(members, { data: { username, role: "editor" } })).toBeOK();
    await write("assets/story/content.md", "第一版");
    const params = { projectId, path: "assets/story/content.md" };
    const view = await member.request.get("/api/workspaces/files/stat", { params });
    await expect(view).toBeOK();
    const source = (await view.json()).data;
    const guarded = { ...params, expectedFileId: source.id, expectedRevision: source.revision };
    await expect(await member.request.get("/api/workspaces/files/read", { params: guarded })).toBeOK();
    await expect(await page.request.delete("/api/workspaces/files/remove", { data: guarded })).toBeOK();
    await write(params.path, "同名重建版本");
    expect((await member.request.get("/api/workspaces/files/read", { params: guarded })).status()).toBe(409);

    const latest = await read(params.path);
    await expect(await page.request.delete(members + "/" + id)).toBeOK();
    expect(
      (
        await member.request.put("/api/workspaces/files/write", {
          params: { projectId, path: params.path, expectedRevision: latest.revision },
          headers: { "Content-Type": "application/octet-stream" },
          data: Buffer.from("不可写"),
        })
      ).status(),
    ).toBe(403);
    expect((await member.request.get("/api/workspaces/files/read", { params })).status()).toBe(403);
    expect((await read(params.path)).text).toBe("同名重建版本");
  } finally {
    await member.close();
  }
});
