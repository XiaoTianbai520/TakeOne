// @vitest-environment jsdom
import { cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { ReactFlowProvider } from "@xyflow/react";
import { afterEach, describe, expect, it, vi } from "vitest";
import { createEditor, EditorContext } from "@/canvas/editor";
import type { CanvasDocument, CanvasNode, ProjectFiles } from "@/canvas/files";
import { readEditorDraft } from "@/canvas/videoEditorDraft";
import { VideoEditorCard } from "@/canvas/videoEditorCard";
import { VideoEditorModal } from "@/canvas/videoEditorModal";
import { VideoEditorPicker, connectPlacedNodesToEditor } from "@/canvas/videoEditorPicker";

vi.mock("plyr", () => ({ default: class {} }));

const mockRequest = vi.fn();
vi.mock("@/session", () => ({
  request: (...args: unknown[]) => mockRequest(...args),
  useUser: () => ({ id: 1, username: "director", nickname: "导演" }),
  errorText: (e: unknown) => (e instanceof Error ? e.message : String(e)),
  queryClient: new QueryClient(),
}));

vi.mock("@/projects", () => ({
  useProjects: () => ({ data: [{ id: 1, name: "雨夜重逢", role: "owner", memberCount: 3 }] }),
  workspacePath: (id: number) => `/workspace?projectId=${id}`,
}));

vi.mock("react-router-dom", () => ({
  useNavigate: () => vi.fn(),
}));

function setupEditor(doc: CanvasDocument, opts?: { initialStatus?: "saved" | "conflict"; onRead?: () => CanvasDocument }) {
  let rev = 1;
  let stored = structuredClone(doc);
  const files = {
    projectId: 1,
    isRevisionConflict: () => false,
    acquireUrl: (path: string) => ({ url: Promise.resolve("blob:mock/" + path), release: () => {} }),
    async readTextSnapshot() {
      const current = opts?.onRead ? opts.onRead() : stored;
      return { text: JSON.stringify(current), revision: String(rev), fileId: "file-1" };
    },
    async writeJsonSnapshot(_path: string, data: CanvasDocument) {
      stored = structuredClone(data);
      rev += 1;
      return String(rev);
    },
  } as unknown as ProjectFiles;
  const editor = createEditor(files, "ep1.json", {
    document: structuredClone(doc),
    revision: "1",
    fileId: "file-1",
  });
  if (opts?.initialStatus === "conflict") {
    editor.store.setState({ status: "conflict", error: "画布版本冲突。其他成员已保存修改，你的编辑仍保留在此页面。" });
  }
  const qc = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  const wrap = (ui: React.ReactNode) => (
    <QueryClientProvider client={qc}>
      <ReactFlowProvider>
        <EditorContext value={editor}>{ui}</EditorContext>
      </ReactFlowProvider>
    </QueryClientProvider>
  );
  return { editor, wrap, setStored: (next: CanvasDocument, nextRev: number) => { stored = next; rev = nextRev; } };
}

function sampleEditorDoc(): CanvasDocument {
  const cand5s = { url: "assets/v1-5s.mp4", mimeType: "video/mp4", durationMs: 5000 };
  const cand8s = { url: "assets/v1-8s.mp4", mimeType: "video/mp4", durationMs: 8000 };
  const nodes: CanvasNode[] = [
    {
      id: "va",
      type: "videoGenerationNode",
      position: { x: 0, y: 0 },
      data: {
        label: "镜头 A",
        candidates: [cand5s, cand8s],
        selectedCandidateIndex: 1,
        outputs: { video: { dataType: "VIDEO", value: cand8s } },
      },
    },
    {
      id: "vb",
      type: "videoGenerationNode",
      position: { x: 0, y: 150 },
      data: {
        label: "镜头 B",
        outputs: { video: { dataType: "VIDEO", value: { url: "assets/b.mp4", mimeType: "video/mp4", durationMs: 4000 } } },
      },
    },
    {
      id: "v-wait",
      type: "videoGenerationNode",
      position: { x: 0, y: 300 },
      data: { label: "镜头 C（待产出）" },
    },
    {
      id: "a-voice",
      type: "audioNode",
      position: { x: 0, y: 420 },
      data: {
        label: "对白 B",
        outputs: { audio: { dataType: "AUDIO", value: { url: "assets/voice.mp3", mimeType: "audio/mpeg", durationMs: 2500 } } },
      },
    },
    {
      id: "ed-1",
      type: "videoEditorNode",
      position: { x: 420, y: 0 },
      data: {
        label: "第 1 集剪辑器",
        draftInitialized: true,
        exportSettings: { resolution: "1080P", fps: 24, format: "mp4" },
        videoClips: [
          {
            id: "clip-a",
            sourceNodeId: "va",
            sourceName: "镜头 A",
            adoptedVersion: 1,
            adoptedOutputUrl: cand5s.url,
            adoptedMimeType: "video/mp4",
            trimStartSec: 0,
            trimEndSec: 5,
            sourceDurationSec: 5,
            volume: 80,
            muted: false,
          },
          {
            id: "clip-b",
            sourceNodeId: "vb",
            sourceName: "镜头 B",
            adoptedVersion: 1,
            adoptedOutputUrl: "assets/b.mp4",
            adoptedMimeType: "video/mp4",
            trimStartSec: 0,
            trimEndSec: 4,
            sourceDurationSec: 4,
            volume: 90,
            muted: false,
          },
        ],
        audioClips: [
          {
            id: "voice-1",
            trackId: "voice",
            sourceNodeId: "a-voice",
            name: "对白 B",
            url: "assets/voice.mp3",
            mimeType: "audio/mpeg",
            linkedClipId: "clip-b",
            offsetFromLinkedSec: 1,
            startTimeSec: 6,
            durationSec: 2.5,
            volume: 100,
            fadeInSec: 0,
            fadeOutSec: 0,
            muted: false,
          },
          {
            id: "bgm-1",
            trackId: "bgm",
            name: "雨夜钢琴",
            url: "assets/bgm.mp3",
            mimeType: "audio/mpeg",
            offsetFromLinkedSec: 0,
            startTimeSec: 0,
            durationSec: 9,
            volume: 45,
            fadeInSec: 0.5,
            fadeOutSec: 0.5,
            muted: false,
          },
        ],
        subtitles: [
          {
            id: "sub-1",
            text: "雨声渐大，她推开了门。",
            linkedClipId: "clip-b",
            offsetFromLinkedSec: 1,
            startTimeSec: 6,
            durationSec: 2.5,
          },
        ],
      },
    },
    {
      id: "ed-2",
      type: "videoEditorNode",
      position: { x: 420, y: 360 },
      data: { label: "第 2 集剪辑器" },
    },
  ];
  return {
    toonflowCanvas: true,
    viewport: { x: 120, y: 80, zoom: 0.9 },
    nodes,
    edges: [
      { id: "e1", source: "va", target: "ed-1", sourceHandle: "video", targetHandle: "in" },
      { id: "e2", source: "vb", target: "ed-1", sourceHandle: "video", targetHandle: "in" },
      { id: "e3", source: "v-wait", target: "ed-1", sourceHandle: "video", targetHandle: "in" },
      { id: "e4", source: "a-voice", target: "ed-1", sourceHandle: "audio", targetHandle: "in" },
    ],
  };
}

afterEach(() => {
  cleanup();
  mockRequest.mockReset();
});

describe("VideoEditorCard 真实草稿预览卡片", () => {
  it("展示真实 <video> 预览、草稿时长、轨道摘要与可替换提示", async () => {
    const doc = sampleEditorDoc();
    const { wrap } = setupEditor(doc);
    render(wrap(<VideoEditorCard node={doc.nodes[4]} />));

    await waitFor(() => {
      const video = document.querySelector("video") as HTMLVideoElement | null;
      expect(video).toBeTruthy();
      expect(video?.getAttribute("src")).toBe("blob:mock/assets/v1-5s.mp4");
    });
    expect(screen.getByText(/剪辑预览 · 0:09/)).toBeTruthy();
    expect(screen.getByText(/2 镜头 · 2 音轨 · 1 字幕/)).toBeTruthy();
    expect(screen.getByText(/上游有新版本，可替换/)).toBeTruthy();
  });
});

describe("VideoEditorModal 全屏多轨剪辑器", () => {
  it("渲染真实 <video> 播放器、显示字幕、采用新版本、移动镜头联动、关闭不产生视频节点或历史", async () => {
    const doc = sampleEditorDoc();
    const { editor, wrap } = setupEditor(doc);
    editor.openVideoEditor("ed-1");

    render(wrap(<VideoEditorModal />));

    const dialog = screen.getByRole("dialog", { name: /第 1 集剪辑器/ });
    expect(dialog).toBeTruthy();

    // 真实 <video> 使用当前已采用的 5 秒版本
    await waitFor(() => {
      const video = dialog.querySelector('video[aria-label^="时间轴主预览"]') as HTMLVideoElement | null;
      expect(video).toBeTruthy();
      expect(video?.getAttribute("src")).toBe("blob:mock/assets/v1-5s.mp4");
    });

    // 展示等待输入的素材
    expect(screen.getByText("镜头 C（待产出）")).toBeTruthy();
    expect(screen.getByText("等待输入")).toBeTruthy();

    // 点击「采用新版本」后切换为 8 秒版本
    fireEvent.click(screen.getByRole("button", { name: /采用新版本.*镜头 A/ }));
    await waitFor(() => {
      const updated = readEditorDraft(editor.store.getState().document.nodes.find(n => n.id === "ed-1")!);
      expect(updated.videoClips[0].adoptedOutputUrl).toBe("assets/v1-8s.mp4");
      expect(updated.videoClips[0].trimEndSec).toBe(8);
    });

    // 选中镜头 B 并前移（镜头 B 从 8s 移到 0s -> 关联对白与字幕由 9s 移至 1s，BGM 保持 0s）
    fireEvent.click(screen.getByRole("button", { name: /视频片段 镜头 B/ }));
    fireEvent.click(screen.getByRole("button", { name: "前移镜头" }));
    const afterMove = readEditorDraft(editor.store.getState().document.nodes.find(n => n.id === "ed-1")!);
    expect(afterMove.videoClips[0].id).toBe("clip-b");
    expect(afterMove.audioClips.find(a => a.id === "voice-1")?.startTimeSec).toBe(1);
    expect(afterMove.subtitles[0].startTimeSec).toBe(1);
    expect(afterMove.audioClips.find(a => a.id === "bgm-1")?.startTimeSec).toBe(0);

    // 点击返回画布：关闭弹窗、保留原视角、不创建新视频节点或历史请求
    const countBeforeClose = editor.store.getState().document.nodes.length;
    fireEvent.click(screen.getByRole("button", { name: "返回画布" }));
    await waitFor(() => {
      expect(editor.store.getState().videoEditorId).toBeUndefined();
    });
    expect(editor.store.getState().document.nodes).toHaveLength(countBeforeClose);
    expect(editor.store.getState().document.viewport).toEqual({ x: 120, y: 80, zoom: 0.9 });
    expect(mockRequest).not.toHaveBeenCalled();
  });

  it("发生版本冲突时展示冲突横幅并保留本地修改", () => {
    const doc = sampleEditorDoc();
    const { editor, wrap } = setupEditor(doc, { initialStatus: "conflict" });
    editor.openVideoEditor("ed-1");

    render(wrap(<VideoEditorModal />));
    expect(screen.getByRole("alert").textContent).toMatch(/冲突/);
    const draft = readEditorDraft(editor.store.getState().document.nodes.find(n => n.id === "ed-1")!);
    expect(draft.videoClips).toHaveLength(2);
  });

  it("支持导入 .srt 字幕、复用同源素材分割、单次移除以及撤销/重做", async () => {
    const doc = sampleEditorDoc();
    const { editor, wrap } = setupEditor(doc);
    editor.openVideoEditor("ed-1");

    render(wrap(<VideoEditorModal />));

    // 导入 SRT 字幕
    const srtContent = "1\n00:00:00,000 --> 00:00:03,000\n导入的首句字幕\n";
    const fileInput = screen.getByLabelText("选择字幕文件") as HTMLInputElement;
    const file = new File([srtContent], "ep1.srt", { type: "text/plain" });
    Object.defineProperty(file, "text", { value: () => Promise.resolve(srtContent) });
    fireEvent.change(fileInput, { target: { files: [file] } });

    await waitFor(() => {
      const updated = readEditorDraft(editor.store.getState().document.nodes.find(n => n.id === "ed-1")!);
      expect(updated.subtitles.some(s => s.text === "导入的首句字幕")).toBe(true);
    });
    // 播放头默认在 0s，应立即在舞台展示导入的首句字幕
    expect(screen.getByLabelText("当前字幕预览").textContent).toContain("导入的首句字幕");

    // 复用镜头 B 一次，然后仅移除刚选中的复用片段 -> 原镜头 B 片段与源节点保留
    fireEvent.click(screen.getByRole("button", { name: "将 镜头 B 加入时间轴" }));
    expect(readEditorDraft(editor.store.getState().document.nodes.find(n => n.id === "ed-1")!).videoClips).toHaveLength(3);
    fireEvent.click(screen.getByRole("button", { name: "仅移除选中片段" }));
    const afterRemove = readEditorDraft(editor.store.getState().document.nodes.find(n => n.id === "ed-1")!);
    expect(afterRemove.videoClips).toHaveLength(2);
    expect(editor.store.getState().document.nodes.some(n => n.id === "vb")).toBe(true);

    // 点击撤销恢复刚移除的片段，再点击重做再次移除
    fireEvent.click(screen.getByRole("button", { name: "撤销" }));
    await waitFor(() => {
      expect(readEditorDraft(editor.store.getState().document.nodes.find(n => n.id === "ed-1")!).videoClips).toHaveLength(3);
    });
    fireEvent.click(screen.getByRole("button", { name: "重做" }));
    await waitFor(() => {
      expect(readEditorDraft(editor.store.getState().document.nodes.find(n => n.id === "ed-1")!).videoClips).toHaveLength(2);
    });
  });

  it("选中背景音乐片段时不展示「关联到镜头」并明确提示独立；全屏弹窗具备焦点捕获与关闭后焦点恢复", async () => {
    const doc = sampleEditorDoc();
    const { editor, wrap } = setupEditor(doc);

    render(wrap(
      <div>
        <button type="button" onClick={() => editor.openVideoEditor("ed-1")}>触发打开剪辑器</button>
        <VideoEditorModal />
      </div>,
    ));

    const trigger = screen.getByRole("button", { name: "触发打开剪辑器" });
    trigger.focus();
    expect(document.activeElement).toBe(trigger);

    fireEvent.click(trigger);
    const dialog = await screen.findByRole("dialog", { name: /第 1 集剪辑器/ });
    // 打开后焦点自动进入弹窗内部
    await waitFor(() => {
      expect(dialog.contains(document.activeElement)).toBe(true);
    });

    // 选中背景音乐片段 -> 不显示「关联到镜头」，显示说明
    fireEvent.click(screen.getByRole("button", { name: /音轨片段 雨夜钢琴/ }));
    expect(screen.queryByRole("button", { name: "关联到镜头" })).toBeNull();
    expect(screen.getByText(/背景音乐始终独立，不跟随镜头移动/)).toBeTruthy();

    // 按 Escape 关闭弹窗 -> 焦点恢复到原触发按钮
    fireEvent.keyDown(window, { key: "Escape" });
    await waitFor(() => {
      expect(screen.queryByRole("dialog", { name: /第 1 集剪辑器/ })).toBeNull();
      expect(document.activeElement).toBe(trigger);
    });
  });

  it("导入超大字幕文件或读取失败时给出安全提示且不崩溃", async () => {
    const doc = sampleEditorDoc();
    const { editor, wrap } = setupEditor(doc);
    editor.openVideoEditor("ed-1");
    render(wrap(<VideoEditorModal />));

    const fileInput = screen.getByLabelText("选择字幕文件") as HTMLInputElement;
    const huge = new File(["x"], "huge.srt", { type: "text/plain" });
    Object.defineProperty(huge, "size", { value: 6 * 1024 * 1024 });
    fireEvent.change(fileInput, { target: { files: [huge] } });
    await waitFor(() => {
      expect(screen.getByText(/字幕文件不能超过 5 MB/)).toBeTruthy();
    });

    const broken = new File(["x"], "broken.srt", { type: "text/plain" });
    Object.defineProperty(broken, "text", { value: () => Promise.reject(new Error("read failed")) });
    fireEvent.change(fileInput, { target: { files: [broken] } });
    await waitFor(() => {
      expect(screen.getByText(/读取字幕文件失败/)).toBeTruthy();
    });
  });
});

describe("VideoEditorPicker 双剪辑器定向选材", () => {
  it("从素材库选材经分享确认弹窗后仅放入并连接到发起剪辑器", async () => {
    const doc = sampleEditorDoc();
    const { editor, wrap, setStored } = setupEditor(doc);
    editor.openVideoEditorPicker("ed-2");

    const preparePayloads: Array<Record<string, unknown>> = [];
    mockRequest.mockImplementation(async (cfg: { url: string; method?: string; data?: Record<string, unknown> }) => {
      if (cfg.url === "/api/asset-library/saved") {
        return {
          total: 2,
          items: [
            { id: "lib-v1", version: 1, mediaType: "video", displayName: "库藏海浪", durationMs: 5000, hasThumbnail: false },
            { id: "lib-a1", version: 1, mediaType: "audio", displayName: "库藏配乐", durationMs: 7000, hasThumbnail: false },
          ],
        };
      }
      if (cfg.url === "/api/asset-library/placements/prepare") {
        preparePayloads.push(cfg.data ?? {});
        return {
          token: "tok-share-1",
          projectName: "雨夜重逢",
          path: "ep1.json",
          memberCount: 3,
          sharing: true,
          names: ["库藏海浪", "库藏配乐"],
          references: [],
          members: ["导演", "剪辑师", "编剧"],
        };
      }
      if (cfg.url === "/api/asset-library/placements") {
        const nextDoc: CanvasDocument = {
          ...structuredClone(editor.store.getState().document),
          nodes: [
            ...structuredClone(editor.store.getState().document.nodes),
            {
              id: "placed-v1",
              type: "videoNode",
              position: { x: 100, y: 400 },
              data: { label: "库藏海浪", outputs: { video: { dataType: "VIDEO", value: { url: "assets/p-v1.mp4", mimeType: "video/mp4", durationMs: 5000 } } } },
            },
            {
              id: "placed-a1",
              type: "audioNode",
              position: { x: 100, y: 550 },
              data: { label: "库藏配乐", outputs: { audio: { dataType: "AUDIO", value: { url: "assets/p-a1.mp3", mimeType: "audio/mpeg", durationMs: 7000 } } } },
            },
          ],
        };
        setStored(nextDoc, 2);
        return { projectId: 1, path: "ep1.json", revision: "2", nodeIds: ["placed-v1", "placed-a1"] };
      }
      return {};
    });

    render(wrap(<VideoEditorPicker />));
    fireEvent.click(screen.getByRole("button", { name: "我保存的" }));

    await waitFor(() => {
      expect(screen.getByRole("button", { name: "选择 库藏海浪" })).toBeTruthy();
    });
    fireEvent.click(screen.getByRole("button", { name: "选择 库藏海浪" }));
    fireEvent.click(screen.getByRole("button", { name: "选择 库藏配乐" }));
    fireEvent.click(screen.getByRole("button", { name: "添加并连接到剪辑器" }));

    // 必须经过分享确认弹窗，且 /placements/prepare 携带 editorId
    await waitFor(() => {
      expect(screen.getByRole("button", { name: "确认分享并添加" })).toBeTruthy();
    });
    expect(preparePayloads).toHaveLength(1);
    expect(preparePayloads[0].editorId).toBe("ed-2");
    expect(screen.getByText(/项目全体成员（当前 3 人）/)).toBeTruthy();
    fireEvent.click(screen.getByRole("button", { name: "确认分享并添加" }));

    await waitFor(() => {
      expect(editor.store.getState().videoEditorPickerId).toBeUndefined();
    });
    const finalDoc = editor.store.getState().document;
    // 仅自动连接到发起者 ed-2，ed-1 连线数量不变
    expect(finalDoc.edges.some(e => e.source === "placed-v1" && e.target === "ed-2")).toBe(true);
    expect(finalDoc.edges.some(e => e.source === "placed-a1" && e.target === "ed-2")).toBe(true);
    expect(finalDoc.edges.some(e => e.source === "placed-v1" && e.target === "ed-1")).toBe(false);
    expect(finalDoc.edges.filter(e => e.target === "ed-1")).toHaveLength(4);
    const ed2Draft = readEditorDraft(finalDoc.nodes.find(n => n.id === "ed-2")!, finalDoc);
    expect(ed2Draft.videoClips.map(c => c.sourceNodeId)).toEqual(["placed-v1"]);
    expect(ed2Draft.audioClips.map(c => c.sourceNodeId)).toEqual(["placed-a1"]);
  });
  it("有两个剪辑器时，从剪辑器 2 选取画布已有节点和素材库副本仅连向剪辑器 2，取消无副作用", async () => {
    const doc = sampleEditorDoc();
    const { editor, wrap } = setupEditor(doc);
    editor.openVideoEditorPicker("ed-2");

    render(wrap(<VideoEditorPicker />));

    expect(screen.getByRole("dialog", { name: /剪辑器选材/ })).toBeTruthy();
    expect(screen.getByText(/第 2 集剪辑器/)).toBeTruthy();

    // 在当前画布直接连接已有节点 vb 到 ed-2（不复制节点，不影响 ed-1）
    const nodesBefore = editor.store.getState().document.nodes.length;
    fireEvent.click(screen.getByRole("button", { name: /连接 镜头 B/ }));
    const afterConnect = editor.store.getState().document;
    expect(afterConnect.nodes).toHaveLength(nodesBefore);
    expect(afterConnect.edges.some(e => e.source === "vb" && e.target === "ed-2")).toBe(true);
    expect(afterConnect.edges.filter(e => e.target === "ed-1")).toHaveLength(4);

    // 验证纯函数 connectPlacedNodesToEditor 仅连向目标剪辑器 ed-2
    const withPlaced: CanvasDocument = {
      ...afterConnect,
      nodes: [
        ...afterConnect.nodes,
        {
          id: "placed-audio",
          type: "audioNode",
          position: { x: 100, y: 500 },
          data: {
            label: "库选配乐",
            outputs: { audio: { dataType: "AUDIO", value: { url: "assets/lib-bgm.mp3", mimeType: "audio/mpeg", durationMs: 6000 } } },
          },
        },
      ],
    };
    const wired = connectPlacedNodesToEditor(withPlaced, "ed-2", ["placed-audio"]);
    expect(wired.edges.some(e => e.source === "placed-audio" && e.target === "ed-2")).toBe(true);
    expect(wired.edges.some(e => e.source === "placed-audio" && e.target === "ed-1")).toBe(false);
    expect(readEditorDraft(wired.nodes.find(n => n.id === "ed-2")!, wired).audioClips.some(c => c.sourceNodeId === "placed-audio")).toBe(true);

    // 后端已原子建边时，connectPlacedNodesToEditor 不重复建边或改写文档
    const unchanged = connectPlacedNodesToEditor(wired, "ed-2", ["placed-audio"]);
    expect(unchanged).toBe(wired);
  });

  it("取消选材不创建副本也不增加连线", () => {
    const doc = sampleEditorDoc();
    const { editor, wrap } = setupEditor(doc);
    editor.openVideoEditorPicker("ed-2");

    render(wrap(<VideoEditorPicker />));
    fireEvent.click(screen.getByRole("button", { name: "取消" }));

    expect(editor.store.getState().videoEditorPickerId).toBeUndefined();
    expect(editor.store.getState().document.nodes).toHaveLength(doc.nodes.length);
    expect(editor.store.getState().document.edges).toHaveLength(doc.edges.length);
  });
});
