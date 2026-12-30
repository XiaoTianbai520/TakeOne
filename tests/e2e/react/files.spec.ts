import { textCanvas } from "./canvasFixture";
import { expect, test, type Page } from "../browserTest";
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
  return { projectId, read, open: () => page.goto("/#/workspace?projectId=" + projectId) };
}

test("更多操作支持复制画布与自动整理，账号菜单进入我保存的，项目文件入口已移除", async ({ page }) => {
  const files = await project(page, "canvas_manage_112");
  await page.setViewportSize({ width: 1280, height: 720 });
  await textCanvas(page, files.projectId, {
    path: "画布1.json", nodeId: "story", label: "第一集大纲", text: "# 第一场\n雨夜站台。", position: { x: 240, y: 180 },
  });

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
  const imported = page.waitForResponse(r => r.request().method() === "POST" && r.url().endsWith("/api/workspaces/text/import"));
  await mdChooser.setFiles({ name: "原稿.md", mimeType: "text/markdown", buffer: Buffer.from("# 第一章\n列车靠站。\n# 终章\n归来🌙\n", "utf8") });
  const receipt = await imported;
  expect(receipt.status()).toBe(200);
  const { source, original } = (await receipt.json()).data;
  expect(source.canvas).toMatchObject({ projectId: files.projectId, path: "画布1.json" });
  expect(source.fileId).not.toBe(original.fileId);
  const card = page.getByRole("group", { name: "原稿", exact: true });
  await expect(card).toBeVisible();
  await expect(card).toContainText("列车靠站。");

  // 修改正文不影响保留原件
  await card.getByRole("button",{name:"编辑正文",exact:true}).click();
  await body(page).press("Control+End");
  const saved = page.waitForResponse(r => r.request().method() === "POST" && r.url().endsWith("/api/workspaces/text/save")
    && r.request().postDataJSON().nodeId === source.nodeId);
  await page.keyboard.insertText("新补写。");
  await button(page, "关闭编辑器").click();
  const commit = await saved;
  expect(commit.status()).toBe(200);
  const updated = (await commit.json()).data;
  expect(updated).toMatchObject({ canvas: { fileId: source.canvas.fileId }, nodeId: source.nodeId, fileId: source.fileId });
  expect(updated.revision).not.toBe(source.revision);
  await expect(card).toContainText("新补写。");
  const canvas = await files.read(source.canvas.path);
  expect(canvas.fileId).toBe(source.canvas.fileId);
  const { nodes } = JSON.parse(canvas.text);
  expect(nodes).toHaveLength(1);
  expect(nodes[0]).toMatchObject({ id: source.nodeId, type: "textNode", data: { originalPath: original.path } });
  expect(await files.read(original.path)).toMatchObject({
    fileId: original.fileId, revision: original.revision, text: "# 第一章\n列车靠站。\n# 终章\n归来🌙\n",
  });
  const edited = await files.read(nodes[0].data.textPath);
  expect(edited).toMatchObject({ fileId: source.fileId, revision: updated.revision });
  expect(edited.text).toContain("新补写。");
  const copied = page.waitForResponse(r => r.url().endsWith("/api/workspaces/text/copy"));
  await button(page, "复制 原稿").click();
  await expect(page.getByRole("heading", {name:"原稿 1",exact:true})).toBeVisible();
  const copy = await copied;
  expect(copy.status()).toBe(200);
  const ref = (await copy.json()).data;
  expect(ref.fileId).not.toBe(source.fileId);
  const latest = JSON.parse((await files.read(source.canvas.path)).text);
  expect(latest.nodes).toHaveLength(2);
  const duplicate = latest.nodes[1];
  expect(duplicate.id).toBe(ref.nodeId);
  expect(duplicate.data).not.toHaveProperty("originalPath");
  expect(duplicate.data).not.toHaveProperty("originalName");
  expect(await files.read(duplicate.data.textPath)).toMatchObject({fileId:ref.fileId,text:edited.text});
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
  const { projectId, read } = files;
  const member = await browser.newPage();
  try {
    const { username, id } = await configuredMember(member, "files_member_112");
    const members = "/api/workspaces/projects/" + projectId + "/members";
    await expect(await page.request.post(members, { data: { username, role: "editor" } })).toBeOK();
    const seed = { path: "画布1.json", label: "第一集大纲", position: { x: 240, y: 180 } };
    const original = await textCanvas(page, projectId, { ...seed, nodeId: "story", text: "第一版" });
    const params = { projectId, path: seed.path };
    const view = await member.request.get("/api/workspaces/files/stat", { params });
    expect(view.status()).toBe(200);
    const source = (await view.json()).data;
    expect(source.id).toBe(original.canvas.fileId);
    const guarded = { ...params, expectedFileId: source.id, expectedRevision: source.revision };
    expect((await member.request.get("/api/workspaces/files/read", { params: guarded })).status()).toBe(200);
    const readText = (data: typeof original) => member.request.post("/api/workspaces/text/read", { data });
    expect((await readText(original)).status()).toBe(200);
    // 正文只能随所属画布管理。同名画布、相同版本和同名节点均不能取代旧的交付身份。
    expect((await page.request.delete("/api/workspaces/files/remove", { data: guarded })).status()).toBe(200);
    const latest = await textCanvas(page, projectId, { ...seed, nodeId: "new-story", text: "同名重建版本" });
    expect(latest.canvas.revision).toBe(original.canvas.revision);
    expect(latest.canvas.fileId).not.toBe(original.canvas.fileId);
    expect(latest.fileId).not.toBe(original.fileId);
    expect((await member.request.get("/api/workspaces/files/read", { params: guarded })).status()).toBe(409);
    expect((await readText(original)).status()).toBe(409);
    expect((await readText(latest)).status()).toBe(200);

    const canvas = await read(params.path);
    const bodyPath = JSON.parse(canvas.text).nodes[0].data.textPath;
    expect((await member.request.get("/api/workspaces/files/read", { params: { projectId, path: bodyPath } })).status()).toBe(200);
    await expect(await page.request.delete(members + "/" + id)).toBeOK();
    const { canvas: binding, nodeId, fileId, revision } = latest;
    expect((await member.request.post("/api/workspaces/text/save", {
      data: { canvas: binding, nodeId, fileId, revision, text: "不可写" },
    })).status()).toBe(403);
    expect((await readText(latest)).status()).toBe(403);
    expect((await member.request.put("/api/workspaces/files/write", {
      params: { ...params, expectedFileId: canvas.fileId, expectedRevision: canvas.revision },
      data: Buffer.from(canvas.text),
    })).status()).toBe(403);
    expect((await member.request.get("/api/workspaces/files/read", { params })).status()).toBe(403);
    expect((await member.request.get("/api/workspaces/files/read", { params: { projectId, path: bodyPath } })).status()).toBe(403);
    expect(await read(params.path)).toEqual(canvas);
    expect(await read(bodyPath)).toMatchObject({ fileId, revision, text: "同名重建版本" });
  } finally {
    await member.close();
  }
});
