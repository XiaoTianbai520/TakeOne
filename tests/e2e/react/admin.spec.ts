import { expect, test, type Page } from "@playwright/test";
import { loginOrBootstrapAdmin } from "../e2eAdmin";
import { configuredMember } from "./account";

const button = (page: Page, name: string) => page.getByRole("button", { name, exact: true });

async function openAdmin(page: Page) {
  await loginOrBootstrapAdmin(page);
  await page.goto("/#/home");
  await button(page, "设置").click();
  await button(page, "系统管理").click();
}

test("系统管理仅管理员可见，项目所有者仍是普通成员", async ({ page, browser }) => {
  const owner = await configuredMember(page, "admin_project_owner");
  const created = await page.request.post("/api/workspaces/projects", { data: { name: "未授权给系统管理员的项目" } });
  await expect(created).toBeOK();
  const projectId = (await created.json()).data.id;
  await page.goto("/#/home");
  await button(page, "设置").click();
  await expect(page.getByRole("dialog", { name: "设置" })).toBeVisible();
  await expect(button(page, "系统管理")).toHaveCount(0);
  for (const [method, url, data] of [
    ["GET", "/api/admin/users"], ["POST", "/api/admin/users", { username: "cannot_create", password: owner.password }],
    ["PATCH", "/api/admin/users/" + owner.id, { role: "admin" }],
    ["DELETE", "/api/admin/users/" + owner.id, { confirmUsername: owner.username }],
    ["GET", "/api/admin/settings"], ["PUT", "/api/admin/settings", { allowRegistration: false }],
    ["GET", "/api/ffmpeg/progress"], ["POST", "/api/ffmpeg/download", { source: "github" }], ["POST", "/api/ffmpeg/cancel", {}],
  ] as const) {
    const response = await page.request.fetch(url, { method, data });
    expect(response.status(), method + " " + url).toBe(403);
    expect((await response.json()).data.code).toBe("FORBIDDEN_ROLE");
  }
  const status = await page.request.get("/api/ffmpeg/status");
  expect((await status.json()).data).toEqual({ ready: expect.any(Boolean) });

  const admin = await browser.newPage({ viewport: { width: 1280, height: 720 } });
  try {
    await openAdmin(admin);
    await expect(admin.getByRole("switch", { name: "允许新用户公开注册" })).toBeChecked();
    await admin.getByLabel("搜索账号").fill(owner.username);
    await admin.getByLabel("搜索账号").press("Enter");
    const row = admin.getByRole("row").filter({ hasText: owner.username });
    await expect(row).toContainText("拥有 1");
    await expect(row.getByRole("button", { name: "管理" })).toBeInViewport();
    for (const url of ["/api/workspaces/check?projectId=" + projectId, "/api/workspaces/projects/" + projectId + "/members"]) {
      expect((await admin.request.get(url)).status()).toBe(403);
    }
    await admin.screenshot({ path: ".tmp/react/admin-dark.png", animations: "disabled" });
  } finally {
    await admin.close();
  }
});

test("系统管理关闭注册后手动创建账号，调整角色并撤销登录，核对归属后删除", async ({ page, browser }) => {
  const username = "managed_member";
  const password = "LocalTest!123";
  const member = await browser.newPage();
  await openAdmin(page);
  const row = page.getByRole("row").filter({ hasText: username });
  const manage = row.getByRole("button", { name: "管理" });
  try {
    const registration = page.getByRole("switch", { name: "允许新用户公开注册" });
    await page.getByText("允许新用户公开注册").click();
    await expect(registration).not.toBeChecked();
    await member.goto("/#/login");
    await expect(member.getByText(/公开注册已关闭/)).toBeVisible();
    await button(page, "创建账号").click();
    const dialog = page.getByRole("dialog", { name: "创建账号" });
    await dialog.getByLabel("用户名").fill(username);
    await dialog.getByLabel("初始密码").fill(password);
    await button(page, "创建").click();
    await expect(dialog).toHaveCount(0);
    await page.getByText("允许新用户公开注册").click();
    await expect(registration).toBeChecked();

    await page.getByLabel("搜索账号").fill(username);
    await button(page, "搜索").click();
    await expect(row).toContainText("普通成员");
    const login = (password: string) => member.request.post("/api/auth/login", { data: { username, password } });
    await expect(await login(password)).toBeOK();
    const owned = await member.request.post("/api/workspaces/projects", { data: { name: "重置后仍归我所有" } });
    await expect(owned).toBeOK();
    const projectUrl = "/api/workspaces/check?projectId=" + (await owned.json()).data.id;
    for (const [action, code] of [["设为系统管理员", 200], ["设为普通成员", 403]] as const) {
      await manage.click();
      await button(page, action).click();
      await button(page, "确认变更").click();
      await expect(page.getByRole("dialog", { name: "管理账号" })).toHaveCount(0);
      expect((await member.request.get("/api/admin/users")).status()).toBe(code);
    }
    await manage.click();
    await button(page, "停用账号").click();
    await button(page, "确认停用").click();
    await expect(row).toContainText("已停用");
    expect((await member.request.get("/api/auth/me")).status()).toBe(401);
    await manage.click();
    await button(page, "启用账号").click();
    await button(page, "确认启用").click();
    await expect(row).toContainText("已启用");
    await expect(await login(password)).toBeOK();
    await manage.click();
    await button(page, "重置密码").click();
    await page.getByLabel("新密码", { exact: true }).fill(password + "A");
    await button(page, "确认重置").click();
    await expect(page.getByRole("dialog", { name: "管理账号" })).toHaveCount(0);
    expect((await member.request.get("/api/auth/me")).status()).toBe(401);
    await expect(await login(password + "A")).toBeOK();
    expect((await (await member.request.get(projectUrl)).json()).data.role).toBe("owner");

    await manage.click();
    await button(page, "删除账号").click();
    await expect(page.getByText(/拥有的 1 个项目/)).toBeVisible();
    const confirm = page.getByLabel("确认用户名");
    await confirm.fill(username + "_wrong");
    await expect(button(page, "永久删除")).toBeDisabled();
    await confirm.fill(username);
    await button(page, "永久删除").click();
    await expect(row).toHaveCount(0);
    await expect(page.getByText("没有匹配的账号")).toBeVisible();
    expect((await member.request.get("/api/auth/me")).status()).toBe(401);
  } finally {
    await page.request.put("/api/admin/settings", { data: { allowRegistration: true } });
    await member.close();
  }
});


test("系统管理查看合成环境，选择下载线路并取消安装", async ({ page }) => {
  await openAdmin(page);
  const response = await page.request.get("/api/ffmpeg/status");
  await expect(response).toBeOK();
  const status = (await response.json()).data;
  expect(Object.keys(status.tools).sort()).toEqual(["ffmpeg", "ffprobe"]);

  // 读取服务端的实际诊断。替换安装与进度响应，避免下载二进制文件或改动服务器环境。
  let download = { phase: "idle", received: 0, total: 1024 };
  let source = "";
  await page.route("**/api/ffmpeg/*", route => {
    const action = route.request().url().split("/").pop();
    if (action === "download") {
      source = route.request().postDataJSON().source;
      download.phase = "downloading";
    }
    if (action === "progress") download.received = 512;
    if (action === "cancel") download.phase = "cancelled";
    const data = action === "status" ? {
      ...status, download, supported: true, sources: [
        { id: "npmmirror", label: "镜像线路", available: true },
        { id: "github", label: "GitHub 上游", available: true },
      ],
    } : download;
    return route.fulfill({ json: { code: 200, data } });
  });
  await button(page, "外观").click();
  await page.getByText("浅色", { exact: true }).click();
  await button(page, "系统管理").click();
  await page.getByRole("tab", { name: "合成环境" }).click();
  await expect(page.getByText("ffprobe", { exact: true })).toBeVisible();
  await page.getByRole("button", { name: /FFmpeg 下载源/ }).click();
  await page.getByRole("option", { name: "GitHub 上游" }).click();
  await page.getByRole("button", { name: /下载并安装|重新安装/ }).click();
  await expect(page.getByText(/50%/)).toBeVisible();
  expect(source).toBe("github");
  await page.screenshot({ path: ".tmp/react/admin-light.png", animations: "disabled" });
  await button(page, "取消下载").click();
  await expect(page.getByText("已取消", { exact: true })).toBeVisible();
});

test("系统管理权限被撤销后，已打开的面板移除账号信息和管理入口", async ({ page, browser }) => {
  const account = await configuredMember(page, "former_admin");
  const admin = await browser.newPage();
  try {
    await loginOrBootstrapAdmin(admin);
    const role = (role: string) => admin.request.patch("/api/admin/users/" + account.id, { data: { role } });
    await expect(await role("admin")).toBeOK();
    await page.goto("/#/home");
    await button(page, "设置").click();
    await button(page, "系统管理").click();
    await expect(page.getByRole("grid", { name: "系统账号" })).toBeVisible();
    await expect(await role("user")).toBeOK();
    await page.getByLabel("搜索账号").fill("former_admin");
    await button(page, "搜索").click();
    await expect(button(page, "系统管理")).toHaveCount(0);
    await expect(page.getByRole("grid", { name: "系统账号" })).toHaveCount(0);
    await expect(page.getByRole("dialog", { name: "设置" })).toBeVisible();
    await expect(await page.request.get("/api/auth/me")).toBeOK();
  } finally {
    await admin.close();
  }
});
