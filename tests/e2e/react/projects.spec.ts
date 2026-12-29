import { expect, test, type Page } from "../browserTest";
import { configuredMember } from "./account";

const projects = "/api/workspaces/projects";
const button = (page: Page, name: string) => page.getByRole("button", { name, exact: true });
const project = (page: Page, name: string) => page.getByRole("link", { name: "打开项目 " + name, exact: true });

async function create(page: Page, name: string) {
  await button(page, "空白项目").click();
  const field = page.getByRole("textbox", { name: "项目名称" });
  await field.fill(name);
  await field.press("Enter");
  await expect(page).toHaveURL(/#\/workspace\?projectId=[1-9]\d*$/);
  return page.url();
}

test("项目首页折叠导航、创建、按最近访问排序、重命名和确认删除", async ({ page }) => {
  await configuredMember(page, "projects_owner_69");
  await page.setViewportSize({width: 1280, height: 720});
  await page.goto("/#/home");
  await button(page, "收起导航").click();
  await button(page, "项目").click();
  await expect(page.getByRole("heading", {name: "全部项目"})).toBeVisible();
  await button(page, "展开导航").click();
  await button(page, "首页").click();
  const first = await create(page, "车站");
  await page.goto("/#/home");
  const second = await create(page, "第二集");
  expect(second).not.toBe(first);
  await page.goto("/#/home");
  await project(page, "车站").click();
  await expect(page).toHaveURL(first);
  await expect(button(page, "切换画布")).toContainText("画布1");
  await expect.poll(async () => {
    const {data} = await (await page.request.get(projects)).json();
    return data[0].name;
  }).toBe("车站");
  await page.goto("/#/home");
  await expect(page.getByRole("link", { name: /^打开项目/ }).first()).toHaveAccessibleName("打开项目 车站");
  const card = project(page, "车站");
  await expect(card).toContainText("1 个画布");
  await expect.poll(() => card.getByTitle("默认封面").evaluate(image => (image as HTMLImageElement).naturalWidth)).toBeGreaterThan(0);
  await page.mouse.move(1, 1);
  const members = button(page, "项目成员 车站");
  const actionOpacity = () => members.evaluate(node => getComputedStyle(node.parentElement!).opacity);
  await expect.poll(actionOpacity).toBe("0");
  await page.screenshot({path: ".tmp/react/projects.png", animations: "disabled"});
  await card.hover();
  await expect.poll(actionOpacity).toBe("1");
  await page.mouse.move(1, 1);
  await card.focus();
  await page.keyboard.press("Tab");
  await expect(members).toBeFocused();
  await expect.poll(actionOpacity).toBe("1");
  await button(page, "项目").click();
  await button(page, "设置").click();
  await page.getByText("浅色", { exact: true }).click();
  await expect(page.locator("body")).toHaveCSS("color-scheme", "light");
  await page.keyboard.press("Escape");
  await expect(card).toContainText("1 个画布");
  const search = page.getByRole("textbox", { name: "搜索项目" });
  await search.fill("车站");
  await expect(project(page, "第二集")).toHaveCount(0);
  await button(page, "清空搜索").click();
  await expect(search).toBeFocused();
  await expect(project(page, "第二集")).toBeVisible();
  await card.hover();
  await expect(card.getByText(/^所有者 · .+/)).toHaveCSS("opacity", "1");
  await expect(button(page, "重命名 车站")).toBeInViewport();
  await page.screenshot({ path: ".tmp/react/projectList.png", animations: "disabled" });
  await button(page, "重命名 车站").click();
  await page.getByRole("textbox", { name: "项目名称" }).fill("第三集");
  await button(page, "保存").click();
  await expect(project(page, "第三集")).toHaveAttribute("href", first.slice(first.indexOf("#")));
  await button(page, "删除项目 第三集").click();
  await button(page, "取消").click();
  await page.reload();
  await expect(project(page, "第三集")).toBeVisible();
  await button(page, "删除项目 第三集").click();
  await button(page, "确认删除").click();
  await expect(project(page, "第三集")).toHaveCount(0);
  await page.reload();
  await expect(project(page, "第二集")).toBeVisible();
  await expect(project(page, "第三集")).toHaveCount(0);
});

async function invite(page: Page, username: string) {
  await page.getByRole("textbox", { name: "用户名" }).fill(username);
  await button(page, "邀请成员").click();
  await expect(page.getByRole("listitem").filter({ hasText: username })).toContainText("编辑者");
}

test("项目协作按角色邀请、改名、降级、移除，已打开的页面同步失权", async ({ page: owner, browser }) => {
  test.setTimeout(90000);
  const manager = await browser.newPage();
  const editor = await browser.newPage();
  try {
    const a = await configuredMember(owner, "team_owner_69");
    const b = await configuredMember(manager, "team_mgr_69");
    const c = await configuredMember(editor, "team_editor_69");
    const {data} = await (await owner.request.post(projects, { data: { name: "合作" } })).json();
    const url = projects + "/" + data.id;
    const members = url + "/members";
    await owner.request.post(projects, { data: { name: "私人" } });
    await owner.goto("/#/home");
    await button(owner, "项目成员 合作").click();
    await invite(owner, b.username);
    await button(owner, "设为管理员 " + b.username).click();
    await expect(button(owner, "设为编辑者 " + b.username)).toBeVisible();
    await manager.goto("/#/home");
    await expect(project(manager, "合作")).toBeVisible();
    await expect(project(manager, "私人")).toHaveCount(0);
    await expect(button(manager, "删除项目 合作")).toHaveCount(0);
    expect((await manager.request.delete(url)).status()).toBe(403);
    await button(manager, "项目成员 合作").click();
    await invite(manager, c.username);
    await expect(button(manager, "设为管理员 " + c.username)).toHaveCount(0);
    expect((await manager.request.patch(members + "/" + c.id, {data: {role: "manager"}})).status()).toBe(403);
    await manager.keyboard.press("Escape");
    await button(manager, "重命名 合作").click();
    await manager.getByRole("textbox", { name: "项目名称" }).fill("新片");
    await button(manager, "保存").click();
    await expect(project(manager, "新片")).toBeVisible();

    await editor.goto("/#/home");
    await button(editor, "项目成员 新片").click();
    await expect(editor.getByRole("listitem").filter({hasText: a.username})).toContainText("所有者");
    await expect(button(editor, "邀请成员")).toHaveCount(0);
    expect((await editor.request.post(members, {data: { username: "outsider", role: "editor" }})).status()).toBe(403);
    expect((await editor.request.delete(members + "/" + b.id)).status()).toBe(403);
    await editor.keyboard.press("Escape");
    await expect(button(editor, "重命名 新片")).toHaveCount(0);
    await project(editor, "新片").click();
    const path = "/#/workspace?projectId=" + data.id;
    await expect(editor).toHaveURL(new RegExp("#/workspace\\?projectId=" + data.id + "$"));
    await button(manager, "项目成员 新片").click();
    await button(manager, "移除 " + c.username).click();
    await button(manager, "取消").click();
    await expect(await editor.request.get(members)).toBeOK();
    await button(manager, "移除 " + c.username).click();
    await button(manager, "确认移除").click();
    await expect(button(manager, "移除 " + c.username)).toHaveCount(0);
    await expect(editor.getByRole("alert")).toContainText(/无权|不是该项目成员/);
    expect((await editor.request.get(members)).status()).toBe(403);
    await editor.goto(path);
    await editor.reload();
    await expect(editor.getByRole("alert")).toContainText(/无权|不是该项目成员/);
    await button(owner, "设为编辑者 " + b.username).click();
    await expect(button(owner, "设为管理员 " + b.username)).toBeVisible();
    expect((await manager.request.patch(url, {data: {name: "越权"}})).status()).toBe(403);
    await expect(button(manager, "邀请成员")).toHaveCount(0);
    await manager.keyboard.press("Escape");
    await expect(button(manager, "重命名 新片")).toHaveCount(0);
  } finally {
    await manager.close();
    await editor.close();
  }
});

test("项目所有权只在确认后转让，原所有者可取消或确认退出", async ({ page, browser }) => {
  const other = await browser.newPage();
  try {
    const owner = await configuredMember(page, "transfer_old_69");
    const next = await configuredMember(other, "transfer_new_69");
    const { data } = await (await page.request.post(projects, { data: { name: "交接" } })).json();
    const url = projects + "/" + data.id;
    await page.goto("/#/home");
    await button(page, "项目成员 交接").click();
    await invite(page, next.username);
    await expect(button(page, "退出项目")).toHaveCount(0);
    await page.screenshot({path: ".tmp/react/members.png", animations: "disabled"});
    const transfer = button(page, "转让所有权 " + next.username);
    await transfer.click();
    await button(page, "取消").click();
    expect((await (await page.request.get(projects)).json()).data[0].ownerUserId).toBe(owner.id);
    await transfer.click();
    await button(page, "确认转让").click();
    await expect(button(page, "退出项目")).toBeVisible();
    expect((await page.request.delete(url)).status()).toBe(403);
    await other.goto("/#/home");
    await expect(button(other, "删除项目 交接")).toBeVisible();
    await button(page, "退出项目").click();
    await page.keyboard.press("Escape");
    await expect(await page.request.get(url + "/members")).toBeOK();
    await button(page, "退出项目").click();
    await button(page, "确认退出").click();
    await expect(page.getByRole("dialog")).toHaveCount(0);
    await expect(project(page, "交接")).toHaveCount(0);
    expect((await page.request.get(url + "/members")).status()).toBe(403);
  } finally {
    await other.close();
  }
});

test("项目转让后收回已打开的删除确认，并拒绝歧义项目链接", async ({ page, browser }) => {
  const other = await browser.newPage();
  try {
    await configuredMember(page, "role_change_69");
    const next = await configuredMember(other, "next_owner_69");
    const { data } = await (await page.request.post(projects, { data: { name: "权限" } })).json();
    const url = projects + "/" + data.id;
    await expect(await page.request.post(url + "/members", { data: { username: next.username } })).toBeOK();
    await page.goto("/#/home");
    await button(page, "删除项目 权限").click();
    await expect(button(page, "确认删除")).toBeVisible();
    await expect(await page.request.post(url + "/transfer", { data: { targetUserId: next.id } })).toBeOK();
    await expect(button(page, "确认删除")).toHaveCount(0);
    await expect(button(page, "删除项目 权限")).toHaveCount(0);
    await expect(project(page, "权限")).toBeVisible();
    await page.goto("/#/workspace?projectId=" + data.id + "&projectId=1");
    await expect(page.getByRole("alert")).toContainText("无效的项目 ID");
    await page.goto("/#/workspace?projectId=" + data.id + "&directory=demo");
    await expect(page.getByRole("alert")).toContainText("无效的项目 ID");
  } finally {
    await other.close();
  }
});
