import { createServer } from "node:http";
import { expect, test, type Page } from "../browserTest";
import { loginOrBootstrapAdmin } from "../e2eAdmin";
import { configuredMember, logoutFromAccountMenu, registerMember } from "./account";

async function login(page: Page, member: { username: string; password: string }) {
  await page.getByLabel("用户名").fill(member.username);
  await page.getByLabel("密码", { exact: true }).fill(member.password);
  await page.getByRole("button", { name: "登录", exact: true }).click();
  await expect(page).toHaveURL(/#\/home$/);
}

async function openPanel(page: Page, name: string) {
  await page.getByRole("button", { name: "设置", exact: true }).click();
  const dialog = page.getByRole("dialog", { name: "设置" });
  await dialog.getByRole("button", { name, exact: true }).click();
  return dialog;
}

test("个人设置 · 引导修正缺项，重登后校验已保存的模型，其他账号无法读取密钥", async ({ page }) => {
  const probes: string[] = [];
  const key = "test-" + crypto.randomUUID();
  const server = createServer((req, res) => {
    probes.push(req.method + " " + req.url);
    if (req.headers.authorization !== "Bearer " + key) return res.writeHead(401).end();
    res.writeHead(200, { "Content-Type": "application/json" }).end(JSON.stringify({ data: [{ id: "story-68" }] }));
  });
  await new Promise<void>(resolve => server.listen(0, "127.0.0.1", resolve));
  try {
    const address = server.address();
    if (!address || typeof address === "string") throw new Error("测试供应商未启动");
    const member = await registerMember(page, "model_owner_68");
    await page.setViewportSize({ width: 1280, height: 720 });
    await page.goto("/#/home");
    await expect(page).toHaveURL(/#\/hello$/);
    const enter = page.getByRole("button", { name: "保存并进入首页" });
    await expect(enter).toBeInViewport({ ratio: 1 });
    await page.getByLabel("供应商 ID").fill("local68");
    await page.getByLabel("供应商名称").fill("编剧");
    await page.getByLabel("API 地址").fill("http://127.0.0.1:" + address.port + "/v1");
    await page.getByLabel("API 密钥").fill(key);
    await enter.click();
    await expect(page.getByRole("alert")).toContainText("模型 ID");
    await page.getByLabel("模型 ID", { exact: true }).fill("story-68");
    await page.screenshot({ path: ".tmp/react/hello68.png", animations: "disabled" });
    await enter.click();
    await expect(page).toHaveURL(/#\/home$/);
    await logoutFromAccountMenu(page);
    await login(page, member);
    const panel = await openPanel(page, "文本模型");
    await panel.getByRole("button", { name: "编辑 编剧" }).click();
    await expect(panel.getByLabel("模型 ID", { exact: true })).toHaveValue("story-68");
    await panel.getByRole("button", { name: "测试连接" }).click();
    await expect(panel.getByRole("status")).toContainText("连接成功");
    expect(probes).toEqual(["GET /v1/models"]);
    await panel.getByLabel("模型显示名称").fill("分镜助手");
    await panel.getByRole("button", { name: "保存修改" }).click();
    await expect(panel.getByText("分镜助手")).toBeVisible();
    await page.keyboard.press("Escape");
    await logoutFromAccountMenu(page);
    await login(page, member);
    await expect((await openPanel(page, "文本模型")).getByText("分镜助手")).toBeVisible();
    await page.keyboard.press("Escape");
    await logoutFromAccountMenu(page);
    await registerMember(page, "model_peer_68");
    await page.reload();
    await expect(page).toHaveURL(/#\/hello$/);
    await expect(page.getByLabel("API 密钥")).toHaveValue("");
    const settings = await page.request.get("/api/settings/get");
    await expect(settings).toBeOK();
    expect(await settings.text()).not.toContain(key);
  } finally {
    server.close();
  }
});

test("个人设置 · 账号资料和界面偏好可更改，保留原有配置并使用新密码登录", async ({ page }) => {
  const member = await configuredMember(page, "profile_68");
  const before = (await (await page.request.get("/api/settings/get")).json()).data;
  const ui = { theme: "light", primaryColor: "#339966" };
  const general = { canvasEdgeColor: "#228855", canvasEdgeColorMode: "custom" };
  await expect(await page.request.put("/api/settings/save", { data: { settings: { ...before, ui, general } } })).toBeOK();
  await page.goto("/#/home");
  const panel = await openPanel(page, "个人账号");
  await panel.getByLabel("昵称").fill("灯光师");
  await panel.getByRole("button", { name: "保存资料" }).click();
  await expect(panel.getByRole("status")).toContainText("资料已保存");
  const password = "Changed-68!";
  await panel.getByLabel("当前密码").fill("wrong-password");
  await panel.getByLabel("新密码", { exact: true }).fill(password);
  await panel.getByLabel("确认新密码").fill(password);
  await panel.getByRole("button", { name: "修改密码" }).click();
  await expect(panel.getByRole("alert")).toContainText("原密码不正确");
  await panel.getByLabel("当前密码").fill(member.password);
  await panel.getByRole("button", { name: "修改密码" }).click();
  await expect(panel.getByRole("status")).toContainText("密码已修改");
  await panel.getByRole("button", { name: "界面偏好" }).click();
  await expect(panel.getByText(/自定义主题色|高亮颜色/)).toHaveCount(0);
  await panel.getByText("高亮直接连线", { exact: true }).click();
  await expect(panel.getByRole("switch", { name: "高亮直接连线" })).not.toBeChecked();
  await panel.getByRole("button", { name: "关闭设置" }).click();
  await logoutFromAccountMenu(page);
  await login(page, { ...member, password });
  await openPanel(page, "个人账号");
  await expect(panel.getByLabel("昵称")).toHaveValue("灯光师");
  const after = (await (await page.request.get("/api/settings/get")).json()).data;
  expect(after).toMatchObject({ ui, general: { ...general, canvasEdgeColorMode: "none" }, providers: before.providers });
});

test("个人设置 · 个人记忆可保存、停用和重开，冲突时不丢草稿", async ({ page }) => {
  await configuredMember(page, "memory_68");
  await page.goto("/#/home");
  const panel = await openPanel(page, "个人记忆");
  const memory = panel.getByLabel("个人记忆内容");
  await memory.fill("偏爱黑白场景");
  const save = panel.getByRole("button", { name: "保存个人记忆" });
  await save.click();
  await expect(panel.getByText("个人记忆已保存")).toBeVisible();
  await panel.getByText("启用个人记忆", { exact: true }).click();
  await expect(panel.getByRole("switch", { name: "启用个人记忆" })).not.toBeChecked();
  await page.reload();
  await openPanel(page, "个人记忆");
  await expect(memory).toHaveValue("偏爱黑白场景");
  const snapshot = await page.request.get("/api/settings/personalization/get?document=memory");
  const revision = (await snapshot.json()).data.revision;
  await expect(await page.request.put("/api/settings/personalization/save", {
    data: { document: "memory", content: "他处更新", revision },
  })).toBeOK();
  await memory.fill("本页草稿");
  await save.click();
  await expect(panel.getByRole("alert")).toContainText("草稿");
  await expect(memory).toHaveValue("本页草稿");
  await panel.getByRole("button", { name: "重新加载个人记忆" }).click();
  await panel.getByRole("button", { name: "放弃修改并加载" }).click();
  await expect(memory).toHaveValue("他处更新");
  await panel.getByRole("button", { name: "删除个人记忆" }).click();
  await panel.getByRole("button", { name: "取消" }).click();
  await expect(memory).toHaveValue("他处更新");
});

test("技能管理 · 普通项目所有者在首页和画布均无入口，管理员可全站启停并排查内置技能", async ({ page, browser }) => {
  const owner = await configuredMember(page, "skill_owner");
  const created = await page.request.post("/api/workspaces/projects", { data: { name: "分镜排查" } });
  await expect(created).toBeOK();
  const projectId = (await created.json()).data.id;
  const management: string[] = [];
  page.on("request", request => {
    if (request.url().includes("/api/skills/")) management.push(request.url());
  });
  for (const route of ["/#/home", "/#/workspace?projectId=" + projectId]) {
    await page.goto(route);
    const panel = await openPanel(page, "个人记忆");
    await expect(panel.getByRole("button", { name: /技能/ })).toHaveCount(0);
    await page.screenshot({ path: ".tmp/react/skills-user-" + (route.includes("home") ? "home" : "canvas") + ".png", animations: "disabled" });
    await panel.getByRole("button", { name: "关闭设置" }).click();
  }
  expect(management).toEqual([]);
  const enabled = async () => {
    const reply = await page.request.get("/api/agent/skills", { params: { projectId } });
    await expect(reply).toBeOK();
    return (await reply.json()).data.some((item: {name: string}) => item.name === "workflow");
  };
  expect(await enabled()).toBe(true);
  const admin = await browser.newPage({ viewport: { width: 1280, height: 720 } });
  try {
    await loginOrBootstrapAdmin(admin);
    await admin.goto("/#/home");
    const panel = await openPanel(admin, "技能管理");
    const row = panel.getByRole("article", { name: "workflow", exact: true });
    await expect(row.getByRole("switch", { name: /全站启用/ })).toBeChecked();
    await expect(panel.getByLabel("本地技能文件")).toHaveCount(0);
    await admin.screenshot({ path: ".tmp/react/skills-admin.png", animations: "disabled" });
    await row.getByText("全站启用", { exact: true }).click();
    await expect(row.getByRole("switch")).not.toBeChecked();
    await expect.poll(enabled).toBe(false);
    const download = admin.waitForEvent("download");
    await row.getByRole("button", { name: "导出" }).click();
    expect((await download).suggestedFilename()).toBe("workflow.zip");
    await row.getByRole("button", { name: "查看" }).click();
    await expect(panel.getByLabel("技能文件内容")).toHaveValue(/name: workflow/);
    await expect(panel.getByLabel("技能文件内容")).toHaveJSProperty("readOnly", true);
    await expect(panel.getByRole("button", { name: "保存文件" })).toHaveCount(0);
    const files = panel.getByRole("navigation", { name: "技能文件" });
    await files.getByRole("button", { name: "references/assets.md", exact: true }).click();
    await expect(panel.getByLabel("技能文件内容")).toHaveValue(/角色、场景与道具资产/);
    expect(await files.evaluate(nav => nav.scrollWidth <= nav.clientWidth)).toBe(true);
    await admin.screenshot({ path: ".tmp/react/skills-inspect.png", animations: "disabled" });
    await panel.getByRole("button", { name: "返回技能列表" }).click();
    // 服务端已启用，但浏览器没收到回执，应读回开关而非自动重发。
    await admin.route("**/api/skills/setEnabled", async route => {
      await expect(await route.fetch()).toBeOK();
      await route.abort();
    }, { times: 1 });
    await row.getByText("全站启用", { exact: true }).click();
    await expect(panel.getByRole("alert")).toContainText("网络异常");
    await expect(row.getByRole("switch")).toBeChecked();
    await expect.poll(enabled).toBe(true);
    const role = (role: string) => admin.request.patch("/api/admin/users/" + owner.id, { data: { role } });
    for (const action of ["导出", "个人技能"]) {
      await expect(await role("admin")).toBeOK();
      await page.reload();
      const promoted = await openPanel(page, "技能管理");
      await expect(promoted.getByRole("tab", { name: "当前项目技能" })).toBeVisible();
      const control = action === "导出"
        ? promoted.getByRole("article", { name: "workflow", exact: true }).getByRole("button", { name: action })
        : promoted.getByRole("tab", { name: action });
      await expect(control).toBeVisible();
      await expect(await role("user")).toBeOK();
      await control.click();
      await expect(promoted.getByRole("button", { name: /技能管理/ })).toHaveCount(0);
      await expect(promoted.getByRole("button", { name: "外观" })).toHaveAttribute("aria-current", "page");
    }
  } finally {
    await admin.request.put("/api/skills/setEnabled", { data: { name: "workflow", scope: "builtin", enabled: true } });
    await admin.close();
  }
});

test("技能管理 · 管理员个人技能可安装、编辑、停用和确认卸载", async ({ page }) => {
  await loginOrBootstrapAdmin(page);
  await page.goto("/#/home");
  const panel = await openPanel(page, "技能管理");
  await panel.getByRole("tab", { name: "个人技能" }).click();
  const skill = "---\nname: storyboard-68\ndescription: 拆分场景\n---\n\n先看场景。\n";
  await panel.getByLabel("本地技能文件").setInputFiles({
    name: "SKILL.md", mimeType: "text/markdown", buffer: Buffer.from(skill),
  });
  const row = panel.getByRole("article", { name: "storyboard-68" });
  await row.getByRole("button", { name: "编辑" }).click();
  const content = panel.getByLabel("技能文件内容");
  await expect(content).toHaveValue(skill);
  const draft = skill.replace("拆分场景", "按地点拆分场景");
  await content.fill(draft);
  for (const control of [
    panel.getByRole("tab", { name: "内置技能" }),
    panel.getByRole("button", { name: "外观" }),
    panel.getByRole("button", { name: "关闭设置" }),
  ]) {
    page.once("dialog", dialog => dialog.dismiss());
    await control.click();
    await expect(content).toHaveValue(draft);
  }
  await panel.getByRole("button", { name: "保存文件" }).click();
  await expect(panel.getByText("文件已保存")).toBeVisible();
  await panel.getByRole("button", { name: "返回技能列表" }).click();
  await expect(row.getByText("按地点拆分场景")).toBeVisible();
  await row.getByText("启用", { exact: true }).click();
  await expect(row.getByRole("switch")).not.toBeChecked();
  await page.reload();
  await openPanel(page, "技能管理");
  await panel.getByRole("tab", { name: "个人技能" }).click();
  await expect(row.getByRole("switch")).not.toBeChecked();
  await row.getByRole("button", { name: "卸载" }).click();
  await row.getByRole("button", { name: "取消" }).click();
  await expect(row).toBeVisible();
  await row.getByRole("button", { name: "卸载" }).click();
  await row.getByRole("button", { name: "确认卸载" }).click();
  await expect(row).toHaveCount(0);
});

test("个人设置 · 引导保留未启用的已有模型，预设缺少必要密钥时可改用本地服务", async ({ page }) => {
  await registerMember(page, "inactive_68");
  const inactive = {
    id: "inactive", label: "已停用", enabled: false, apiUrl: "http://127.0.0.1:1/v1",
    apiKey: "inactive-only", protocol: "openai-completions", models: [{ id: "retained", contextWindow: 8192 }],
  };
  await expect(await page.request.put("/api/settings/save", { data: { settings: { providers: [inactive] } } })).toBeOK();
  await page.goto("/#/home");
  await expect(page).toHaveURL(/#\/hello$/);
  await page.getByRole("button", { name: "DeepSeek" }).click();
  await page.getByLabel("模型 ID", { exact: true }).fill("local-only");
  const enter = page.getByRole("button", { name: "保存并进入首页" });
  await enter.click();
  await expect(page.getByRole("alert")).toContainText("密钥");
  await page.getByLabel("供应商 ID").fill("private");
  await page.getByLabel("供应商名称").fill("个人服务");
  await page.getByLabel("API 地址").fill("http://127.0.0.1:1/v1");
  await enter.click();
  await expect(page).toHaveURL(/#\/home$/);
  const response = await page.request.get("/api/settings/get");
  expect((await response.json()).data.providers).toContainEqual(inactive);
});

test("技能管理 · 管理员同名个人技能和项目技能各自独立", async ({ page }) => {
  await loginOrBootstrapAdmin(page);
  const project = await page.request.post("/api/workspaces/projects", { data: { name: "技能项目" } });
  await expect(project).toBeOK();
  const projectId = (await project.json()).data.id;
  await page.goto("/#/workspace?projectId=" + projectId);
  const panel = await openPanel(page, "技能管理");
  await panel.getByRole("tab", { name: "个人技能" }).click();
  const row = panel.getByRole("article", { name: "dual-68" });
  async function install(description: string) {
    await panel.getByLabel("本地技能文件").setInputFiles({
      name: "SKILL.md", mimeType: "text/markdown",
      buffer: Buffer.from("---\nname: dual-68\ndescription: " + description + "\n---\n\n分镜。\n"),
    });
    await expect(row.getByText(description)).toBeVisible();
  }
  await install("我的分镜");
  await panel.getByRole("tab", { name: "当前项目技能" }).click();
  await expect(row).toHaveCount(0);
  await install("项目的分镜");
  await panel.getByRole("tab", { name: "个人技能" }).click();
  await expect(row.getByText("我的分镜")).toBeVisible();
});
