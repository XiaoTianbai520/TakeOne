import { expect, type Page } from "@playwright/test";

type Binding = { fileId: string; revision: string };
type Canvas = Binding & { projectId: number; path: string };
type CanvasText = Binding & { kind: "canvasText"; canvas: Canvas; nodeId: string };

// 使用当前画布身份和上一次成功写入的版本，覆盖前不按路径重新寻找另一份同名文件。
export async function editableCanvas(page: Page, projectId: number, path: string) {
  const params = { projectId, path };
  const snapshot = await page.request.get("/api/workspaces/files/read", { params: { ...params, snapshot: true } });
  expect(snapshot.status()).toBe(200);
  const { fileId, text, revision }: Binding & { text: string } = (await snapshot.json()).data;
  let current = revision;
  async function submit(doc: object) {
    const saved = await page.request.put("/api/workspaces/files/write", {
      params: { ...params, expectedFileId: fileId, expectedRevision: current },
      data: Buffer.from(JSON.stringify(doc)),
    });
    if (!saved.ok()) return saved;
    const result = (await saved.json()).data;
    expect(result.id).toBe(fileId);
    expect(result.revision).toMatch(/^\d+$/);
    current = result.revision;
    return saved;
  }
  async function write(doc: object) {
    const saved = await submit(doc);
    expect(saved.status()).toBe(200);
    return { ...params, fileId, revision: current };
  }
  return { doc: JSON.parse(text), write, writeStatus: async (doc: object) => (await submit(doc)).status() };
}

// 保留尺寸、坐标和其他节点字段，正文路径只能由首次保存生成。
export function unboundTextNodes(nodes: { id: string; type: string; data: { label: string; textPath?: string } }[]) {
  const copy = structuredClone(nodes);
  for (const node of copy) if (node.type === "textNode") delete node.data.textPath;
  return copy;
}

// 先保存空文本节点，再通过正文服务建立画布绑定。禁止用通用文件写入伪造正文路径。
export async function textCanvas(page: Page, projectId: number, fixture: {
  path: string; nodeId: string; label: string; text: string; position: { x: number; y: number };
}, previous?: Binding): Promise<CanvasText> {
  const { path, nodeId, label, text, position } = fixture;
  const scene = {
    toonflowCanvas: true, viewport: { x: 0, y: 0, zoom: 1 },
    nodes: [{ id: nodeId, type: "textNode", position, width: 304, height: 172,
      data: { label, prompt: "", mentions: [], parameters: {} } }], edges: [],
  };
  const guard: Record<string, string | boolean> = previous
    ? { expectedFileId: previous.fileId, expectedRevision: previous.revision }
    : { exclusive: true };
  const created = await page.request.put("/api/workspaces/files/write", {
    params: { projectId, path, ...guard }, data: Buffer.from(JSON.stringify(scene)),
  });
  expect(created.status()).toBe(200);
  const { id: fileId, revision } = (await created.json()).data;
  if (previous) expect(fileId).toBe(previous.fileId);
  return saveNodeText(page, { projectId, path, fileId, revision }, nodeId, text);
}

export async function saveNodeText(page: Page, canvas: Canvas, nodeId: string, text: string): Promise<CanvasText> {
  const { projectId, path, fileId } = canvas;
  const saved = await page.request.post("/api/workspaces/text/save", { data: { canvas, nodeId, text } });
  expect(saved.status()).toBe(200);
  const source: CanvasText = (await saved.json()).data;
  expect(source).toMatchObject({ kind: "canvasText", canvas: { projectId, path, fileId }, nodeId });
  expect(source.canvas.revision).toMatch(/^\d+$/);
  expect(source.canvas.revision).not.toBe(canvas.revision);
  expect(source.fileId).toBeTruthy();
  expect(source.revision).toBeTruthy();
  return source;
}
