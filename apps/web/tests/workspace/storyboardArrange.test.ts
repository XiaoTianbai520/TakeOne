import { describe, expect, it, vi } from "vitest";
import { createEditor } from "@/canvas/editor";
import type { CanvasDocument, ProjectFiles } from "@/canvas/files";
import { scriptCall } from "@/assistant/script";

vi.mock("plyr", () => ({ default: class {} }));

function makeMockFiles(initial: CanvasDocument) {
  let stored = structuredClone(initial);
  let rev = 1;
  const files = {
    projectId: 1,
    isRevisionConflict: () => false,
    async stat(path: string) {
      return { id: "file-1", path, name: path, kind: "canvas", revision: String(rev), sha256: "sha-" + rev };
    },
    async readTextSnapshot(path: string) {
      return { text: JSON.stringify(stored), fileId: "file-1", revision: String(rev), sha256: "sha-" + rev, path };
    },
    async write(_path: string, content: string | Uint8Array) {
      stored = JSON.parse(typeof content === "string" ? content : new TextDecoder().decode(content));
      rev += 1;
      return { id: "file-1", revision: String(rev), sha256: "sha-" + rev };
    },
    async writeJsonSnapshot(_path: string, data: unknown) {
      stored = structuredClone(data as CanvasDocument);
      rev += 1;
      return String(rev);
    },
    async writeTextSnapshot(_path: string, content: string) {
      stored = JSON.parse(content);
      rev += 1;
      return String(rev);
    },
  } as unknown as ProjectFiles;
  const editor = createEditor(files, "episode.json", {
    document: stored,
    revision: "1",
    fileId: "file-1",
  });
  return { editor, getStored: () => stored };
}

describe("助手分镜编排（只编排模式）", () => {
  it("支持通过 addNode 创建剪辑器与生成节点并过滤非法状态字段", async () => {
    const { editor } = makeMockFiles({
      toonflowCanvas: true,
      viewport: { x: 0, y: 0, zoom: 1 },
      nodes: [],
      edges: [],
    });

    const addedEditor = await scriptCall(editor, {
      name: "addNode",
      args: { type: "videoEditorNode", position: { x: 900, y: 0 }, label: "第 1 集剪辑器" },
    }, new AbortController().signal) as { node: { id: string; type: string; label: string } };
    expect(addedEditor.node.type).toBe("videoEditorNode");
    expect(addedEditor.node.label).toBe("第 1 集剪辑器");

    const addedShot = await scriptCall(editor, {
      name: "addNode",
      args: {
        type: "imageGenerationNode",
        position: { x: 100, y: 0 },
        label: "镜头 01 图片",
        data: {
          shotNumber: "01",
          prompt: "雨夜灯塔",
          model: JSON.stringify(["studio", "photo"]),
          n: 4,
          generation: { owner: 1, key: "fake" },
          outputs: { image: { dataType: "IMAGE", value: { url: "fake.png", mimeType: "image/png" } } },
        },
      },
    }, new AbortController().signal) as { node: { id: string } };

    const saved = editor.store.getState().document.nodes.find(n => n.id === addedShot.node.id)!;
    expect(saved.data?.prompt).toBe("雨夜灯塔");
    expect(saved.data?.n).toBe(4);
    expect(saved.data?.generation).toBeUndefined();
    expect(saved.data?.outputs).toBeUndefined();
  });

  it("支持 arrangeStoryboard 创建三组镜头并连入指定剪辑器，不产生生成中状态且保留正文", async () => {
    const { editor } = makeMockFiles({
      toonflowCanvas: true,
      viewport: { x: 0, y: 0, zoom: 1 },
      nodes: [
        { id: "book", type: "textNode", position: { x: 0, y: 0 }, data: { label: "分镜脚本", textPath: "assets/book/content.md" } },
        { id: "cut", type: "videoEditorNode", position: { x: 1200, y: 0 }, data: { label: "第 1 集剪辑器" } },
      ],
      edges: [],
    });

    const result = await scriptCall(editor, {
      name: "arrangeStoryboard",
      args: {
        editorId: "cut",
        shots: ["01", "02", "03"].map(number => ({
          shotNumber: number,
          image: { providerId: "studio", modelId: "photo", modelLabel: "底图", prompt: `海面 ${number}`, n: 4, size: "2K" },
          video: { providerId: "studio", modelId: "clip", modelLabel: "短片", prompt: `推镜 ${number}`, duration: 5, resolution: "720p" },
        })),
      },
    }, new AbortController().signal) as { editorId: string; shots: Array<{ shotNumber: string; imageNodeId: string; videoNodeId: string; status: string }> };

    expect(result.editorId).toBe("cut");
    expect(result.shots).toHaveLength(3);
    expect(result.shots.every(s => s.status === "等待输入")).toBe(true);

    const doc = editor.store.getState().document;
    // 原有 2 个节点 + 3 组 × 2 = 8 个节点
    expect(doc.nodes).toHaveLength(8);
    // 每组 image->video + video->cut = 6 条线
    expect(doc.edges).toHaveLength(6);
    expect(doc.nodes[0]).toMatchObject({ id: "book", type: "textNode", data: { label: "分镜脚本", textPath: "assets/book/content.md" } });

    const editorEdges = doc.edges.filter(e => e.target === "cut");
    expect(editorEdges).toHaveLength(3);
    expect(editorEdges.every(e => e.sourceHandle === "video" && e.targetHandle === "in")).toBe(true);

    // 没有任何虚假的 generation（生成中）或 outputs 字段
    for (const node of doc.nodes) {
      expect(node.data?.generation).toBeUndefined();
      expect(node.data?.outputs).toBeUndefined();
    }

    // 修改第二镜提示词不影响第一、三镜和正文
    const shot2VideoId = result.shots[1].videoNodeId;
    editor.edit(current => ({
      ...current,
      nodes: current.nodes.map(n => n.id === shot2VideoId ? { ...n, data: { ...n.data, prompt: "改为航拍俯冲 02" } } : n),
    }));
    const updated = editor.store.getState().document;
    expect(updated.nodes.find(n => n.id === result.shots[0].videoNodeId)?.data?.prompt).toBe("推镜 01");
    expect(updated.nodes.find(n => n.id === result.shots[1].videoNodeId)?.data?.prompt).toBe("改为航拍俯冲 02");
    expect(updated.nodes.find(n => n.id === result.shots[2].videoNodeId)?.data?.prompt).toBe("推镜 03");
    expect(updated.nodes.find(n => n.id === "book")?.data?.label).toBe("分镜脚本");
  });

  it("connectEdges 接受待产出的匹配端口并拒绝自连与错误端口", async () => {
    const { editor } = makeMockFiles({
      toonflowCanvas: true,
      viewport: { x: 0, y: 0, zoom: 1 },
      nodes: [
        { id: "img", type: "imageGenerationNode", position: { x: 0, y: 0 }, data: { label: "底图" } },
        { id: "vid", type: "videoGenerationNode", position: { x: 300, y: 0 }, data: { label: "视频", prompt: "推镜", mentions: [] } },
        { id: "cut", type: "videoEditorNode", position: { x: 600, y: 0 }, data: { label: "剪辑器" } },
      ],
      edges: [],
    });

    await expect(scriptCall(editor, {
      name: "connectEdges",
      args: { edges: [{ source: "img", target: "cut" }] },
    }, new AbortController().signal)).rejects.toThrow(/剪辑器/);

    await expect(scriptCall(editor, {
      name: "connectEdges",
      args: { edges: [{ source: "img", target: "img" }] },
    }, new AbortController().signal)).rejects.toThrow(/自身/);

    await scriptCall(editor, {
      name: "connectEdges",
      args: {
        edges: [
          { source: "img", target: "vid", role: "参考图" },
          { source: "vid", target: "cut" },
        ],
      },
    }, new AbortController().signal);

    const doc = editor.store.getState().document;
    expect(doc.edges).toHaveLength(2);
    expect(doc.nodes.find(n => n.id === "vid")?.data?.fileInputs).toEqual([{ sourceId: "img", role: "参考图" }]);
  });
});
