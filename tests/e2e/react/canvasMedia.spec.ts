import { expect, test, type Page } from "@playwright/test";
import { readFileSync } from "node:fs";
import { configuredMember } from "./account";
import { placeFixtures, uploadFixture } from "./placement";

const button = (page: Page, name: string) => page.getByRole("button", { name, exact: true });

async function project(page: Page, username: string) {
  await configuredMember(page, username);
  const res = await page.request.post("/api/workspaces/projects", { data: { name: "分镜" } });
  return (await res.json()).data.id as number;
}

async function count(page: Page) {
  return (await (await page.request.get("/api/asset-library/my-uploads")).json()).data.total;
}

test("媒体节点在重开后从三色短片截取首帧、当前帧和尾帧，详情可下载", async ({ page }) => {
  test.setTimeout(60000);
  const id = await project(page, "frame_test82");
  // 用 FFmpeg 将红、绿、蓝各一秒以 8 fps 拼接为三秒短片。
  const clip = readFileSync("tests/e2e/react/fixtures/frames.webm");
  const source = await uploadFixture(page, id, "转场.webm", clip, "video/webm");
  await placeFixtures(page, id, "分镜.json", [source], true);
  await page.goto("/#/workspace?projectId=" + id);
  const video = page.locator("video").first();
  await expect(button(page, "截取当前帧")).toBeEnabled();
  await video.evaluate((element: HTMLVideoElement) => { element.currentTime = 1.5; });
  await expect.poll(() => video.evaluate((element: HTMLVideoElement) => element.seeking)).toBe(false);
  for (const [index, name] of ["首帧", "当前帧", "尾帧"].entries()) {
    await button(page, "截取" + name).click();
    const frame = page.getByRole("img", { name: "转场 · " + name });
    await expect(frame).toBeAttached();
    const pixel = await frame.evaluate(async image => {
      const source = image as HTMLImageElement;
      await source.decode();
      const context = document.createElement("canvas").getContext("2d")!;
      context.drawImage(source, 0, 0);
      return [...context.getImageData(2, 2, 1, 1).data].slice(0, 3);
    });
    expect(pixel[index]).toBeGreaterThan(240);
    expect(pixel.filter((_, i) => i !== index).every(v => v < 10)).toBe(true);
    expect(await video.evaluate((element: HTMLVideoElement) => element.currentTime)).toBeCloseTo(1.5);
  }
  await expect(page.getByText("已保存", { exact: true })).toBeVisible();
  await page.reload();
  await expect(button(page, "截取尾帧")).toBeEnabled();
  await expect(page.getByRole("img", { name: /转场 ·/ })).toHaveCount(3);
  await button(page, "素材库").click();
  await button(page, "查看 转场.webm").click();
  const detail = page.getByRole("dialog", { name: "上传详情" });
  await expect(detail.getByRole("button", { name: "截取首帧" })).toBeEnabled();
  await page.screenshot({ path: ".tmp/react/frames.png", animations: "disabled" });
  const [download] = await Promise.all([page.waitForEvent("download"), detail.getByRole("button", { name: "截取首帧" }).click()]);
  expect(download.suggestedFilename()).toContain("首帧.png");
  expect(await download.failure()).toBeNull();
  expect(await count(page)).toBe(1);
});


test("媒体节点与上传详情使用同一段音频波形定位", async ({ page }) => {
  const id = await project(page, "wave_test82");
  const audio = readFileSync("tests/e2e/react/fixtures/pulse.mp3");
  const source = await uploadFixture(page, id, "脉冲.mp3", audio, "audio/mpeg");
  await placeFixtures(page, id, "分镜.json", [source], true);
  await page.goto("/#/workspace?projectId=" + id);
  async function seek(ratio: number, detail = false) {
    const container = detail ? page.getByRole("dialog", { name: "上传详情" }) : page.getByRole("application", { name: "画布" });
    const slider = container.getByRole("slider", { name: "音频波形" });
    await expect(slider).toHaveAttribute("aria-disabled", "false");
    const box = await slider.boundingBox();
    await slider.click({ position: { x: box!.width * ratio, y: box!.height / 2 } });
    const media = container.getByRole("region", { name: "音频播放器" }).locator("audio");
    await expect.poll(() => media.evaluate((el: HTMLAudioElement) => el.currentTime / el.duration)).toBeCloseTo(ratio, 1);
  }
  await seek(0.25);
  await page.reload();
  await seek(0.75);
  await button(page, "素材库").click();
  await button(page, "查看 脉冲.mp3").click();
  await seek(0.5, true);
  await page.screenshot({ path: ".tmp/react/wave.png", animations: "disabled" });
  expect(await count(page)).toBe(1);
});
