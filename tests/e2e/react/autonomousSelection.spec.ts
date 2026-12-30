import { placeFixtureReceipt, uploadFixture } from "./placement";
import { expect, type Page, test } from "../browserTest";
import { autonomousScene, dressScene, recordingProvider } from "./modelInput";

async function originalImage(page: Page, projectId: number, path: string) {
  const image = await page.request.get("/api/workspaces/files/read", { params: { projectId, path } });
  await expect(image).toBeOK();
  return "data:image/png;base64," + (await image.body()).toString("base64");
}

for (const compatible of [true, false]) test("模型输入自主选材" + (compatible ? "换模型完整提交四图" : "超限时保留草稿且独立镜头继续"), async ({ page }) => {
  const provider = await recordingProvider();
  try {
    const { projectId, path, prompt, mentions, read } = await dressScene(page, "select_114_" + Number(compatible), provider.baseUrl, true, compatible);
    const { nodes } = await read();
    const images = await Promise.all([0, 1, 2, 3].map(index =>
      originalImage(page, projectId, nodes[index].data.outputs.image.value.url)));
    expect(images[0]).not.toBe(images[1]);
    expect(images.slice(2)).toEqual([images[1], images[0]]);
    const base = { mediaType: "image", providerId: "atelier", modelId: "sketch", ratio: "4:3" };
    if (!compatible) {
      provider.shots.push({ ...base, prompt, mentions });
      await autonomousScene(page, projectId, path);
      expect(provider.requests).toHaveLength(0);
      provider.shots.length = 0;
    }
    provider.tools.push({
      args: { scope: "canvas", mediaType: "image" },
      select(items) {
        const bindings = mentions.map(({ start, end }) => ({
          start,
          end,
          sourceId: items.find(item => item.name === prompt.slice(start + 1, end))?.assetId,
        }));
        return [{ ...base, prompt, mentions: bindings },
          ...(!compatible ? [{ ...base, prompt: "@夏禾", mentions: bindings.slice(0, 1) }] : [])];
      },
    });
    await autonomousScene(page, projectId, path);
    expect(provider.searches).toHaveLength(1);
    for (const title of ["夏禾","青衣","站台","雨伞"]) expect(provider.searches[0]).toContain(title);
    if (compatible) {
      expect((await read()).nodes.at(-1).data).toMatchObject({ providerId:"atelier",modelId:"color", prompt, mentions, parameters:{ratio:"4:3"} });
    } else {
      const nodes = (await read()).nodes as { id: string; type: string; data: Record<string, unknown> }[];
      const draft = nodes.find(node => node.id !== "shot" && node.type === "imageNode" && node.data.prompt === prompt && !node.data.outputs);
      expect(draft?.data).toMatchObject({ prompt, mentions, providerId:"atelier",modelId:"sketch" });
    }
    const text = "插画 图1" + (compatible ? "穿图2，图1回眸图3图4" : "");
    expect(provider.requests).toEqual([{
      model: compatible ? "color" : "sketch",
      prompt: text + " · 4:3",
      ratio: "4:3",
      n: 1,
      ...(compatible ? { images } : { image: images[0] }),
    }]);
  } finally { provider.close(); }
});

test("自主选材执行时核对范围，私人候选须确认分享，授权画布调参后才提交", async ({ page }) => {
  const provider = await recordingProvider();
  try {
    const { projectId, path, prompt, mentions, read } = await dressScene(page, "scope_114", provider.baseUrl, true);
    const settings = (await (await page.request.get("/api/settings/get")).json()).data;
    settings.personalization = { assetSearch: { canvas: "ask", uploads: "ask", history: "project", saved: "ask" } };
    await expect(await page.request.put("/api/settings/save", { data: { settings } })).toBeOK();
    await page.reload();
    const original = await read();
    const base = { mediaType: "image", providerId: "atelier", modelId: "color", prompt, mentions, ratio: "1:1" };
    provider.shots.push(base);
    await autonomousScene(page, projectId, path);
    expect(provider.requests).toHaveLength(0);
    expect(await read()).toEqual(original);

    const privateId = (await (await page.request.get("/api/asset-library/my-uploads", { params: { projectId } })).json()).data.items[0].id;
    provider.tools.push({ args: { scope: "uploads" } });
    provider.shots.splice(0, 1,
      { ...base, prompt: "@原件", mentions: [{ sourceId: privateId, start: 0, end: 3 }] },
      { ...base, ratio: "16:9", size: "4k" });
    await autonomousScene(page, projectId, path, { canvas: "allow", uploads: "project" });
    expect(provider.searches[0]).toContain(privateId);
    expect(provider.requests).toMatchObject([{ ratio: "1:1" }]);
    const doc = await read();
    expect(doc.nodes).toHaveLength(original.nodes.length + 1);
    expect(doc.nodes.at(-1).data).toMatchObject({ parameters:{ratio:"1:1"}, prompt, mentions });
    expect(doc.nodes.at(-1).data.parameters.size).toBeUndefined();
    expect(JSON.stringify(doc)).not.toContain(privateId);
  } finally { provider.close(); }
});

test("自主选材并行执行独立镜头，派发后定向替换不改变已冻结输入", async ({page}) => {
  let release!: () => void;
  const provider = await recordingProvider(new Promise<void>(resolve => { release=resolve; }));
  try {
    const {projectId,path,read,mentions,ids} = await dressScene(page,"lock_114",provider.baseUrl,true);
    const shot = {mediaType:"image",providerId:"atelier",modelId:"sketch",prompt:"@夏禾",mentions:mentions.slice(0,1)};
    provider.shots.push(shot,{...shot,prompt:"@夏禾，侧身"});
    const running = autonomousScene(page,projectId,path);
    await expect.poll(()=>provider.requests.length,{timeout:20000}).toBe(2);
    const before = (await read()).nodes[0].data.outputs.image.value;
    const frozen = await originalImage(page, projectId, before.url);
    const upload = await uploadFixture(page,projectId,"新夏禾.png",Buffer.from("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=","base64"));
    await placeFixtureReceipt(page,projectId,path,[upload],false,ids[0]);
    release();
    await running;
    for (const request of provider.requests) {
      expect(request.image).toBe(frozen);
      expect(request).not.toHaveProperty("images");
    }
    const list = "/api/asset-library/generation-history";
    const works = (await (await page.request.get(list,{params:{projectId}})).json()).data.items;
    expect(works).toHaveLength(2);
    for (const work of works) {
      const item = (await (await page.request.get(list+"/"+work.id)).json()).data;
      expect(item.references[0]).toMatchObject({resultId:before.resultId,version:before.version});
    }
  } finally {release();provider.close();}
});
