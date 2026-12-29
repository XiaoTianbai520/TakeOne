import { expect, test } from "../browserTest";
import { configuredMember } from "./account";
import { uploadFixture } from "./placement";

test("个人媒体保存、同名冲突和跨项目复用", async ({ page }) => {
  test.setTimeout(90000);
  await configuredMember(page, "personal_83");
  const button = (name: string) => page.getByRole("button", { name, exact: true });
  const input = (name: string) => page.getByRole("textbox", { name, exact: true });
  async function project(name: string) {
    const created = await page.request.post("/api/workspaces/projects", { data: { name } });
    return (await created.json()).data.id;
  }
  await uploadFixture(page, await project("第一集"), "海岸.png");
  const next = await project("第二集");
  await uploadFixture(page, next, "夕阳.png");
  await page.goto("/#/home");
  await button("素材库").click();
  await expect(button("生成历史")).toHaveAttribute("aria-pressed", "true");
  await button("我上传的").click();
  const search = input("搜索素材名称");
  await search.fill("夕阳.PNG");
  await expect(button("查看 海岸.png")).toHaveCount(0);
  await expect(button("查看 夕阳.png")).toBeVisible();
  await search.clear();
  for (const name of ["海岸.png", "夕阳.png"]) {
    await page.getByRole("checkbox", { name: "选择 " + name }).check({ force: true });
  }
  await button("保存到素材库").click();
  await button("新建文件夹").click();
  await input("文件夹名称").fill("外景");
  await button("创建").click();
  await button("确认保存").click();
  await button("我保存的").click();
  await search.fill("海岸");
  await expect(button("查看 夕阳.png")).toHaveCount(0);
  await expect(button("查看 海岸.png")).toBeVisible();
  await search.clear();
  for (const name of ["海岸.png", "夕阳.png"]) {
    await page.getByRole("checkbox", { name: "选择 " + name }).check({ force: true });
  }
  await button("移至文件夹").click();
  await button("确认移动").click();
  await expect(page.getByRole("status")).toHaveText("已移动 2 项");
  await page.getByRole("button", { name: /筛选文件夹/ }).click();
  await page.getByRole("option", { name: "根目录" }).click();
  for (const name of ["海岸.png", "夕阳.png"]) {
    await page.getByRole("checkbox", { name: "选择 " + name }).check({ force: true });
  }
  await button("移至文件夹").click();
  await page.getByRole("button", { name: /目标文件夹/ }).click();
  await page.getByRole("option", { name: "外景" }).click();
  await button("确认移动").click();
  await expect(button("查看 海岸.png")).toHaveCount(0);
  await expect(button("查看 夕阳.png")).toHaveCount(0);
  await page.getByRole("button", { name: /筛选文件夹/ }).click();
  await page.getByRole("option", { name: "全部文件夹" }).click();
  await button("查看 海岸.png").click();
  const detail = page.getByRole("dialog", { name: "个人素材详情" });
  await expect(detail).toContainText("外景");
  await expect(detail).toContainText("保存时间");
  await expect(detail.getByRole("img")).toHaveJSProperty("naturalWidth", 1);
  const [download] = await Promise.all([page.waitForEvent("download"), detail.getByRole("link", { name: "下载" }).click()]);
  expect(await download.failure()).toBeNull();
  await button("移动或改名").click();
  await input("素材名称").fill("夕阳.png");
  await button("确认修改").click();
  await expect(page.getByRole("alert")).toContainText("同名");
  await input("素材名称").fill("远景.png");
  await page.getByRole("button", { name: /目标文件夹/ }).click();
  await page.getByRole("option", { name: "根目录" }).click();
  await button("确认修改").click();
  await expect(detail).toContainText("根目录");
  await expect(detail).toContainText("海岸.png");
  await page.goto("/#/workspace?projectId=" + next);
  await button("素材库").click();
  await button("我保存的").click();
  await page.getByRole("button", { name: /筛选文件夹/ }).click();
  await page.getByRole("option", { name: "外景" }).click();
  await expect(button("查看 夕阳.png")).toBeVisible();
  await expect(button("查看 远景.png")).toHaveCount(0);
  await button("查看 夕阳.png").click();
  await button("添加到画布").click();
  await button("确认分享并添加").click();
  await expect(page.locator(".react-flow__node")).toHaveCount(1);
  await button("素材库").click();
  await button("我上传的").click();
  await button("查看 夕阳.png").click();
  await button("保存到素材库").click();
  await button("确认保存").click();
  await button("关闭详情").click();
  await button("我保存的").click();
  // 画布弹窗会记住「外景」筛选，切到全部文件夹才能同时看到根目录的副本。
  await expect(page.getByRole("button", { name: /外景.*筛选文件夹/ })).toBeVisible();
  await page.getByRole("button", { name: /筛选文件夹/ }).click();
  await page.getByRole("option", { name: "全部文件夹" }).click();
  await expect(button("查看 夕阳.png")).toHaveCount(2);
});

test("首页素材库跨分页名称搜索，批量移动重名时整批回滚并可重试", async ({ page }) => {
  test.setTimeout(90000);
  await configuredMember(page, "library_move_search");
  const project = await page.request.post("/api/workspaces/projects", { data: { name: "跨页查找" } });
  const projectId = (await project.json()).data.id;
  const first = await uploadFixture(page, projectId, "晨光_A.png");
  const second = await uploadFixture(page, projectId, "山谷.png");
  for (let i = 0; i < 35; i++) await uploadFixture(page, projectId, "近景-" + i + ".png");
  const base = "/api/asset-library";
  const folder = await page.request.post(base + "/folders", { data: { scope: "personal", name: "素材备选" } });
  const folderId = (await folder.json()).data.id;
  const sources = [{ ...first, name: "晨光" }, { ...second, name: "山谷" }];
  for (const data of [{ folderId, sources }, { folderId: "root", sources: [sources[1]] }]) {
    await expect(await page.request.post(base + "/saved", {
      data: { ...data, idempotencyKey: crypto.randomUUID() },
    })).toBeOK();
  }

  const button = (name: string) => page.getByRole("button", { name, exact: true });
  await page.goto("/#/home?view=library&tab=uploads");
  await expect(page.getByText("共 37 项")).toBeVisible();
  await expect(button("加载更多")).toBeVisible();
  await expect(button("查看 晨光_A.png")).toHaveCount(0);
  const search = page.getByLabel("搜索素材名称");
  await search.fill("晨光_a.PNG");
  await expect(button("查看 晨光_A.png")).toBeVisible();
  await expect(page.getByText("共 1 项")).toBeVisible();
  await expect(button("加载更多")).toHaveCount(0);
  await page.screenshot({ path: ".tmp/react/home-library-search.png", animations: "disabled" });

  await button("我保存的").click();
  await page.getByRole("button", { name: /筛选文件夹/ }).click();
  await page.getByRole("option", { name: "素材备选" }).click();
  for (const { name } of sources) {
    await page.getByRole("checkbox", { name: "选择 " + name, exact: true }).check({ force: true });
  }
  await button("移至文件夹").click();
  await button("确认移动").click();
  const move = page.getByRole("dialog", { name: "移至文件夹" });
  await expect(move.getByRole("alert")).toContainText("同名");
  await page.screenshot({ path: ".tmp/react/home-library-conflict.png", animations: "disabled" });
  const original = async () => (await (await page.request.get(base + "/saved", { params: { folderId } })).json()).data;
  expect((await original()).total).toBe(2);
  await move.getByRole("button", { name: "新建文件夹" }).click();
  await page.getByLabel("文件夹名称").fill("复核通过");
  await button("创建").click();
  await expect(move.getByRole("button", { name: /复核通过.*目标文件夹/ })).toBeVisible();
  await button("确认移动").click();
  await expect(page.getByText("已移动 2 项")).toBeVisible();
  expect((await original()).total).toBe(0);
});
