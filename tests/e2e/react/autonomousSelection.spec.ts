import { expect, test } from "@playwright/test";
import { autonomousScene, dressScene, recordingProvider } from "./modelInput";

for (const compatible of [true, false]) test("主体模型输入自主选材" + (compatible ? "换模型完整提交四图" : "超限时保留草稿且独立镜头继续"), async ({ page }) => {
  const provider = await recordingProvider();
  try {
    const { projectId, path, prompt, mentions, read } = await dressScene(page, "select_114_" + Number(compatible), provider.baseUrl, true, compatible);
    const base = { mediaType: "image", providerId: "atelier", modelId: "sketch", ratio: "4:3" };
    if (!compatible) {
      provider.shots.push({ ...base, prompt, mentions });
      await autonomousScene(page, projectId, path);
      expect(provider.requests).toHaveLength(0);
      provider.shots.length = 0;
    }
    provider.tools.push({
      args: { scope: "canvas", mediaType: "subject" },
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
    expect(provider.searches[0]).toMatch(/xia.*夏禾.*coat.*青衣/);
    if (compatible) {
      expect((await read()).nodes.at(-1).data).toMatchObject({ model: '["atelier","color"]', modelLabel: "水彩", prompt, mentions, ratio: "4:3" });
    } else {
      const nodes = (await read()).nodes as { type: string; data: Record<string, unknown> }[];
      const draft = nodes.find(node => node.type === "imageGenerationNode" && node.data.prompt === prompt && !node.data.outputs);
      expect(draft?.data).toMatchObject({ prompt, mentions, model: '["atelier","sketch"]' });
    }
    const text = "插画 夏禾（图 1、图 2，短发）" + (compatible ? "穿青衣（图 3、图 4），夏禾（图 1、图 2，短发）回眸" : "");
    expect(provider.requests).toEqual([{
      model: compatible ? "color" : "sketch",
      prompt: text + " · 4:3",
      ratio: "4:3",
      n: 1,
      images: Array(compatible ? 4 : 2).fill(expect.stringMatching(/^data:image\/png;base64,/)),
    }]);
    const images = provider.requests[0].images as string[];
    expect(images[0]).not.toBe(images[1]);
    if (compatible) expect(images.slice(2)).toEqual([images[1], images[0]]);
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
    expect(doc.nodes.at(-1).data).toMatchObject({ ratio: "1:1", prompt, mentions });
    expect(doc.nodes.at(-1).data.size).toBeUndefined();
    expect(JSON.stringify(doc)).not.toContain(privateId);
  } finally { provider.close(); }
});

test("自主组装已派发镜头固定参考，尚未安排的镜头采用新画布版本", async ({ page }) => {
  let release!: () => void;
  const provider = await recordingProvider(new Promise<void>(resolve => { release = resolve; }));
  try {
    const { projectId, path, read, write, mentions } = await dressScene(page, "subject_lock114", provider.baseUrl, true);
    const shot = { mediaType: "image", providerId: "atelier", modelId: "sketch", prompt: "@夏禾", mentions: mentions.slice(0, 1) };
    provider.shots.push(shot, { ...shot, prompt: "@夏禾，侧身" });
    const running = autonomousScene(page, projectId, path);
    await expect.poll(() => provider.requests.length, { timeout: 20000 }).toBe(1);
    const doc = await read();
    const xia = doc.nodes.find((node: { id: string }) => node.id === "xia");
    xia.data.subject.images[0].file = doc.nodes[0].data.outputs.image.value;
    await write(doc);
    release();
    await running;
    const first = provider.requests[0]?.images as string[];
    expect(first[0]).not.toBe(first[1]);
    expect(provider.requests[1]?.images).toEqual([first[1], first[1]]);
    expect(provider.requests[1]?.prompt).toContain("侧身");
  } finally { release(); provider.close(); }
});
