import { expect, type Page } from "@playwright/test";

const ADMIN_ACCOUNT = {
  username: "e2e_sys_admin",
  password: "TakeOneE2eAdmin!2026",
};

/**
 * 在共享 BrowserIT 进程中确保拿到系统管理员会话：
 * 首次执行时注册成为首个系统管理员，后续 spec 复用登录态，避免多文件 E2E 执行顺序冲突。
 */
export async function loginOrBootstrapAdmin(page: Page): Promise<{
  username: string;
  password: string;
  role: string;
}> {
  let authResp = await page.request.post("/api/auth/login", { data: ADMIN_ACCOUNT });
  if (!authResp.ok()) {
    authResp = await page.request.post("/api/auth/register", { data: ADMIN_ACCOUNT });
  }
  await expect(authResp).toBeOK();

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

  const me = await page.request.get("/api/auth/me");
  await expect(me).toBeOK();
  const payload = await me.json();
  return { ...ADMIN_ACCOUNT, role: payload.data.role as string };
}
