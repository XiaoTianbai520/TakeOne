import { randomUUID } from "node:crypto";
import { expect, test, type Page } from "@playwright/test";
import { loginOrBootstrapAdmin } from "./e2eAdmin";

/** 1x1 合法 PNG：用于验证图片直传、缩略图/预览派生与重开后预览。 */
const PNG_1X1 = Buffer.from(
  "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aXe0AAAAASUVORK5CYII=",
  "base64",
);

/** 轻量合法 PCM WAV（16-bit、8kHz、单声道，约 0.25 秒），浏览器可直接读取元数据。 */
function createWav(durationSeconds = 0.25): Buffer {
  const sampleRate = 8000;
  const channels = 1;
  const bitsPerSample = 16;
  const frames = Math.max(1, Math.floor(sampleRate * durationSeconds));
  const dataSize = frames * channels * (bitsPerSample / 8);
  const buffer = Buffer.alloc(44 + dataSize);
  buffer.write("RIFF", 0, "ascii");
  buffer.writeUInt32LE(36 + dataSize, 4);
  buffer.write("WAVE", 8, "ascii");
  buffer.write("fmt ", 12, "ascii");
  buffer.writeUInt32LE(16, 16);
  buffer.writeUInt16LE(1, 20);
  buffer.writeUInt16LE(channels, 22);
  buffer.writeUInt32LE(sampleRate, 24);
  buffer.writeUInt32LE((sampleRate * channels * bitsPerSample) / 8, 28);
  buffer.writeUInt16LE((channels * bitsPerSample) / 8, 32);
  buffer.writeUInt16LE(bitsPerSample, 34);
  buffer.write("data", 36, "ascii");
  buffer.writeUInt32LE(dataSize, 40);
  for (let i = 0; i < frames; i += 1) {
    const sample = Math.round(Math.sin((2 * Math.PI * 440 * i) / sampleRate) * 8000);
    buffer.writeInt16LE(sample, 44 + i * 2);
  }
  return buffer;
}

/** 轻量 MP4 容器头（ftyp/isom + mp41）：满足服务端嗅探与分片 Range 传输，不依赖外网样本。 */
function createMinimalMp4(): Buffer {
  const buffer = Buffer.alloc(24);
  buffer.writeUInt32BE(24, 0);
  buffer.write("ftyp", 4, "ascii");
  buffer.write("isom", 8, "ascii");
  buffer.writeUInt32BE(512, 12);
  buffer.write("isom", 16, "ascii");
  buffer.write("mp41", 20, "ascii");
  return buffer;
}

async function register(page: Page) {
  // 共享 BrowserIT 进程的首个注册用户会成为系统管理员；先确保管理员已就绪，再切换为独立随机创作者账号。
  await loginOrBootstrapAdmin(page);
  await page.context().clearCookies();
  const account = {
    username: "e2e_transfer_" + randomUUID().slice(0, 12),
    password: "Studio!" + randomUUID(),
  };
  const registered = await page.request.post("/api/auth/register", { data: account });
  await expect(registered).toBeOK();
  const saved = await page.request.put("/api/settings/save", {
    data: {
      settings: {
        providers: [{
          id: "local",
          label: "测试模型",
          protocol: "openai-completions",
          apiUrl: "http://127.0.0.1:9/v1",
          apiKey: "local-only",
          enabled: true,
          models: [{ id: "studio", label: "测试助手" }],
        }],
      },
    },
  });
  await expect(saved).toBeOK();
  return account;
}

async function createProject(page: Page, name: string) {
  await register(page);
  await page.goto("/");
  await page.getByRole("button", { name: "新建项目", exact: true }).click();
  const dialog = page.getByRole("dialog");
  await dialog.getByRole("textbox").fill(name);
  await dialog.getByRole("button", { name: "创建" }).click();
  await expect(page).toHaveURL(/#\/workspace/);
  await expect(page.locator(".projectNameSlot .projectNameInput")).toHaveValue(name);
}

async function findProjectId(page: Page, name: string): Promise<number> {
  const response = await page.request.get("/api/workspaces/projects");
  await expect(response).toBeOK();
  const payload = (await response.json()) as { data?: Array<{ id?: number; name?: string }> };
  const project = (payload.data ?? []).find(item => item.name === name);
  if (!project || typeof project.id !== "number") throw new Error(`未找到测试项目：${name}`);
  return project.id;
}

test("四类素材浏览器直传、预览、音视频分段与失败重试幂等", async ({ page }) => {
  test.setTimeout(120000);
  const projectName = "四类直传";
  await createProject(page, projectName);
  const assetsButton = page.locator(".islandLeftRail .assetsButton");
  const library = page.locator("#workspaceAssets");
  await assetsButton.click();
  await expect(library).toBeVisible();
  await expect(library.locator('[data-testid="asset-scope-ownership"]')).toContainText(
    "当前归属：项目素材库「四类直传」",
  );

  const names = ["直传图片.png", "直传视频.mp4", "直传音频.wav", "直传文本.md"] as const;
  const wav = createWav();
  const mp4 = createMinimalMp4();
  const textPayload = Buffer.from("# 四类素材浏览器直传文本\n配音与分镜说明\n", "utf8");

  // 首次直传 PUT 模拟浏览器网络中断/超时；放开后重试应复用幂等键且不产生重复 ready 素材。
  let failFirstPut = true;
  const presignedMatcher = (url: URL) => url.searchParams.has("X-Amz-Signature");
  await page.route(presignedMatcher, async route => {
    if (failFirstPut && route.request().method() === "PUT") {
      failFirstPut = false;
      await route.abort();
      return;
    }
    await route.continue();
  });

  await library.locator('[data-testid="asset-upload-trigger"]').click();
  const importDialog = page.getByRole("dialog", { name: "导入素材" });
  await expect(importDialog).toBeVisible();
  await expect(importDialog.getByTestId("asset-import-target")).toContainText("项目素材库「四类直传」");
  const [chooser] = await Promise.all([
    page.waitForEvent("filechooser"),
    importDialog.locator('[data-testid="asset-pick-files"]').click(),
  ]);
  await chooser.setFiles([
    { name: names[0], mimeType: "image/png", buffer: PNG_1X1 },
    { name: names[1], mimeType: "video/mp4", buffer: mp4 },
    { name: names[2], mimeType: "audio/wav", buffer: wav },
    { name: names[3], mimeType: "text/markdown", buffer: textPayload },
  ]);
  await expect(importDialog.locator('[data-testid="asset-import-entry"]')).toHaveCount(4);
  await importDialog.getByTestId("asset-import-start").click();
  const failedEntry = importDialog.locator('[data-testid="asset-import-entry"].status-error');
  await expect(failedEntry).toHaveCount(1, { timeout: 20000 });
  const failedName = (await failedEntry.locator(".uploadEntryName").innerText()).trim();
  expect(names).toContain(failedName);
  await expect(importDialog.getByTestId("asset-import-retry-failed")).toBeVisible({ timeout: 20000 });
  await importDialog.getByTestId("asset-import-retry-failed").click();
  await expect(importDialog.locator('[data-testid="asset-import-entry"].status-done')).toHaveCount(4, {
    timeout: 30000,
  });
  await expect(importDialog.getByTestId("asset-import-summary")).toContainText("已导入 4 / 4");
  await importDialog.getByRole("button", { name: "完成", exact: true }).click();
  await expect(importDialog).toBeHidden();
  await page.unroute(presignedMatcher);

  for (const name of names) {
    await expect(library.locator("article.assetCard", { hasText: name })).toHaveCount(1, { timeout: 15000 });
  }
  // 服务端只剩每个文件一条 ready 素材：失败/重试不残留半成品或重复记录。
  const projectId = await findProjectId(page, projectName);
  const listResponse = await page.request.get(
    `/api/asset-library/assets?scope=project&projectId=${projectId}&size=100`,
  );
  await expect(listResponse).toBeOK();
  const listPayload = (await listResponse.json()) as {
    data?: { items?: Array<{ id: string; name: string; status: string; mediaType: string; version: number }> };
  };
  const items = listPayload.data?.items ?? [];
  const expectedTypes: Record<string, string> = {
    [names[0]]: "image",
    [names[1]]: "video",
    [names[2]]: "audio",
    [names[3]]: "text",
  };
  for (const name of names) {
    const matched = items.filter(item => item.name === name);
    expect(matched, `素材 ${name} 应且仅应有一条 ready 记录`).toHaveLength(1);
    expect(matched[0]?.status).toBe("ready");
    expect(matched[0]?.mediaType).toBe(expectedTypes[name]);
  }

  const previewDialog = page.getByRole("dialog", { name: "素材预览" });
  const closePreview = async () => {
    await previewDialog.getByRole("button", { name: "关闭预览" }).click();
    await expect(previewDialog).toBeHidden();
  };

  // 图片预览：直链 302 到预签名 GET 后真实加载出图片像素。
  await library.locator("article.assetCard", { hasText: names[0] }).click();
  await expect(previewDialog).toBeVisible();
  const previewImage = previewDialog.locator("img.previewImage");
  await expect(previewImage).toBeVisible();
  await expect
    .poll(() =>
      previewImage.evaluate(node => {
        const image = node as HTMLImageElement;
        return image.complete && image.naturalWidth > 0;
      }),
    )
    .toBe(true);
  await closePreview();

  // 文本预览：同源安全读取完整内容。
  await library.locator("article.assetCard", { hasText: names[3] }).click();
  await expect(previewDialog).toBeVisible();
  await expect(previewDialog.locator("pre.previewText")).toContainText("四类素材浏览器直传文本");
  await closePreview();

  // 音频预览：浏览器 fetch Range 预检/重定向拿到 206，媒体元素可读取元数据。
  const audioRangePromise = page.waitForResponse(
    response =>
      response.url().includes("X-Amz-Signature") &&
      response.request().method() === "GET" &&
      response.status() === 206,
  );
  await library.locator("article.assetCard", { hasText: names[2] }).click();
  const audioRange = await audioRangePromise;
  const audioReqHeaders = await audioRange.request().allHeaders();
  expect(audioReqHeaders["range"]).toBe("bytes=0-0");
  const audioRangeHeaders = audioRange.headers();
  expect(audioRangeHeaders["content-range"]).toBe(`bytes 0-0/${wav.length}`);
  expect(audioRangeHeaders["content-length"]).toBe("1");
  expect(audioRangeHeaders["accept-ranges"]).toBe("bytes");
  expect(audioRangeHeaders["etag"]).toBeTruthy();
  const previewAudio = previewDialog.locator("audio.previewAudio");
  await expect(previewAudio).toBeVisible();
  await expect
    .poll(() =>
      previewAudio.evaluate(node => {
        const media = node as HTMLAudioElement;
        return media.getAttribute("src")?.includes("X-Amz-Signature") === true;
      }),
    )
    .toBe(true);
  await expect
    .poll(
      () =>
        previewAudio.evaluate(node => {
          const media = node as HTMLAudioElement;
          return media.readyState >= 1 && !media.error;
        }),
      { timeout: 10000 },
    )
    .toBe(true);
  await closePreview();

  // 视频预览：同样经预签名直链 Range 206 加载；轻量 MP4 仅含 ftyp，解码报错也必须是媒体错误而非获取地址/CORS 失败。
  const videoRangePromise = page.waitForResponse(
    response =>
      response.url().includes("X-Amz-Signature") &&
      response.request().method() === "GET" &&
      response.status() === 206,
  );
  await library.locator("article.assetCard", { hasText: names[1] }).click();
  const videoRange = await videoRangePromise;
  const videoReqHeaders = await videoRange.request().allHeaders();
  expect(videoReqHeaders["range"]).toBe("bytes=0-0");
  const videoRangeHeaders = videoRange.headers();
  expect(videoRangeHeaders["content-range"]).toBe(`bytes 0-0/${mp4.length}`);
  expect(videoRangeHeaders["content-length"]).toBe("1");
  expect(videoRangeHeaders["accept-ranges"]).toBe("bytes");
  expect(videoRangeHeaders["etag"]).toBeTruthy();
  await expect
    .poll(async () => {
      if ((await previewDialog.locator("video.previewVideo").count()) > 0) return "video-ready";
      const error = previewDialog.locator(".previewStage .stageState[role='alert'] p");
      if ((await error.count()) > 0) return (await error.innerText()).trim();
      return "";
    })
    .toMatch(/^(video-ready|播放失败，请重试)$/);
  await closePreview();

  // 刷新重开工作台后四类素材与预览入口仍在。
  await page.reload();
  await expect(assetsButton).toBeVisible({ timeout: 15000 });
  await assetsButton.click();
  await expect(library).toBeVisible();
  for (const name of names) {
    await expect(library.locator("article.assetCard", { hasText: name })).toBeVisible({ timeout: 15000 });
  }

  // #54 浏览器端更新原件内容：保留原素材 ID、版本递增，重新打开预览可读取替换后的文本。
  const textAsset = items.find(item => item.name === names[3]);
  if (!textAsset) throw new Error("素材列表缺少 直传文本.md 记录");
  const updateFileContent = "# 原件内容更新 v2\n已替换且保留原素材 ID\n";
  const textCard = library.locator("article.assetCard", { hasText: names[3] });
  await textCard.getByText(names[3], { exact: true }).click();
  await expect(previewDialog).toBeVisible();
  await expect(previewDialog.locator("pre.previewText")).toContainText("四类素材浏览器直传文本");
  await previewDialog.getByTestId("asset-preview-content-update").click();
  const contentUpdateDialog = page.getByTestId("asset-content-update-dialog");
  await expect(contentUpdateDialog).toBeVisible();
  await expect(contentUpdateDialog.getByRole("heading", { name: "更新原件内容", exact: true })).toBeVisible();
  await contentUpdateDialog.getByTestId("asset-content-update-file").setInputFiles({
    name: names[3],
    mimeType: "text/markdown",
    buffer: Buffer.from(updateFileContent, "utf8"),
  });
  await expect(contentUpdateDialog.getByTestId("asset-content-update-selected")).toContainText(names[3]);
  const contentUpdateConfirm = contentUpdateDialog.getByTestId("asset-content-update-confirm");
  await expect(contentUpdateConfirm).toBeEnabled();
  await contentUpdateConfirm.click();
  await expect(contentUpdateDialog).toBeHidden({ timeout: 30000 });

  const updatedListResponse = await page.request.get(
    `/api/asset-library/assets?scope=project&projectId=${projectId}&size=100`,
  );
  await expect(updatedListResponse).toBeOK();
  const updatedListPayload = (await updatedListResponse.json()) as {
    data?: { items?: Array<{ id: string; name: string; version: number }> };
  };
  const updatedMatches = (updatedListPayload.data?.items ?? []).filter(item => item.name === names[3]);
  expect(updatedMatches).toHaveLength(1);
  expect(updatedMatches[0]?.id).toBe(textAsset.id);
  expect(updatedMatches[0]?.version).toBeGreaterThan(textAsset.version);

  await closePreview();
  await textCard.getByText(names[3], { exact: true }).click();
  await expect(previewDialog).toBeVisible();
  await expect(previewDialog.locator("pre.previewText")).toContainText("原件内容更新 v2");
  await expect(previewDialog.locator("pre.previewText")).toContainText("已替换且保留原素材 ID");
  await closePreview();
});
