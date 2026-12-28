import { expect, test, type Page } from "@playwright/test";
import { configuredMember } from "./account";

const button = (page: Page, name: string) => page.getByRole("button", { name, exact: true });
const body = (page: Page) => page.getByRole("textbox", { name: "编辑文本内容" });

async function project(page: Page, username: string) {
  await configuredMember(page, username);
  const response = await page.request.post("/api/workspaces/projects", { data: { name: "长文正文" } });
  await expect(response).toBeOK();
  const projectId: number = (await response.json()).data.id;
  async function read(path: string) {
    const response = await page.request.get("/api/workspaces/files/read", { params: { projectId, path } });
    await expect(response).toBeOK();
    return response.text();
  }
  return {
    projectId,
    read,
    canvas: async () => JSON.parse(await read("画布1.json")),
    open: () => page.goto("/#/workspace?projectId=" + projectId),
  };
}

test("通用文本节点居中和全屏编辑，关闭恢复焦点、视角和同一正文", async ({ page }) => {
  const files = await project(page, "script_writer_112");
  await page.setViewportSize({ width: 1280, height: 720 });
  await files.open();
  await button(page, "添加文本节点").click();
  await button(page, "缩小").click();
  const node = page.getByRole("group", { name: "文本", exact: true });
  const edit = button(page, "编辑正文");
  await expect(edit).toBeVisible();
  await expect(page.getByText("已保存", { exact: true })).toBeVisible();
  const before = await node.boundingBox();
  await edit.click();
  const dialog = page.getByRole("dialog", { name: "编辑正文" });
  await expect(body(page)).toBeFocused();
  const box = (await dialog.boundingBox())!;
  expect(box.width).toBeLessThan(1280);
  expect(box.x + box.width / 2).toBeCloseTo(640, 0);
  expect(box.y + box.height / 2).toBeCloseTo(360, 0);
  await page.keyboard.insertText("夜班列车进站。");
  await page.screenshot({ path: ".tmp/react/scriptDark.png", animations: "disabled" });
  await button(page, "全屏写作").click();
  await expect.poll(() => dialog.boundingBox()).toEqual({ x: 0, y: 0, width: 1280, height: 720 });
  await expect(body(page)).toBeFocused();
  await page.keyboard.press("Enter");
  await page.keyboard.insertText("夏禾推开车门。");
  await button(page, "关闭编辑器").click();
  await expect(edit).toBeFocused();
  await expect(node).toContainText("夏禾推开车门。");
  expect(await node.boundingBox()).toEqual(before);
  const { nodes } = await files.canvas();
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

test("两名成员并发编辑正文，409 冲突保留本地未提交草稿且不静默覆盖", async ({ page, browser }) => {
  test.setTimeout(90000);
  const files = await project(page, "script_owner_112");
  const other = await browser.newPage();
  try {
    const { username } = await configuredMember(other, "script_editor_112");
    await expect(
      await page.request.post("/api/workspaces/projects/" + files.projectId + "/members", {
        data: { username, role: "editor" },
      }),
    ).toBeOK();
    await files.open();
    await expect(button(page, "添加文本节点")).toBeVisible();
    await page.mouse.dblclick(340, 340);
    await page.getByRole("menuitem", { name: "文本", exact: true }).click();
    await button(page, "编辑正文").click();
    await expect(body(page)).toBeFocused();
    await page.keyboard.insertText("第一幕");
    await button(page, "关闭编辑器").click();
    await expect(button(page, "编辑正文")).toBeFocused();
    const { nodes } = await files.canvas();
    const path = nodes[0].data.textPath;
    await other.goto(page.url());
    for (const member of [page, other]) {
      await button(member, "编辑正文").click();
      await expect(body(member)).toHaveText("第一幕");
      await body(member).press("Control+End");
    }
    await page.keyboard.insertText("，车站");
    await expect.poll(() => files.read(path)).toBe("第一幕，车站");
    await other.keyboard.insertText("，站台");
    await expect(other.getByRole("alert")).toContainText("正文版本冲突");
    await expect(body(other)).toHaveText("第一幕，站台");
    await expect(button(other, "复制本地草稿")).toBeVisible();
    await other.keyboard.press("Escape");
    await expect(body(other)).toBeVisible();
    await button(other, "放弃修改").click();
    await button(other, "取消").click();
    await expect(body(other)).toHaveText("第一幕，站台");
    await button(other, "放弃修改").click();
    await button(other, "确认放弃").click();
    await expect(button(other, "编辑正文")).toBeFocused();
    await expect(other.getByRole("group", { name: "文本", exact: true })).toContainText("第一幕，车站");
    await button(other, "编辑正文").click();
    await expect(body(other)).toHaveText("第一幕，车站");
    expect(await files.read(path)).toBe("第一幕，车站");
    expect((await files.canvas()).nodes).toEqual(nodes);
  } finally {
    await other.close();
  }
});

test("百万字长文支持章节目录跳转、全文搜索至末章、主动拆分与按章交给助手", async ({ page }) => {
  test.setTimeout(90000);
  const files = await project(page, "script_million_112");
  const path = "assets/novel/content.md";
  const initial = "# 第一章 启程\n" + "列车驶进雨夜车站。".repeat(120_000) + "\n# 终章 归来\n归来🌙与星辰。";
  const node = { id: "novel", type: "textNode", position: { x: 260, y: 210 }, data: { label: "长篇小说", textPath: path } };
  const scene = { toonflowCanvas: true, viewport: { x: 0, y: 0, zoom: 1 }, nodes: [node], edges: [] };
  async function put(targetPath: string, text: string) {
    await expect(
      await page.request.put("/api/workspaces/files/write", {
        params: { projectId: files.projectId, path: targetPath, exclusive: true },
        headers: { "Content-Type": "application/octet-stream" },
        data: Buffer.from(text),
      }),
    ).toBeOK();
  }
  await put(path, initial);
  await put("画布1.json", JSON.stringify(scene));
  await files.open();
  await button(page, "设置").click();
  await page.getByText("浅色", { exact: true }).click();
  await expect(page.locator("body")).toHaveCSS("color-scheme", "light");
  await page.keyboard.press("Escape");

  const card = page.getByRole("group", { name: "长篇小说", exact: true });
  await expect(card).toContainText("第一章 启程");
  await button(page, "编辑正文").click();

  // 目录跳转到末章 & 全文搜索命中末章
  await expect(button(page, "跳转到 终章 归来")).toBeVisible();
  await button(page, "跳转到 终章 归来").click();
  await page.getByLabel("全文搜索").fill("归来🌙");
  await expect(page.getByText("1/1")).toBeVisible();
  await page.screenshot({ path: ".tmp/react/scriptLight.png", animations: "disabled" });

  // 主动拆分末章为新独立节点，原稿不变
  await button(page, "主动拆分").click();
  const splitDialog = page.getByRole("dialog", { name: "主动拆分为新文本节点" });
  await expect(splitDialog).toBeVisible();
  await splitDialog.getByRole("button", { name: "拆分为新节点", exact: true }).click();
  await expect(splitDialog).toHaveCount(0);

  // 按章或选段交给助手（附加 S + range，不将百万字全文粘贴到输入框）
  await button(page, "按章或选段交给助手").click();
  await expect(page.getByRole("complementary", { name: "AI 对话" })).toBeVisible();
  await expect(page.getByText("长篇小说")).toBeVisible();
  expect(await page.getByRole("textbox", { name: "消息", exact: true }).inputValue()).toBe("");
  const updatedCanvas = await files.canvas();
  expect(updatedCanvas.nodes).toHaveLength(2);
  expect(await files.read(updatedCanvas.nodes[1].data.textPath)).toBe("# 终章 归来\n归来🌙与星辰。");
});
