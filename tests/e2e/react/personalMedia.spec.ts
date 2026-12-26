import { expect, test } from "@playwright/test";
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
  for (const name of ["海岸.png", "夕阳.png"]) {
    await page.getByRole("checkbox", { name: "选择 " + name }).check({ force: true });
  }
  await button("保存到素材库").click();
  await button("新建文件夹").click();
  await input("文件夹名称").fill("外景");
  await button("创建").click();
  await button("确认保存").click();
  await button("我保存的").click();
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
  await expect(button("查看 夕阳.png")).toHaveCount(2);
});
