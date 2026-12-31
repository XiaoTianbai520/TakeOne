import { expect, test, type Page } from "../browserTest";
import { configuredMember } from "./account";

const button = (page: Page, name: string) => page.getByRole("button", { name, exact: true });
const nodes = (page: Page) => page.getByRole("application", { name: "画布", includeHidden: true })
  .getByRole("article", { includeHidden: true });
const png = Buffer.from("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aXe0AAAAASUVORK5CYII=", "base64");

test("画布副本批量放入、重名和撤销", async ({ page }) => {
  test.setTimeout(100000);
  await configuredMember(page, "placement_81");
  const project = (await (await page.request.post("/api/workspaces/projects", { data: { name: "第二集" } })).json()).data;
  const root = "/api/workspaces/files/read?projectId=" + project.id + "&path=";
  await page.goto("/#/workspace?projectId=" + project.id);
  await button(page, "素材库").click();
  await button(page, "我上传的").click();
  const [chooser] = await Promise.all([page.waitForEvent("filechooser"), button(page, "上传媒体").click()]);
  await chooser.setFiles(["夏禾", "林川"].map(name => ({ name: name + ".png", mimeType: "image/png", buffer: png })));
  for (const name of ["夏禾", "林川"]) {
    await page.getByRole("checkbox", { name: "选择 " + name + ".png" }).check({ force: true });
  }
  await expect(page.getByRole("dialog", { name: "素材库" }).getByText("添加后项目成员可见", { exact: true })).toBeVisible();
  await expect(nodes(page)).toHaveCount(0);
  await button(page, "添加到画布").press("Enter");
  await expect(nodes(page)).toHaveCount(2);
  await expect(page.getByRole("dialog", {name:"确认添加到画布"})).toHaveCount(0);
  await button(page, "撤销").click();
  await expect(nodes(page)).toHaveCount(0);
  await page.goto("/#/home");
  await button(page, "素材库").click();
  await button(page, "我上传的").click();
  for (const name of ["夏禾", "林川"]) {
    await page.getByRole("checkbox", { name: "选择 " + name + ".png" }).check({ force: true });
  }
  await button(page, "添加到画布").click();
  await button(page, "第二集").click();
  await button(page, "新建画布").click();
  await page.getByRole("textbox", { name: "画布名称" }).fill("海边");
  await page.getByRole("dialog",{name:"选择目标画布"}).getByRole("button",{name:"添加到画布"}).click();
  await expect(nodes(page)).toHaveCount(2);
  for (let i = 1; i <= 2; i++) {
    await button(page, "素材库").click();
    await button(page, "我上传的").click();
    await button(page, "查看 夏禾.png").click();
    await button(page, "添加到画布").click();
    await expect(nodes(page)).toHaveCount(2 + i);
  }
  const readCanvas = async () => (await page.request.get(root + encodeURIComponent("海边.json"))).json();
  await page.reload();
  await expect(nodes(page)).toHaveCount(4);
  const canvas = await readCanvas();
  expect(canvas.nodes.map((n: { data: { label: string } }) => n.data.label)).toEqual(["夏禾", "林川", "夏禾 1", "夏禾 2"]);
  expect(await (await page.request.get(root + canvas.nodes[0].data.outputs.image.value.url)).body()).toEqual(png);
  // 重新打开时视口可能仍聚焦最后放入的节点，先让首个节点的操作区离开左侧工具栏。
  await button(page, "适应画布").click();
  await button(page, "重命名 夏禾").click();
  await page.getByRole("textbox", { name: "资产名称" }).fill("林川");
  await button(page, "确定").click();
  await expect(page.getByRole("alert")).toContainText("同名");
  await button(page, "取消").click();
  await button(page, "删除 夏禾").click();
  await expect(nodes(page)).toHaveCount(3);
  await expect(page.getByText("已保存", { exact: true })).toBeVisible();
  await button(page, "撤销").click();
  await expect(nodes(page)).toHaveCount(4);
  await expect(page.getByText("已保存", { exact: true })).toBeVisible();
  await page.reload();
  await expect(page.getByRole("img", { name: "夏禾", exact: true })).toBeVisible();
  await button(page, "复制 夏禾").click();
  await expect(nodes(page)).toHaveCount(5);
  await button(page, "重命名 夏禾 3").click();
  await page.getByRole("textbox", { name: "资产名称" }).fill("海边的夏禾");
  await button(page, "确定").click();
  await expect(page.getByText("已保存", { exact: true })).toBeVisible();
  await page.reload();
  await expect(page.getByRole("img", { name: "海边的夏禾", exact: true })).toBeVisible();
  const afterCopy = await readCanvas();
  expect(afterCopy.nodes[0]).toEqual(canvas.nodes[0]);
  expect(afterCopy.nodes[4].id).not.toEqual(canvas.nodes[0].id);
  const uploads = (await (await page.request.get("/api/asset-library/my-uploads")).json()).data;
  expect(uploads.total).toBe(2);
});

test("画布副本从首页放入已有画布", async ({ page }) => {
  const { uploadFixture, placeFixtures } = await import("./placement");
  await configuredMember(page, "placement_existing_81");
  const project = (await (await page.request.post("/api/workspaces/projects", { data: { name: "剧组" } })).json()).data;
  const source = await uploadFixture(page, project.id);
  const ids = await placeFixtures(page, project.id, "车站.json", [source], true);
  expect(ids).toHaveLength(1);
  await page.goto("/#/home");
  await button(page, "素材库").click();
  await button(page, "我上传的").click();
  await button(page, "查看 夏禾.png").click();
  await button(page, "添加到画布").click();
  await button(page, "剧组").click();
  await button(page, "车站").click();
  await page.getByRole("dialog",{name:"选择目标画布"}).getByRole("button",{name:"添加到画布"}).click();
  await expect(nodes(page)).toHaveCount(2);
  await expect(page.getByRole("img", { name: "夏禾 1" })).toBeVisible();
  await button(page,"撤销").click();
  await expect(nodes(page)).toHaveCount(1);
  await expect(page.getByRole("img", { name: "夏禾", exact: true })).toBeVisible();
});
