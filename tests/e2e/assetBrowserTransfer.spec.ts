import { readFileSync } from "node:fs";
import { expect, test } from "./browserTest";
import { configuredMember } from "./react/account";

test("浏览器直传、重试幂等与预签名音视频分段读取", async ({ page }) => {
  await configuredMember(page, "direct_transfer");
  const created = await page.request.post("/api/workspaces/projects", { data: { name: "媒体传输" } });
  await expect(created).toBeOK();
  const projectId = (await created.json()).data.id;
  await page.goto("/#/workspace?projectId=" + projectId);
  const button = (name: string) => page.getByRole("button", { name, exact: true });
  await button("素材库").click();
  await button("我上传的").click();
  const files = [["frames.webm", "video/webm"], ["tone-2.ogg", "audio/ogg"]].map(([name, mimeType]) => ({
    name, mimeType, buffer: readFileSync("tests/e2e/react/fixtures/" + name),
  }));
  // 实际完成后丢失响应。重试复用幂等键，不再上传已经入库的字节。
  const put: number[] = [];
  page.on("response", response => {
    if (response.request().method() === "PUT" && response.url().includes("X-Amz-Signature")) put.push(response.status());
  });
  await page.route("**/api/asset-library/uploads/*/complete", async route => {
    await expect(await route.fetch()).toBeOK();
    await route.abort();
  }, { times: 1 });
  const [chooser] = await Promise.all([page.waitForEvent("filechooser"), button("上传媒体").click()]);
  await chooser.setFiles(files);
  await button("重试").click();
  for (const file of files) await expect(button("查看 " + file.name)).toBeVisible();
  expect(put).toEqual([200, 200]);
  const response = await page.request.get("/api/asset-library/my-uploads", { params: { projectId } });
  await expect(response).toBeOK();
  const { items, total } = (await response.json()).data;
  expect(total).toBe(2);
  for (const file of files) {
    const entry = items.find((item: { fileName: string }) => item.fileName === file.name);
    const partial = await page.evaluate(async id => {
      const result = await fetch("/api/asset-library/assets/" + id + "/content", { headers: { Range: "bytes=0-0" } });
      return {
        signed: result.redirected && new URL(result.url).searchParams.has("X-Amz-Signature"),
        status: result.status, bytes: [...new Uint8Array(await result.arrayBuffer())],
        range: result.headers.get("content-range"), length: result.headers.get("content-length"),
        accepts: result.headers.get("accept-ranges"), etag: result.headers.get("etag"),
      };
    }, entry.id);
    expect(partial).toEqual({
      signed: true, status: 206, bytes: [file.buffer[0]], range: "bytes 0-0/" + file.buffer.length,
      length: "1", accepts: "bytes", etag: expect.stringMatching(/.+/),
    });
  }
});
