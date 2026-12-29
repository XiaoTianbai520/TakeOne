// @vitest-environment jsdom
import { cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { isComposedVideo, validateConnection } from "@/canvas/connections";
import { createEditor, EditorContext } from "@/canvas/editor";
import type { CanvasDocument, CanvasNode, ProjectFiles } from "@/canvas/files";
import { InlinePromptComposer } from "@/canvas/inlinePromptComposer";
import { appendConnectedSourceToEditor, readEditorDraft } from "@/canvas/videoEditorDraft";

const mockRequest = vi.fn();

vi.mock("@/session", () => ({
  request: (...args: unknown[]) => mockRequest(...args),
  useUser: () => ({ id: 1, username: "director", nickname: "导演" }),
  errorText: (e: unknown) => (e instanceof Error ? e.message : String(e)),
  queryClient: new QueryClient(),
}));

vi.mock("@/mediaModels", () => ({
  useMediaModels: () => ({
    isPending: false,
    isError: false,
    data: [
      {
        providerId: "studio",
        providerLabel: "工作室",
        modelId: "clip-v2",
        label: "镜头视频 v2",
        type: "video",
        mode: ["text", "image", "video"],
        supportedRatios: ["16:9", "9:16"],
        durationResolutionMap: [{ duration: [5, 10], resolution: ["720p", "1080p"] }],
        audio: "optional",
      },
    ],
  }),
}));

function makeReuseDoc(): CanvasDocument {
  const directExportNode: CanvasNode = {
    id: "composed-direct-45s",
    type: "videoNode",
    position: { x: 400, y: 100 },
    data: {
      label: "第一集 45 秒成片",
      origin: "composed",
      composedFromEditorId: "ed-old",
      exportJobId: "job-45s",
      outputs: {
        video: {
          dataType: "VIDEO",
          value: { url: "assets/out-45s.mp4", mimeType: "video/mp4", durationMs: 45000, assetId: "asset-45s" },
        },
      },
    },
  };
  const readdedHistoryNode: CanvasNode = {
    id: "composed-readded-60s",
    type: "videoNode",
    position: { x: 400, y: 380 },
    data: {
      label: "第一集 60 秒成片（重新添加）",
      origin: "composed",
      outputs: {
        video: {
          dataType: "VIDEO",
          value: { url: "assets/readded-60s.mp4", mimeType: "video/mp4", durationMs: 60000, assetId: "asset-60s" },
        },
      },
    },
  };
  const newEditorNode: CanvasNode = {
    id: "ed-new",
    type: "videoEditorNode",
    position: { x: 900, y: 200 },
    data: { label: "第二集剪辑器" },
  };
  return {
    toonflowCanvas: true,
    viewport: { x: 0, y: 0, zoom: 1 },
    nodes: [directExportNode, readdedHistoryNode, newEditorNode],
    edges: [],
  };
}

function makeEditor(doc: CanvasDocument) {
  let rev = 1;
  const files = {
    projectId: 10,
    isRevisionConflict: () => false,
    acquireUrl: (p: string) => ({ url: Promise.resolve("blob:" + p), release: () => {} }),
    async readTextSnapshot() {
      return { text: JSON.stringify(doc), revision: String(rev), fileId: "canvas-reuse-1" };
    },
    async writeJsonSnapshot() {
      rev += 1;
      return String(rev);
    },
  } as unknown as ProjectFiles;
  const editor = createEditor(files, "ep2.json", {
    document: structuredClone(doc),
    revision: "1",
    fileId: "canvas-reuse-1",
  });
  const qc = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  const wrap = (ui: React.ReactNode) => (
    <QueryClientProvider client={qc}>
      <EditorContext value={editor}>{ui}</EditorContext>
    </QueryClientProvider>
  );
  return { editor, wrap };
}

beforeEach(() => {
  mockRequest.mockReset();
});

afterEach(() => {
  cleanup();
});

describe("成片视频节点复用（直接导出 & 历史重新添加）(#120)", () => {
  it("直接导出的 45 秒成片与历史重新添加的 60 秒成片均可接入新剪辑器", () => {
    let doc = makeReuseDoc();

    for (const nodeId of ["composed-direct-45s", "composed-readded-60s"]) {
      const node = doc.nodes.find(n => n.id === nodeId)!;
      expect(isComposedVideo(node)).toBe(true);
      expect(validateConnection(doc, {
        source: nodeId,
        target: "ed-new",
        sourceHandle: "video",
        targetHandle: "in",
      })).toEqual({ valid: true });

      doc = {
        ...doc,
        edges: [
          ...doc.edges,
          { id: `e-${nodeId}`, source: nodeId, target: "ed-new", sourceHandle: "video", targetHandle: "in" },
        ],
      };
      doc = appendConnectedSourceToEditor(doc, "ed-new", nodeId);
    }

    const newEditorDraft = readEditorDraft(doc.nodes.find(n => n.id === "ed-new")!, doc);
    expect(newEditorDraft.videoClips.map(c => c.sourceNodeId)).toEqual([
      "composed-direct-45s",
      "composed-readded-60s",
    ]);
    expect(newEditorDraft.videoClips.map(c => c.sourceDurationSec)).toEqual([45, 60]);
  });

  it.each([
    ["直接导出的 45 秒成片", "composed-direct-45s", "assets/out-45s.mp4"],
    ["历史重新添加的 60 秒成片", "composed-readded-60s", "assets/readded-60s.mp4"],
  ])("%s 选中后显示标准提示词面板（含「合成」标记、零回填提示词、可编辑且零自动提交、原输出不变）", async (_title, nodeId, expectedUrl) => {
    const doc = makeReuseDoc();
    const { editor, wrap } = makeEditor(doc);
    const node = editor.store.getState().document.nodes.find(n => n.id === nodeId)!;

    render(wrap(<InlinePromptComposer node={node} type="video" />));

    // 显示「合成」来源徽章
    expect(screen.getByLabelText("来源：合成").textContent).toContain("合成");

    // 提示词为空（绝不回填上游提示词）
    const textarea = screen.getByLabelText("视频提示词") as HTMLTextAreaElement;
    expect(textarea.value).toBe("");

    // 编辑新的提示词，核对未自动发起任何生成请求，且原成片 outputs.video 完好无损
    fireEvent.change(textarea, { target: { value: "雨夜海面拉远镜头，续写尾声" } });
    await waitFor(() => {
      const updated = editor.store.getState().document.nodes.find(n => n.id === nodeId)!;
      expect(updated.data?.prompt).toBe("雨夜海面拉远镜头，续写尾声");
      expect((updated.data?.outputs as { video: { value: { url: string } } }).video.value.url).toBe(expectedUrl);
      expect(updated.data?.origin).toBe("composed");
    });

    // 选择模型与参数后，未点击提交前零网络请求
    expect(mockRequest).not.toHaveBeenCalled();
  });
});
