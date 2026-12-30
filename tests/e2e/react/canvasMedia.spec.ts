import { execFileSync } from "node:child_process";
import { expect, test, type Page } from "../browserTest";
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
  const card = page.getByRole("group", {name:"转场", exact:true});
  const sourceVideo = card.locator("video");
  await sourceVideo.evaluate((video:HTMLVideoElement) => {video.currentTime = 1.5;});
  for (const [index, name] of ["首帧", "当前帧", "尾帧"].entries()) {
    await card.getByRole("heading").click();
    await page.getByRole("toolbar", {name:"作品操作"}).getByRole("button", {name:"放大"}).click();
    const preview = page.getByRole("dialog",{name:"转场",exact:true});
    const video = preview.locator("video");
    await expect(button(page, "截取当前帧")).toBeEnabled();
    await video.evaluate((element: HTMLVideoElement) => { element.currentTime = 1.5; });
    await expect.poll(() => video.evaluate((element: HTMLVideoElement) => element.seeking)).toBe(false);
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
    expect(await sourceVideo.evaluate((element: HTMLVideoElement) => element.currentTime)).toBeCloseTo(1.5);
  }
  await expect(page.getByText("已保存", { exact: true })).toBeVisible();
  await page.reload();
  await expect(sourceVideo).toHaveJSProperty("duration",3);
  await expect(page.getByRole("img", { name: /转场 ·/ })).toHaveCount(3);
  await button(page, "素材库").click();
  await button(page, "我上传的").click();
  await button(page, "查看 转场.webm").click();
  const detail = page.getByRole("dialog", { name: "上传详情" });
  await expect(detail.getByRole("button", { name: "截取首帧" })).toBeEnabled();
  await page.screenshot({ path: ".tmp/react/frames.png", animations: "disabled" });
  const [download] = await Promise.all([page.waitForEvent("download"), detail.getByRole("button", { name: "截取首帧" }).click()]);
  expect(download.suggestedFilename()).toContain("首帧.png");
  expect(await download.failure()).toBeNull();
  expect(await count(page)).toBe(4);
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
    if (detail) await expect(slider).toHaveAttribute("aria-disabled", "false");
    else await expect(slider).toBeEnabled();
    const box = await slider.boundingBox();
    await slider.click({ position: { x: box!.width * ratio, y: box!.height / 2 } });
    const media = container.locator("audio");
    await expect.poll(() => media.evaluate((el: HTMLAudioElement) => el.currentTime / el.duration)).toBeCloseTo(ratio, 1);
  }
  await seek(0.25);
  await page.reload();
  await seek(0.75);
  await button(page, "素材库").click();
  await button(page, "我上传的").click();
  await button(page, "查看 脉冲.mp3").click();
  await seek(0.5, true);
  await page.screenshot({ path: ".tmp/react/wave.png", animations: "disabled" });
  expect(await count(page)).toBe(1);
});

test("媒体节点从工具栏、拖放、粘贴、节点和参考位置各收录一次", async ({ page }) => {
  test.setTimeout(100000);
  const id = await project(page, "upload_test82");
  await page.goto("/#/workspace?projectId=" + id);
  const bytes = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aXe0AAAAASUVORK5CYII=";
  const stage = page.getByRole("application", { name: "画布" });
  const dialog = page.getByRole("dialog", { name: "确认添加到画布" });
  async function pick(buttonName: string, name: string) {
    const [chooser] = await Promise.all([page.waitForEvent("filechooser"), button(page, buttonName).click()]);
    await chooser.setFiles({ name, mimeType: "image/png", buffer: Buffer.from(bytes, "base64") });
  }
  async function place(total: number) {
    await expect(stage.getByRole("article").getByRole("img")).toHaveCount(total);
    await expect(page.getByRole("alert")).toHaveCount(0);
    await expect(dialog).toHaveCount(0);
    expect(await count(page)).toBe(total);
  }

  await expect(button(page, "上传到画布")).toBeVisible();
  await pick("上传到画布", "工具栏.png");
  await place(1);
  await expect(page.getByRole("img", { name: "工具栏" })).toBeVisible();
  for (const event of ["drop", "paste"] as const) {
    await stage.evaluate((el, { bytes, event }) => {
      const transfer = new DataTransfer();
      transfer.items.add(new File([Uint8Array.from(atob(bytes), char => char.charCodeAt(0))], event + ".png", { type: "image/png" }));
      el.dispatchEvent(event === "drop"
        ? new DragEvent(event, { dataTransfer: transfer, bubbles: true, clientX: 240, clientY: 260 })
        : new ClipboardEvent(event, { clipboardData: transfer, bubbles: true }));
    }, { bytes, event });
    await place(event === "drop" ? 2 : 3);
  }
  await button(page, "添加图片节点").click();
  await pick("上传图片", "节点.png");
  await place(4);
  await button(page, "添加图片节点").click();
  await pick("上传图片", "参考.png");
  await place(5);
  await button(page, "添加视频节点").click();
  for (const label of ["图片", "图片 1"]) {
    await button(page, "添加参考").click();
    await button(page, "图片 · " + label).click();
  }
  await page.getByLabel("创作提示词").press("Escape");
  await expect(page.getByText("已保存", { exact: true })).toBeVisible();
  await page.reload();
  await expect(stage.locator(".react-flow__node")).toHaveCount(6);
  await expect(stage.locator(".react-flow__edge")).toHaveCount(2);
  // 已有结果的同类节点也能直接替换。用保存后的画布核对身份、设置和连线，再撤销。
  const path = "画布1.json";
  const read = async () => (await page.request.get("/api/workspaces/files/read",{params:{projectId:id,path}})).json();
  const before = await read();
  const image = page.getByRole("group",{name:"图片", exact:true});
  const changed = page.waitForResponse(r => r.url().endsWith("/api/asset-library/placements") && r.status() === 200);
  await image.evaluate((el, bytes) => {
    const transfer = new DataTransfer();
    transfer.items.add(new File([Uint8Array.from(atob(bytes), char => char.charCodeAt(0))], "替换.png", {type:"image/png"}));
    el.dispatchEvent(new DragEvent("drop", {dataTransfer:transfer,bubbles:true}));
  }, bytes);
  const [target] = (await (await changed).json()).data.nodeIds;
  const after = await read();
  const index = before.nodes.findIndex((n:{id:string}) => n.id === target);
  expect(index).toBeGreaterThanOrEqual(0);
  expect(after.nodes[index].data.label).toBe("图片");
  expect(after.nodes[index].data.outputs).not.toEqual(before.nodes[index].data.outputs);
  after.nodes[index].data.outputs = before.nodes[index].data.outputs;
  expect(after.nodes).toEqual(before.nodes);
  expect(after.edges).toEqual(before.edges);
  await button(page,"撤销").click();
  await expect.poll(async () => (await read()).nodes).toEqual(before.nodes);
  await button(page, "复制 工具栏").click();
  await expect(stage.locator(".react-flow__node")).toHaveCount(7);
  expect(await count(page)).toBe(6);
});

test("媒体节点批量上传断网重试保留进度，直接放入后可从库复用并查看大图", async ({ page }) => {
  const id = await project(page, "retry_test82");
  await page.goto("/#/workspace?projectId=" + id);
  let attempt = 0;
  await page.route("**/api/asset-library/my-uploads", async route => {
    if (route.request().method() === "POST" && ++attempt === 2) await route.abort();
    else await route.continue();
  });
  const [chooser] = await Promise.all([page.waitForEvent("filechooser"), button(page, "上传到画布").click()]);
  const png = execFileSync("ffmpeg",["-v","error","-f","lavfi","-i","color=blue:s=1080x1920","-frames:v","1","-c:v","png","-f","image2pipe","pipe:1"]);
  await chooser.setFiles(["风景.png", "海岸.png"].map(name => ({ name, mimeType: "image/png", buffer: png })));
  await button(page, "重试上传").click();
  await expect(page.locator(".react-flow__node")).toHaveCount(2);
  await button(page,"撤销").click();
  await expect(page.locator(".react-flow__node")).toHaveCount(0);
  expect(await count(page)).toBe(2);
  await button(page, "素材库").click();
  await button(page, "我上传的").click();
  await button(page, "查看 海岸.png").click();
  await button(page, "添加到画布").click();
  const card = page.getByRole("img",{name:"海岸",exact:true});
  await expect(card).toHaveCSS("object-fit","contain");
  await page.getByRole("heading",{ name:"海岸",exact:true }).click();
  await page.getByRole("toolbar",{name:"作品操作"}).getByRole("button",{name:"放大"}).click();
  const image = page.getByRole("dialog", { name: "海岸" }).getByRole("img", { name: "海岸" });
  await expect(image).toBeInViewport({ ratio:1 });
  await expect(image).toHaveJSProperty("naturalWidth",1080);
  const size = await image.boundingBox();
  expect(size!.width / size!.height).toBeCloseTo(9/16,2);
  await page.keyboard.press("Escape");
  expect(await count(page)).toBe(2);
});
