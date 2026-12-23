import { expect, test } from "@playwright/test";
import { loginOrBootstrapAdmin } from "./e2eAdmin";

type DownloadPhase = "idle" | "downloading" | "verifying" | "installing" | "completed" | "error" | "cancelled";
type DownloadState = { phase: DownloadPhase; file?: string; received: number; total?: number; error?: string };

test("切换后管理员在 FFmpeg 设置页可查询状态、开始下载、查看进度并取消安装", async ({ page }) => {
  const admin = await loginOrBootstrapAdmin(page);
  expect(admin.role).toBe("admin");

  let phase: DownloadPhase = "idle";
  let received = 0;
  let total: number | undefined;
  let progressPolls = 0;
  let executeCalls = 0;
  const requests: string[] = [];
  const workspaceHeaders: Array<string | undefined> = [];
  let downloadBody: unknown;
  let cancelBody: unknown;
  const state = (): DownloadState => phase === "idle"
    ? { phase: "idle", received: 0 }
    : {
        phase,
        file: "ffmpeg",
        received,
        ...(total === undefined ? {} : { total }),
        ...(phase === "error" ? { error: "受控下载失败" } : {}),
      };
  const fullStatus = () => ({
    ready: false,
    platform: "win32",
    arch: "x64",
    target: "win32-x64",
    supported: true,
    directory: "D:\\TakeOne\\data\\ffmpeg\\win32-x64",
    version: "6.1.1",
    sources: [
      {
        id: "npmmirror",
        label: "阿里镜像（推荐）",
        description: "国内下载源，建议优先使用",
        available: true,
        homepage: "https://npmmirror.com/",
      },
      {
        id: "github",
        label: "GitHub 上游",
        description: "ffmpeg-static 项目发布的预编译程序",
        available: true,
        homepage: "https://github.com/eugeneware/ffmpeg-static/releases/tag/b6.1.1",
      },
    ],
    config: { mode: "auto", source: "npmmirror" },
    tools: {
      ffmpeg: { path: null, origin: null, version: null, error: "未找到可用程序" },
      ffprobe: { path: null, origin: null, version: null, error: "未找到可用程序" },
    },
    download: state(),
  });

  // 切换后服务端仍开放 FFmpeg 设置接口并拦截旧 /api/ffmpeg/execute；
  // 这里用受控响应验证浏览器不依赖旧执行接口、不下载外网大文件，也不改动真实迁移阶段。
  await page.route("**/api/ffmpeg/**", async route => {
    const request = route.request();
    const path = new URL(request.url()).pathname;
    requests.push(`${request.method()} ${path}`);
    workspaceHeaders.push(request.headers()["x-takeone-workspace"]);
    const json = (status: number, body: unknown) => route.fulfill({
      status,
      contentType: "application/json",
      body: JSON.stringify(body),
    });
    if (path === "/api/ffmpeg/execute") {
      executeCalls++;
      await json(409, {
        code: 409,
        data: { code: "LEGACY_STORAGE_DISABLED", message: "旧本地存储接口已停用，请使用对象存储主读路径" },
        message: "旧本地存储接口已停用",
      });
      return;
    }
    if (path === "/api/ffmpeg/status" && request.method() === "GET") {
      await json(200, { code: 200, data: fullStatus() });
      return;
    }
    if (path === "/api/ffmpeg/download" && request.method() === "POST") {
      downloadBody = request.postDataJSON();
      phase = "downloading";
      received = 0;
      total = 1024;
      await json(200, { code: 200, data: state(), message: "已开始下载 FFmpeg" });
      return;
    }
    if (path === "/api/ffmpeg/progress" && request.method() === "GET") {
      progressPolls++;
      received = 512;
      await json(200, { code: 200, data: state() });
      return;
    }
    if (path === "/api/ffmpeg/cancel" && request.method() === "POST") {
      cancelBody = request.postDataJSON();
      phase = "cancelled";
      received = 0;
      total = undefined;
      await json(200, { code: 200, data: state(), message: "已取消下载" });
      return;
    }
    await json(404, { code: 404, data: null, message: `未受控的 FFmpeg 请求：${request.method()} ${path}` });
  });

  await page.goto("/#/home");
  await page.reload();
  await page.getByRole("button", { name: "设置", exact: true }).click();
  const dialog = page.locator(".el-dialog.settingsDialog");
  await expect(dialog).toBeVisible();
  await dialog.getByRole("button", { name: "FFmpeg", exact: true }).click();
  const panel = dialog.locator(".ffmpegPanel");
  await expect(panel).toBeVisible();

  // 1. 切换后查询状态：管理员完整状态正常渲染（含下载线路与目录），不请求旧 /api/ffmpeg/execute。
  await expect(panel.getByText("2 条可用线路", { exact: true })).toBeVisible();
  await expect(panel.getByText("待配置", { exact: true })).toBeVisible();
  await expect(panel.getByRole("button", { name: "下载并安装", exact: true })).toBeEnabled();
  await panel.getByText("高级设置", { exact: true }).click();
  await expect(panel.getByText("D:\\TakeOne\\data\\ffmpeg\\win32-x64", { exact: true })).toBeVisible();
  await expect.poll(() => requests).toContain("GET /api/ffmpeg/status");
  expect(executeCalls).toBe(0);

  // 2. 开始安装并查看进度：POST /download → 轮询 GET /progress，进度条展示组件与字节数。
  await panel.getByRole("button", { name: "下载并安装", exact: true }).click();
  const progress = panel.locator(".downloadProgress");
  await expect(progress).toBeVisible();
  await expect(progress.locator(".progressHeader")).toContainText("正在下载");
  await expect.poll(() => progressPolls, { message: "应轮询 FFmpeg 下载进度" }).toBeGreaterThan(0);
  await expect.poll(() => requests).toContain("POST /api/ffmpeg/download");
  expect(downloadBody).toEqual({ source: "npmmirror" });
  await expect(progress.locator(".progressHeader")).toContainText("组件 1/2");
  await expect(progress.locator(".progressHeader")).toContainText("0.5 KB / 1.0 KB");
  await expect(panel.getByRole("button", { name: "取消", exact: true })).toBeVisible();

  // 3. 取消安装：POST /cancel 后刷新状态，展示已取消且可重新发起安装。
  await panel.getByRole("button", { name: "取消", exact: true }).click();
  await expect(progress.locator(".progressHeader")).toContainText("已取消");
  await expect.poll(() => requests).toContain("POST /api/ffmpeg/cancel");
  expect(cancelBody).toEqual({});
  await expect(panel.getByRole("button", { name: "下载并安装", exact: true })).toBeEnabled();
  await expect(panel.getByRole("button", { name: "取消", exact: true })).toHaveCount(0);
  await expect.poll(() => requests.filter(item => item === "GET /api/ffmpeg/status").length).toBeGreaterThanOrEqual(2);
  expect(workspaceHeaders.length).toBe(requests.length);
  expect(workspaceHeaders.every(value => value === "1")).toBe(true);
  expect(executeCalls).toBe(0);
  expect(requests).not.toContain("POST /api/ffmpeg/execute");
});
