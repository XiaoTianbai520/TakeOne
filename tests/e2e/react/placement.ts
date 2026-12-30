import { expect, type Page } from "@playwright/test";

const png = Buffer.from("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aXe0AAAAASUVORK5CYII=", "base64");

// 后续画布用例可在已登录的独立项目里创建真实私人媒体，无需模拟素材或生成接口。
export async function uploadFixture(page: Page, projectId: number, fileName = "夏禾.png",
  bytes = png, mimeType = "image/png") {
  const api = "/api/asset-library";
  const start = await page.request.post(api + "/my-uploads", {
    data: { scope: "project", projectId, fileName, mimeType, sizeBytes: bytes.length, idempotencyKey: crypto.randomUUID() },
  });
  await expect(start).toBeOK();
  const { uploadUrl, uploadId } = (await start.json()).data;
  await expect(await page.request.put(uploadUrl, { headers: { "Content-Type": mimeType }, data: bytes })).toBeOK();
  const done = await page.request.post(api + "/uploads/" + uploadId + "/complete");
  await expect(done).toBeOK();
  const { id, version } = (await done.json()).data;
  return { id: id as string, version: version as number };
}

export async function placeFixtures(page: Page, projectId: number, path: string,
  sources: { id: string; version: number }[], create = false) {
  return (await placeFixtureReceipt(page, projectId, path, sources, create)).nodeIds;
}

export async function placeFixtureReceipt(page: Page, projectId: number, path: string,
  sources: { id: string; version: number }[], create = false, targetNodeId?: string) {
  const url = "/api/asset-library/placements";
  const file = create ? undefined : (await (await page.request.get("/api/workspaces/files/stat", {
    params: {projectId, path},
  })).json()).data;
  const plan = await page.request.post(url + "/prepare", {
    data: { projectId, path, create, sources, targetNodeId, expectedFileId: file?.id, expectedRevision: file?.revision, idempotencyKey: crypto.randomUUID() },
  });
  await expect(plan).toBeOK();
  const token = (await plan.json()).data.token;
  const result = await page.request.post(url, { data: { token, confirm: true } });
  await expect(result).toBeOK();
  const receipt: { nodeIds: string[]; revision: string } = (await result.json()).data;
  expect(receipt.revision).toMatch(/^\d+$/);
  if (targetNodeId) expect(receipt.nodeIds).toEqual([targetNodeId]);
  return receipt;
}
