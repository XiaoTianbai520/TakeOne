// @vitest-environment jsdom
import { cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { ReactFlowProvider } from "@xyflow/react";
import { afterEach, describe, expect, it, vi } from "vitest";
import { createEditor, EditorContext } from "@/canvas/editor";
import type { CanvasDocument, ProjectFiles } from "@/canvas/files";
import { AssetActions } from "@/canvas/assetActions";
import { VideoEditorCard } from "@/canvas/videoEditorCard";
import { InlinePromptComposer } from "@/canvas/inlinePromptComposer";
import { useGenerationTask } from "@/canvas/generationTask";
import { Generation } from "@/canvas/generation";
import type { MediaModel } from "@/mediaModels";
import { queryClient as sessionQueryClient } from "@/session";

vi.mock("plyr", () => ({ default: class {} }));

const mockRequest = vi.fn();
vi.mock("@/session", () => ({
  request: (...args: unknown[]) => mockRequest(...args),
  useUser: () => ({ id: 1, username: "director", nickname: "导演" }),
  errorText: (e: unknown) => (e instanceof Error ? e.message : String(e)),
  queryClient: new QueryClient(),
}));

const sampleVideoModels: MediaModel[] = [
  {
    id: "clip",
    providerId: "studio",
    providerLabel: "片场",
    modelId: "clip",
    label: "短片模型",
    type: "video",
    mode: ["text", "singleImage", "multiReference"],
    supportedRatios: ["16:9", "9:16"],
    durationResolutionMap: [
      { duration: [5, 8], resolution: ["720p", "1080p"] },
    ],
    audio: "optional",
  },
];

vi.mock("@/mediaModels", () => ({
  useMediaModels: () => ({
    data: sampleVideoModels,
    isPending: false,
    isError: false,
  }),
}));

function setupWorkspace(doc: CanvasDocument) {
  const files = {
    projectId: 1,
    isRevisionConflict: () => false,
    acquireUrl: () => ({ url: Promise.resolve("blob:mock"), release: () => {} }),
    async writeJsonSnapshot() { return "2"; },
  } as unknown as ProjectFiles;
  const editor = createEditor(files, "episode.json", {
    document: structuredClone(doc),
    revision: "1",
    fileId: "file-1",
  });
  const qc = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  const wrap = (ui: React.ReactNode) => (
    <QueryClientProvider client={qc}>
      <ReactFlowProvider>
        <EditorContext value={editor}>{ui}</EditorContext>
      </ReactFlowProvider>
    </QueryClientProvider>
  );
  return { editor, wrap };
}

afterEach(() => {
  cleanup();
  mockRequest.mockReset();
});

describe("VideoEditorCard 画布剪辑器卡片", () => {
  it("区分已就绪与等待输入素材，展示上游新版本可替换提示，并触发打开剪辑器与选材钩子", () => {
    const doc: CanvasDocument = {
      toonflowCanvas: true,
      viewport: { x: 0, y: 0, zoom: 1 },
      nodes: [
        {
          id: "vid-ready",
          type: "videoGenerationNode",
          position: { x: 0, y: 0 },
          data: {
            label: "镜头 01 视频",
            outputs: { video: { dataType: "VIDEO", value: { url: "assets/v1/c3.mp4", mimeType: "video/mp4" } } },
          },
        },
        {
          id: "vid-wait",
          type: "videoGenerationNode",
          position: { x: 0, y: 200 },
          data: { label: "镜头 02 视频" },
        },
        {
          id: "cut",
          type: "videoEditorNode",
          position: { x: 400, y: 0 },
          data: {
            label: "第 1 集剪辑器",
            videoClips: [{
              id: "clip-1",
              sourceNodeId: "vid-ready",
              adoptedOutputUrl: "assets/v1/c1.mp4",
              adoptedVersion: 1,
            }],
          },
        },
      ],
      edges: [
        { id: "e1", source: "vid-ready", target: "cut", sourceHandle: "video", targetHandle: "in" },
        { id: "e2", source: "vid-wait", target: "cut", sourceHandle: "video", targetHandle: "in" },
      ],
    };

    const { editor, wrap } = setupWorkspace(doc);
    render(wrap(<VideoEditorCard node={doc.nodes[2]} />));

    expect(screen.getByText("镜头 01 视频")).toBeTruthy();
    expect(screen.getByText("镜头 02 视频")).toBeTruthy();
    expect(screen.getAllByText("等待输入").length).toBeGreaterThan(0);
    expect(screen.getByText(/上游有新版本，可替换/)).toBeTruthy();
    expect(screen.getByText(/草稿/)).toBeTruthy();

    fireEvent.click(screen.getByRole("button", { name: "打开剪辑器" }));
    expect(editor.store.getState().videoEditorId).toBe("cut");

    fireEvent.click(screen.getByRole("button", { name: "选材" }));
    expect(editor.store.getState().videoEditorPickerId).toBe("cut");
  });
});

function VideoPrompt({ node }: { node: CanvasDocument["nodes"][number] }) {
  const job = useGenerationTask(node, "video");
  return <InlinePromptComposer node={node} type="video" job={job} />;
}

describe("原素材续作", () => {
  it.each([["image", "图片"], ["audio", "音频"], ["video", "视频"]] as const)(
    "%s 未提交的提示词切回仍可用，无模型时只创建独立草稿", (type, title) => {
      const node = { id: "original", type: type + "Node", position: { x: 0, y: 0 }, data: { label: "原素材" } };
      const { editor, wrap } = setupWorkspace({
        toonflowCanvas: true, viewport: { x: 0, y: 0, zoom: 1 }, nodes: [node], edges: [],
      });
      const panel = () => wrap(<InlinePromptComposer node={node} type={type} />);
      const input = () => screen.getByRole("textbox", { name: title + "提示词" }) as HTMLTextAreaElement;
      const view = render(panel());
      fireEvent.change(input(), { target: { value: "续写镜头" } });
      view.unmount();
      render(panel());
      expect(input().value).toBe("续写镜头");
      fireEvent.click(screen.getByRole("button", { name: "创建" + title + "草稿" }));
      const { nodes } = editor.store.getState().document;
      expect(nodes).toHaveLength(2);
      expect(nodes[0].data?.prompt).toBe(type === "video" ? "续写镜头" : undefined);
      expect(nodes[1].data?.prompt).toBe("续写镜头");
      expect(nodes[1].data?.generation).toBeUndefined();
      expect(nodes[1].data?.model).toBeUndefined();
      expect(mockRequest).not.toHaveBeenCalled();
    },
  );
});

describe("InlinePromptComposer 视频节点提示词面板", () => {
  it("直接导出与从历史重新添加的合成视频均展示提示词面板、合成标记、不回填提示词且编辑不自动提交", () => {
    const exportedVideo = {
      id: "composed-direct",
      type: "videoNode",
      position: { x: 800, y: 0 },
      data: {
        label: "第 1 集 · 成片 v1",
        origin: "composed",
        composedFromEditorId: "cut",
        outputs: { video: { dataType: "VIDEO", value: { url: "assets/out/v1.mp4", mimeType: "video/mp4" } } },
      },
    };
    const historyVideo = {
      id: "composed-history",
      type: "videoNode",
      position: { x: 800, y: 300 },
      data: {
        label: "历史重新添加成片",
        origin: "composed",
        outputs: { video: { dataType: "VIDEO", value: { url: "assets/out/v2.mp4", mimeType: "video/mp4" } } },
      },
    };
    const doc: CanvasDocument = {
      toonflowCanvas: true,
      viewport: { x: 0, y: 0, zoom: 1 },
      nodes: [exportedVideo, historyVideo],
      edges: [],
    };

    for (const node of [exportedVideo, historyVideo]) {
      const { editor, wrap } = setupWorkspace(doc);
      render(wrap(<InlinePromptComposer node={node} type="video" />));

      // 展示合成来源标记
      expect(screen.getByText("合成")).toBeTruthy();
      // 提示词框默认为空，不反推或回填上游提示词
      const box = screen.getByRole("textbox", { name: "视频提示词" }) as HTMLTextAreaElement;
      expect(box.value).toBe("");

      // 允许编写新提示词，且不自动提交生成、不改写原成片 outputs
      fireEvent.change(box, { target: { value: "续写雨夜告别镜头" } });
      const updated = editor.store.getState().document.nodes.find(n => n.id === node.id)!;
      expect(updated.data?.prompt).toBe("续写雨夜告别镜头");
      expect(updated.data?.outputs).toEqual(node.data.outputs);
      expect(mockRequest).not.toHaveBeenCalled();

      cleanup();
    }
  });

  it("当视频生成节点上游仍在等待输入时，允许编辑提示词但阻断提交并说明原因", () => {
    const doc: CanvasDocument = {
      toonflowCanvas: true,
      viewport: { x: 0, y: 0, zoom: 1 },
      nodes: [
        { id: "img1", type: "imageGenerationNode", position: { x: 0, y: 0 }, data: { label: "镜头 01 底图" } },
        {
          id: "vid1",
          type: "videoGenerationNode",
          position: { x: 320, y: 0 },
          data: {
            label: "镜头 01 视频",
            model: JSON.stringify(["studio", "clip"]),
            prompt: "镜头缓慢推近",
            mentions: [],
            fileInputs: [{ sourceId: "img1", role: "参考图" }],
          },
        },
      ],
      edges: [
        { id: "e1", source: "img1", target: "vid1", sourceHandle: "image", targetHandle: "in" },
      ],
    };

    const { editor, wrap } = setupWorkspace(doc);
    render(wrap(<VideoPrompt node={doc.nodes[1]} />));

    // 显示等待输入原因
    expect(screen.getByText(/等待输入：上游「镜头 01 底图」尚未生成产物/)).toBeTruthy();

    // 提示词仍可自由编辑
    const box = screen.getByRole("textbox", { name: "视频提示词" }) as HTMLTextAreaElement;
    fireEvent.change(box, { target: { value: "改为特写推进" } });
    expect(editor.store.getState().document.nodes[1].data?.prompt).toBe("改为特写推进");

    // 提交按钮被禁用，不会发起任何生成请求
    const submitBtn = screen.getByRole("button", { name: "提交视频生成" }) as HTMLButtonElement;
    expect(submitBtn.disabled).toBe(true);
    expect(mockRequest).not.toHaveBeenCalled();
  });

  it("合成视频节点点击提交会在右侧创建新视频生成节点，不改写原成片 outputs", () => {
    const originalOutputs = {
      video: { dataType: "VIDEO", value: { url: "assets/out/final.mp4", mimeType: "video/mp4" } },
    };
    const doc: CanvasDocument = {
      toonflowCanvas: true,
      viewport: { x: 0, y: 0, zoom: 1 },
      nodes: [
        {
          id: "composed-1",
          type: "videoNode",
          position: { x: 400, y: 100 },
          data: {
            label: "第 1 集 · 成片",
            origin: "composed",
            model: JSON.stringify(["studio", "clip"]),
            prompt: "承接片尾继续航拍海面",
            outputs: originalOutputs,
          },
        },
      ],
      edges: [],
    };

    const { editor, wrap } = setupWorkspace(doc);
    render(wrap(<InlinePromptComposer node={doc.nodes[0]} type="video" />));

    const submitBtn = screen.getByRole("button", { name: "创建视频草稿" }) as HTMLButtonElement;
    expect(submitBtn.disabled).toBe(false);
    fireEvent.click(submitBtn);

    const nodes = editor.store.getState().document.nodes;
    expect(nodes).toHaveLength(2);
    expect(nodes[0].data?.outputs).toEqual(originalOutputs);
    expect(nodes[1].type).toBe("videoGenerationNode");
    expect(nodes[1].data?.prompt).toBe("承接片尾继续航拍海面");
    expect(nodes[1].data?.generation).toBeUndefined();
    expect(mockRequest).not.toHaveBeenCalled();
  });
});

describe("Generation 卡片候选切换", () => {
  it("四份候选默认第一份，点击切换至候选 3 更新节点输出且不触发请求", () => {
    const candidates = [1, 2, 3, 4].map(i => ({
      url: `assets/img/c${i}.png`,
      mimeType: "image/png",
      assetId: `id-${i}`,
    }));
    const doc: CanvasDocument = {
      toonflowCanvas: true,
      viewport: { x: 0, y: 0, zoom: 1 },
      nodes: [
        {
          id: "img-gen",
          type: "imageGenerationNode",
          position: { x: 0, y: 0 },
          data: {
            label: "镜头 01 图片",
            candidates,
            outputs: { image: { dataType: "IMAGE", value: candidates[0] } },
          },
        },
      ],
      edges: [],
    };

    const { editor, wrap } = setupWorkspace(doc);
    render(wrap(<Generation node={doc.nodes[0]} type="image" />));

    expect(screen.getByText("候选 1/4")).toBeTruthy();
    const btn3 = screen.getByRole("button", { name: "切换至候选 3" });
    fireEvent.click(btn3);

    const updated = editor.store.getState().document.nodes[0];
    expect(updated.data?.selectedCandidateIndex).toBe(2);
    expect((updated.data?.outputs as { image: { value: { url: string } } }).image.value.url)
      .toBe("assets/img/c3.png");
    expect(mockRequest).not.toHaveBeenCalled();
  });

  it("预览与提交媒体生成任务均在 canvasInput 中携带 fileId（115-storyboard.md）", async () => {
    sessionQueryClient.setQueryData(["session"], { id: 1, username: "director", nickname: "导演" });
    mockRequest.mockImplementation(async (config: { url: string }) => {
      if (config.url === "/api/ai/media/preview") {
        return {
          fields: { prompt: "海面推镜", mode: "text", revision: "1" },
          images: [],
          videos: [],
          audios: [],
          frames: [],
          text: "海面推镜",
          problem: "",
        };
      }
      if (config.url === "/api/ai/media/tasks") {
        return { taskId: "t-1" };
      }
      return null;
    });

    const doc: CanvasDocument = {
      toonflowCanvas: true,
      viewport: { x: 0, y: 0, zoom: 1 },
      nodes: [
        {
          id: "vid-1",
          type: "videoGenerationNode",
          position: { x: 0, y: 0 },
          data: {
            label: "镜头 01 视频",
            model: JSON.stringify(["studio", "clip"]),
            prompt: "海面推镜",
            mentions: [],
            fileInputs: [],
            speakers: ["hero-subject"],
            negativePrompt: "模糊，重影",
            seed: 42,
            steps: 28,
            workflowParameters: { cfg: 7.5 },
            other: { cfg: 7.5 },
          },
        },
      ],
      edges: [],
    };

    const { wrap } = setupWorkspace(doc);
    render(wrap(<VideoPrompt node={doc.nodes[0]} />));

    await waitFor(() => {
      const previewCall = mockRequest.mock.calls.find(([c]) => (c as { url?: string })?.url === "/api/ai/media/preview");
      expect(previewCall).toBeTruthy();
      expect((previewCall![0] as { data: { canvasInput: unknown } }).data.canvasInput).toEqual({
        path: "episode.json",
        fileId: "file-1",
        revision: "1",
        nodeId: "vid-1",
      });
    });

    const submitBtn = screen.getByRole("button", { name: "提交视频生成" }) as HTMLButtonElement;
    await waitFor(() => expect(submitBtn.disabled).toBe(false));
    fireEvent.click(submitBtn);

    await waitFor(() => {
      const taskCall = mockRequest.mock.calls.find(([c]) => (c as { url?: string })?.url === "/api/ai/media/tasks");
      expect(taskCall).toBeTruthy();
      const payload = (taskCall![0] as { data: Record<string, unknown> }).data;
      expect(payload.canvasInput).toEqual({
        path: "episode.json",
        fileId: "file-1",
        revision: "2",
        nodeId: "vid-1",
      });
      expect(payload.speakers).toEqual(["hero-subject"]);
      expect(payload.negativePrompt).toBe("模糊，重影");
      expect(payload.seed).toBe(42);
      expect(payload.steps).toBe(28);
      expect(payload.workflowParameters).toEqual({ cfg: 7.5 });
      expect(payload.other).toEqual({ cfg: 7.5 });
    });
  });

  it("InlinePromptComposer 在预览返回关键帧时阻断未确认提交，确认后透传 confirmedFrames", async () => {
    sessionQueryClient.setQueryData(["session"], { id: 1, username: "director", nickname: "导演" });
    mockRequest.mockImplementation(async (config: { url: string }) => {
      if (config.url === "/api/ai/media/preview") {
        return {
          fields: { prompt: "@主角 奔跑", mode: "singleImage", revision: "1" },
          images: [{ sourceId: "subj-1", name: "主角", file: { url: "a.mp4", mimeType: "video/mp4" }, role: "关键帧" }],
          videos: [],
          audios: [],
          frames: [{ sourceId: "subj-1", sha256: "abc123", jpeg: "AAAA" }],
          text: "@主角 奔跑",
          problem: "",
        };
      }
      if (config.url === "/api/ai/media/tasks") return { taskId: "t-2" };
      return null;
    });

    const doc: CanvasDocument = {
      toonflowCanvas: true,
      viewport: { x: 0, y: 0, zoom: 1 },
      nodes: [
        {
          id: "vid-kf",
          type: "videoGenerationNode",
          position: { x: 0, y: 0 },
          data: {
            label: "镜头关键帧测试",
            model: JSON.stringify(["studio", "clip"]),
            prompt: "主角奔跑",
            mentions: [],
            fileInputs: [],
          },
        },
      ],
      edges: [],
    };

    const { wrap } = setupWorkspace(doc);
    render(wrap(<VideoPrompt node={doc.nodes[0]} />));

    const confirmBtn = await screen.findByRole("button", { name: "确认使用关键帧" });
    const submitBtn = screen.getByRole("button", { name: "提交视频生成" }) as HTMLButtonElement;
    expect(submitBtn.disabled).toBe(true);

    fireEvent.click(confirmBtn);
    await waitFor(() => expect(submitBtn.disabled).toBe(false));

    fireEvent.click(submitBtn);
    await waitFor(() => {
      const taskCall = mockRequest.mock.calls.find(([c]) => (c as { url?: string })?.url === "/api/ai/media/tasks");
      expect(taskCall).toBeTruthy();
      expect((taskCall![0] as { data: { confirmedFrames: unknown } }).data.confirmedFrames).toEqual([
        { sourceId: "subj-1", sha256: "abc123" },
      ]);
    });
  });

  it("复制画布 textNode 时剥离 originalPath 与 originalName，避免 409 冲突（111-text.md）", async () => {
    const written: Array<{ path: string; text: string }> = [];
    const doc: CanvasDocument = {
      toonflowCanvas: true,
      viewport: { x: 0, y: 0, zoom: 1 },
      nodes: [
        {
          id: "text-1",
          type: "textNode",
          position: { x: 0, y: 0 },
          data: {
            label: "导入原稿",
            textPath: "assets/text-1/content.md",
            originalPath: "assets/text-1/original.md",
            originalName: "原稿.md",
          },
        },
      ],
      edges: [],
    };
    const files = {
      projectId: 1,
      isRevisionConflict: () => false,
      acquireUrl: () => ({ url: Promise.resolve("blob:mock"), release: () => {} }),
      async readTextSnapshot() { return { text: "# 正文", revision: "1", fileId: "body-1" }; },
      async write(path: string, text: string) { written.push({ path, text }); },
      async writeJsonSnapshot() { return "2"; },
    } as unknown as ProjectFiles;
    const editor = createEditor(files, "episode.json", {
      document: structuredClone(doc),
      revision: "1",
      fileId: "file-1",
    });
    const qc = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    render(
      <QueryClientProvider client={qc}>
        <EditorContext value={editor}>
          <AssetActions node={doc.nodes[0]} />
        </EditorContext>
      </QueryClientProvider>,
    );

    fireEvent.click(screen.getByRole("button", { name: "复制 导入原稿" }));

    await waitFor(() => {
      expect(editor.store.getState().document.nodes).toHaveLength(2);
    });
    const copy = editor.store.getState().document.nodes[1];
    expect(copy.data?.textPath).toBe(`assets/${copy.id}/content.md`);
    expect(copy.data?.originalPath).toBeUndefined();
    expect(copy.data?.originalName).toBeUndefined();
    expect(written).toEqual([{ path: `assets/${copy.id}/content.md`, text: "# 正文" }]);
  });
});
