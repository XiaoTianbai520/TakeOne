import { describe, expect, it } from "vitest";
import { readCanvasDocument, writeCanvasDocument } from "@/lib/canvasDocument";

const path = "分镜/第一幕.json";
import samples from "../../../../docs/api/122/canvas.json";
import type { CanvasDocument } from "@/lib/canvasDocument";

const scene: CanvasDocument = JSON.parse(samples.save.request.body);
describe("现行画布", () => {
  it("编辑并重开时保留节点、连线、视角、正文和素材路径以及工作流参数", async () => {
    let text = JSON.stringify(scene);
    let version = "7";
    const files = {
      readTextSnapshot: async () => ({ text, fileId: "canvas-id", revision: version, encoding: "utf-8" as const }),
      read: async () => { throw new Error("快照体积未超限"); },
      writeJsonSnapshot: async (file: string, data: unknown, expected: string) => {
        if (file !== path || expected !== version) throw new Error("目标画布或版本不匹配");
        text = JSON.stringify(data);
        version = "8";
        return version;
      },
    };
    const { document, revision, fileId } = await readCanvasDocument(files, path);
    document.nodes[0]!.position.x = 65;
    expect(await writeCanvasDocument(files, path, document, revision, fileId)).toBe("8");
    const expected = structuredClone(scene);
    expected.nodes[0]!.position.x = 65;
    expect(await readCanvasDocument(files, path)).toEqual({ document: expected, fileId: "canvas-id", revision: "8" });
  });
});

describe("读写应用相同校验", () => {
  it.each([
    ...["subjectNode", "imageGenerationNode", "videoEditorNode", "canvasGroup"].map(type => ({
      ...scene, nodes: [{ ...scene.nodes[0], type }],
      edges: [],
    })),
    { ...scene, nodes: [{ ...scene.nodes[0], width: 0 }], edges: [] },
    { ...scene, nodes: [{ ...scene.nodes[1], data: { ...scene.nodes[1].data, candidates: [] } }], edges: [] },
    { ...scene, edges: [] },
    { ...scene, edges: [{ ...scene.edges[0], sourceHandle: "image" }] },
    { ...scene, edges: [...scene.edges, { ...scene.edges[0], id: "extra" }] },

    { ...scene, toonflowCanvas: undefined, __toonflowCanvas__: true },
    { ...scene, toonflowCanvas: "true" },
    { ...scene, position: [0, 0], zoom: 1 },
    { ...scene, viewport: { x: 0, y: 0, zoom: 0 } },
    { ...scene, nodes: [...scene.nodes, scene.nodes[0]] },
    { ...scene, nodes: [...scene.nodes, { id: "../other", position: { x: 0, y: 0 } }] },
    { ...scene, nodes: [...scene.nodes, { id: "invalid", position: { x: 0, y: null } }] },
    { ...scene, edges: [...scene.edges, scene.edges[0]] },
    { ...scene, edges: [{ id: "edge", source: "missing", target: "v1" }] },
  ])("拒绝旧格式和无效的节点、连线或视角 %#", async invalid => {
    const files = {
      readTextSnapshot: async () => ({ fileId: "canvas-id", text: JSON.stringify(invalid), revision: "1" }),
      read: async () => { throw new Error("快照体积未超限"); },
      writeJsonSnapshot: async () => "2",
    };
    await expect(readCanvasDocument(files, path)).rejects.toThrow("画布");
    await expect(writeCanvasDocument(files, path, invalid as typeof scene, "1", "canvas-id")).rejects.toThrow("画布");
  });

  it("拒绝无版本的保存，防止被服务端作为无条件覆盖", async () => {
    const files = { writeJsonSnapshot: async () => "2" };
    await expect(writeCanvasDocument(files, path, scene, "  ")).rejects.toThrow("版本");
  });
});

it("超过 20 MiB 的画布按服务端文件身份和版本读取原始字节，编辑后能重开", async () => {
  const large = structuredClone(scene);
  large.nodes[2]!.data!.prompt = "夏".repeat(7 * 1024 * 1024);
  let bytes = new TextEncoder().encode(JSON.stringify(large));
  let revisionNumber = 1;
  const files = {
    readTextSnapshot: async () => { throw { isAxiosError: true, response: { status: 413 } }; },
    stat: async () => ({ id: "large-canvas", revision: String(revisionNumber) }),
    read: async (_path, _signal, identity) => {
      expect(identity).toEqual({ id: "large-canvas", revision: String(revisionNumber) });
      return bytes.buffer;
    },
    writeJsonSnapshot: async (_file: string, data: unknown, expected: string) => {
      if (expected !== String(revisionNumber)) throw new Error("版本不一致");
      bytes = new TextEncoder().encode(JSON.stringify(data));
      return String(++revisionNumber);
    },
  };
  const { document, revision, fileId } = await readCanvasDocument(files, path);
  document.viewport.x = 100;
  await writeCanvasDocument(files, path, document, revision, fileId);
  const reopened = await readCanvasDocument(files, path);
  expect(reopened.fileId).toBe("large-canvas");
  expect(reopened.document.viewport.x).toBe(100);
  expect(reopened.document.nodes).toEqual(large.nodes);
  expect(reopened.document.edges).toEqual(large.edges);
  expect(reopened.revision).toBe("2");
}, 15000);

it.each([["", "9"], ["canvas-id", "old"], ["canvas-id", ""]])("无有效画布身份禁止读取与覆盖 %s %s", async (fileId, revision) => {
  const files = {
    readTextSnapshot: async () => ({ fileId, revision, text: JSON.stringify(scene) }),
    read: async () => new ArrayBuffer(0),
    writeJsonSnapshot: async () => "10",
  };
  await expect(readCanvasDocument(files, path)).rejects.toThrow("画布");
  await expect(writeCanvasDocument(files, path, scene, revision, fileId)).rejects.toThrow("画布");
});
