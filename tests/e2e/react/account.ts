import { expect, type Page } from "@playwright/test";
import { loginOrBootstrapAdmin } from "../e2eAdmin";

export async function logoutFromAccountMenu(page: Page) {
  await page.getByRole("button", { name: "账号菜单", exact: true }).click();
  await page.getByRole("menuitem", { name: "退出登录", exact: true }).click();
  await expect(page).toHaveURL(/#\/login$/);
}

export async function registerMember(page: Page, username: string) {
  await loginOrBootstrapAdmin(page);
  await page.context().clearCookies();
  const credentials = { username, password: "TestMember!123" };
  const response = await page.request.post("/api/auth/register", { data: credentials });
  await expect(response).toBeOK();
  const { data } = await response.json();
  expect(data.role).toBe("user");
  return { ...credentials, id: data.id as number };
}

export async function configuredMember(page: Page, username: string) {
  const member = await registerMember(page, username);
  const saved = await page.request.put("/api/settings/save", {
    data: {
      settings: {
        providers: [{
          id: "local",
          label: "测试文本模型",
          protocol: "openai-completions",
          apiUrl: "http://127.0.0.1:1/v1",
          apiKey: "local-only",
          enabled: true,
          models: [{ id: "studio", label: "测试助手" }],
        }],
      },
    },
  });
  await expect(saved).toBeOK();
  return member;
}
