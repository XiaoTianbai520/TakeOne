import { describe, expect, it } from "vitest";
import { readCanvasDocument, writeCanvasDocument } from "@/lib/canvasDocument";

const path = "分镜/第一幕.json";
const scene = {
  toonflowCanvas: true as const,
  nodes: [
    { id: "script", type: "textNode", position: { x: -20.5, y: 16 }, data: { label: "开场", textPath: "assets/script/content.md" } },
    { id: "image", type: "imageNode", position: { x: 245, y: -200 }, data: { outputs: { image: { dataType: "IMAGE", value: { url: "assets/image/首帧.png", mimeType: "image/png" } } } } },
    { id: "shot", type: "videoGenerationNode", position: { x: 652, y: 28 }, data: { model: '["studio","firstFrame"]', prompt: "进站\n夜景", duration: 5 } },
  ],
  edges: [{ id: "frame", source: "image", sourceHandle: "image", target: "shot", targetHandle: "in" }],
  viewport: { x: 72, y: -10, zoom: 0.75 },
};

describe("现行画布", () => {
  it("编辑并重开时保留节点、连线、视角、正文和素材路径以及工作流参数", async () => {
    let text = JSON.stringify(scene);
    let version = "7";
    const files = {
      readTextSnapshot: async () => ({ text, revision: version, encoding: "utf-8" as const }),
      read: async () => { throw new Error("快照体积未超限"); },
      writeJsonSnapshot: async (file: string, data: unknown, expected: string) => {
        if (file !== path || expected !== version) throw new Error("目标画布或版本不匹配");
        text = JSON.stringify(data);
        version = "8";
        return version;
      },
    };
    const { document, revision } = await readCanvasDocument(files, path);
    document.nodes[0]!.position.x = 65;
    expect(await writeCanvasDocument(files, path, document, revision)).toBe("8");
    const expected = structuredClone(scene);
    expected.nodes[0]!.position.x = 65;
    expect(await readCanvasDocument(files, path)).toEqual({ document: expected, revision: "8" });
  });
});

describe("读写应用相同校验", () => {
  it.each([
    { ...scene, toonflowCanvas: undefined, __toonflowCanvas__: true },
    { ...scene, toonflowCanvas: "true" },
    { ...scene, position: [0, 0], zoom: 1 },
    { ...scene, viewport: { x: 0, y: 0, zoom: 0 } },
    { ...scene, nodes: [...scene.nodes, scene.nodes[0]] },
    { ...scene, nodes: [...scene.nodes, { id: "../other", position: { x: 0, y: 0 } }] },
    { ...scene, nodes: [...scene.nodes, { id: "invalid", position: { x: 0, y: null } }] },
    { ...scene, edges: [...scene.edges, scene.edges[0]] },
    { ...scene, edges: [{ id: "edge", source: "missing", target: "shot" }] },
  ])("拒绝旧格式和无效的节点、连线或视角 %#", async invalid => {
    const files = {
      readTextSnapshot: async () => ({ text: JSON.stringify(invalid), revision: "1" }),
      read: async () => { throw new Error("快照体积未超限"); },
      writeJsonSnapshot: async () => "2",
    };
    await expect(readCanvasDocument(files, path)).rejects.toThrow("画布");
    await expect(writeCanvasDocument(files, path, invalid as typeof scene, "1")).rejects.toThrow("画布");
  });

  it("拒绝无版本的保存，防止被服务端作为无条件覆盖", async () => {
    const files = { writeJsonSnapshot: async () => "2" };
    await expect(writeCanvasDocument(files, path, scene, "  ")).rejects.toThrow("版本");
  });
});

it("超过 20 MiB 的画布按同一批原始字节计算版本，编辑后能重开", async () => {
  const large = structuredClone(scene);
  large.nodes[2]!.data.prompt = "夏".repeat(7 * 1024 * 1024);
  let bytes = new TextEncoder().encode(JSON.stringify(large));
  const hash = async () => Array.from(new Uint8Array(await crypto.subtle.digest("SHA-256", bytes)), b => b.toString(16).padStart(2, "0")).join("");
  const files = {
    readTextSnapshot: async () => { throw { isAxiosError: true, response: { status: 413 } }; },
    stat: async () => ({ id: "large-canvas", revision: "1" }),
    read: async () => bytes.buffer,
    writeJsonSnapshot: async (_file: string, data: unknown, expected: string) => {
      if (expected !== await hash()) throw new Error("版本不一致");
      bytes = new TextEncoder().encode(JSON.stringify(data));
      return "2";
    },
  };
  const { document, revision } = await readCanvasDocument(files, path);
  document.viewport.x = 100;
  await writeCanvasDocument(files, path, document, revision);
  const reopened = await readCanvasDocument(files, path);
  expect(reopened.fileId).toBe("large-canvas");
  expect(reopened.document.viewport.x).toBe(100);
  expect(reopened.document.nodes).toEqual(large.nodes);
  expect(reopened.document.edges).toEqual(large.edges);
  expect(reopened.revision).toBe(await hash());
}, 15000);
