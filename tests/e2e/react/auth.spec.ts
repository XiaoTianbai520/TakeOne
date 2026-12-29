import { expect, test } from "../browserTest";
import { loginOrBootstrapAdmin } from "../e2eAdmin";
import { logoutFromAccountMenu } from "./account";

test("已有账号登录失败可重试，刷新恢复会话，退出后无法返回首页", async ({ page }) => {
  const admin = await loginOrBootstrapAdmin(page);
  await page.context().clearCookies();
  await page.goto("/#/home");
  await expect(page).toHaveURL(/#\/login/);
  await page.getByLabel("用户名").fill(admin.username);
  const password = page.getByLabel("密码", { exact: true });
  await page.screenshot({ path: ".tmp/react/login.png", animations: "disabled" });
  await password.fill("incorrect");
  await password.press("Enter");
  await expect(page.getByRole("alert")).toContainText("用户名或密码不正确");
  await password.fill(admin.password);
  await page.getByRole("button", { name: "登录", exact: true }).click();
  await expect(page).toHaveURL(/#\/home$/);
  await page.reload();
  await logoutFromAccountMenu(page);
  await page.goto("/#/home");
  await expect(page).toHaveURL(/#\/login/);
  expect((await page.request.get("/api/auth/me")).status()).toBe(401);
});

test("新账号可以修正确认密码，记住登录后进入独立引导", async ({ page }) => {
  await loginOrBootstrapAdmin(page);
  await page.context().clearCookies();
  await page.setViewportSize({ width: 1280, height: 720 });
  await page.goto("/#/login");
  await page.getByRole("button", { name: "创建账号" }).click();
  await page.screenshot({ path: ".tmp/react/register.png", animations: "disabled" });
  await page.getByLabel("用户名").fill("new_user_67");
  await page.getByLabel("昵称", { exact: false }).fill("创作者");
  await page.getByLabel("密码", { exact: true }).fill("TestUser!123");
  const confirm = page.getByLabel("确认密码", { exact: true });
  await confirm.fill("TestUser!122");
  await page.getByText("记住我").click();
  const submit = page.getByRole("button", { name: "注册并登录" });
  await expect(submit).toBeInViewport();
  await submit.click();
  await expect(page.getByRole("alert")).toContainText("两次输入的密码不一致");
  await confirm.fill("TestUser!123");
  await submit.click();
  await expect(page).toHaveURL(/#\/hello$/);
  const session = (await page.context().cookies()).find(cookie => cookie.name === "takeOneSession");
  expect(session?.expires).toBeGreaterThan(Date.now() / 1000 + 28 * 86400);
  await page.reload();
  await expect(page.getByRole("heading", { name: /文本模型/ })).toBeVisible();
});

test("退出后其他标签页同步清除账号内容", async ({ page }) => {
  await loginOrBootstrapAdmin(page);
  await page.goto("/#/home");
  const other = await page.context().newPage();
  await other.goto("/#/home");
  await expect(other.getByRole("button", { name: "设置", exact: true })).toBeVisible();
  await page.getByRole("button", { name: "收起导航" }).click();
  await logoutFromAccountMenu(page);
  await expect(other).toHaveURL(/#\/login$/);
  await expect(other.getByRole("heading", { name: "登录工作台" })).toBeVisible();
});
