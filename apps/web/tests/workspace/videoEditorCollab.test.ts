import { describe, expect, it, vi } from "vitest";
import { createEditor } from "@/canvas/editor";
import type { CanvasDocument, CanvasNode, ProjectFiles } from "@/canvas/files";
import { disconnect } from "@/canvas/mentions";
import { removeAsset } from "@/canvas/assetActions";
import { readEditorDraft, trimVideoClip, writeEditorDraft } from "@/canvas/videoEditorDraft";
import { scriptCall } from "@/assistant/script";

vi.mock("plyr", () => ({ default: class {} }));

function makeFiles(initialRevision = "1", opts?: { failWriteConflict?: boolean; failWriteError?: string; statRevision?: string }) {
  let rev = Number(initialRevision);
  let failConflict = opts?.failWriteConflict ?? false;
  let failError = opts?.failWriteError;
  const files = {
    projectId: 7,
    isRevisionConflict: (error: unknown) => error instanceof Error && error.message.includes("FILE_VERSION_CONFLICT"),
    async stat() {
      return { id: "file-canvas-1", revision: opts?.statRevision ?? String(rev), sha256: opts?.statRevision ?? String(rev) };
    },
    async writeJsonSnapshot(_path: string, _data: unknown, expectedRevision?: string) {
      if (failConflict) {
        throw new Error("409 FILE_VERSION_CONFLICT");
      }
      if (failError) {
        throw new Error(failError);
      }
      if (expectedRevision && expectedRevision !== String(rev)) {
        throw new Error("409 FILE_VERSION_CONFLICT");
      }
      rev += 1;
      return String(rev);
    },
  } as unknown as ProjectFiles;
  return {
    files,
    currentRev: () => String(rev),
    setFailConflict(next: boolean) { failConflict = next; },
    setFailError(next?: string) { failError = next; },
  };
}

function multiEditorDoc(): CanvasDocument {
  const v1: CanvasNode = {
    id: "v1",
    type: "videoGenerationNode",
    position: { x: 0, y: 0 },
    data: {
      label: "海边镜头",
      outputs: { video: { dataType: "VIDEO", value: { url: "assets/sea-v1.mp4", mimeType: "video/mp4", durationMs: 10000 } } },
    },
  };
  const v1Copy: CanvasNode = {
    id: "v1-copy",
    type: "videoNode",
    position: { x: 0, y: 180 },
    data: {
      label: "海边镜头（独立副本）",
      outputs: { video: { dataType: "VIDEO", value: { url: "assets/sea-copy.mp4", mimeType: "video/mp4", durationMs: 10000 } } },
    },
  };
  const exported: CanvasNode = {
    id: "exported-1",
    type: "videoNode",
    position: { x: 900, y: 0 },
    data: {
      label: "第 1 集 · 成片 v1",
      origin: "composed",
      composedFromEditorId: "ed-1",
      outputs: { video: { dataType: "VIDEO", value: { url: "assets/out/ep1.mp4", mimeType: "video/mp4", durationMs: 10000 } } },
    },
  };
  const ed1: CanvasNode = {
    id: "ed-1",
    type: "videoEditorNode",
    position: { x: 420, y: 0 },
    data: {
      label: "剪辑器 1",
      draftInitialized: true,
      videoClips: [
        {
          id: "intro",
          sourceNodeId: "v1",
          sourceName: "片头",
          adoptedVersion: 1,
          adoptedOutputUrl: "assets/sea-v1.mp4",
          trimStartSec: 0,
          trimEndSec: 3,
          sourceDurationSec: 10,
          volume: 90,
          muted: false,
        },
        {
          id: "outro",
          sourceNodeId: "v1",
          sourceName: "片尾",
          adoptedVersion: 1,
          adoptedOutputUrl: "assets/sea-v1.mp4",
          trimStartSec: 6,
          trimEndSec: 10,
          sourceDurationSec: 10,
          volume: 80,
          muted: false,
        },
      ],
      audioClips: [
        {
          id: "bgm-1",
          trackId: "bgm",
          name: "背景音乐",
          url: "assets/bgm.mp3",
          offsetFromLinkedSec: 0,
          startTimeSec: 0,
          durationSec: 10,
          volume: 70,
          fadeInSec: 0.5,
          fadeOutSec: 0.5,
          muted: false,
        },
      ],
      subtitles: [
        {
          id: "sub-1",
          text: "初始字幕",
          linkedClipId: "intro",
          offsetFromLinkedSec: 0.5,
          startTimeSec: 0.5,
          durationSec: 2,
        },
      ],
    },
  };
  const ed2: CanvasNode = {
    id: "ed-2",
    type: "videoEditorNode",
    position: { x: 420, y: 320 },
    data: {
      label: "剪辑器 2",
      draftInitialized: true,
      videoClips: [
        {
          id: "ed2-clip",
          sourceNodeId: "v1",
          sourceName: "海边镜头",
          adoptedVersion: 1,
          adoptedOutputUrl: "assets/sea-v1.mp4",
          trimStartSec: 1,
          trimEndSec: 5,
          sourceDurationSec: 10,
          volume: 100,
          muted: false,
        },
        {
          id: "ed2-copy-clip",
          sourceNodeId: "v1-copy",
          sourceName: "独立副本片段",
          adoptedVersion: 1,
          adoptedOutputUrl: "assets/sea-copy.mp4",
          trimStartSec: 0,
          trimEndSec: 4,
          sourceDurationSec: 10,
          volume: 100,
          muted: false,
        },
      ],
      audioClips: [],
      subtitles: [],
    },
  };

  return {
    toonflowCanvas: true,
    viewport: { x: 10, y: 20, zoom: 1 },
    nodes: [v1, v1Copy, exported, ed1, ed2],
    edges: [
      { id: "e-v1-ed1", source: "v1", target: "ed-1", sourceHandle: "video", targetHandle: "in" },
      { id: "e-v1-ed2", source: "v1", target: "ed-2", sourceHandle: "video", targetHandle: "in" },
      { id: "e-copy-ed2", source: "v1-copy", target: "ed-2", sourceHandle: "video", targetHandle: "in" },
    ],
  };
}

describe("画布断线、删源节点与撤销/重做精确还原", () => {
  it("断开输入线仅移除该剪辑器内的全部对应片段，撤销恢复版本/位置/裁剪区间，重做再次移除", async () => {
    const { files } = makeFiles();
    const editor = createEditor(files, "ep1.json", {
      document: multiEditorDoc(),
      revision: "1",
      fileId: "file-canvas-1",
    });

    editor.edit(doc => disconnect(doc, "e-v1-ed1"), true);
    expect(editor.store.getState().canUndo).toBe(true);
    expect(editor.store.getState().canRedo).toBe(false);

    let doc = editor.store.getState().document;
    // 源节点仍存在，剪辑器 1 的片头片尾均已移除，剪辑器 2 不受影响
    expect(doc.nodes.some(n => n.id === "v1")).toBe(true);
    expect(readEditorDraft(doc.nodes.find(n => n.id === "ed-1")!, doc).videoClips).toHaveLength(0);
    expect(readEditorDraft(doc.nodes.find(n => n.id === "ed-2")!, doc).videoClips).toHaveLength(2);
    expect(doc.edges.some(e => e.id === "e-v1-ed1")).toBe(false);

    // 撤销恢复连线、片头(0..3s, v1)与片尾(6..10s, v1)
    await editor.undo();
    expect(editor.store.getState().canRedo).toBe(true);
    doc = editor.store.getState().document;
    expect(doc.edges.some(e => e.id === "e-v1-ed1")).toBe(true);
    const restored = readEditorDraft(doc.nodes.find(n => n.id === "ed-1")!, doc);
    expect(restored.videoClips.map(c => [c.id, c.adoptedVersion, c.trimStartSec, c.trimEndSec])).toEqual([
      ["intro", 1, 0, 3],
      ["outro", 1, 6, 10],
    ]);

    // 重做再次移除
    await editor.redo();
    doc = editor.store.getState().document;
    expect(doc.edges.some(e => e.id === "e-v1-ed1")).toBe(false);
    expect(readEditorDraft(doc.nodes.find(n => n.id === "ed-1")!, doc).videoClips).toHaveLength(0);
  });

  it("删除来源节点同步移除所有相连剪辑器里的片段，保留独立副本和已导出成片，撤销与重做均完整还原", async () => {
    const { files } = makeFiles();
    const editor = createEditor(files, "ep1.json", {
      document: multiEditorDoc(),
      revision: "1",
      fileId: "file-canvas-1",
    });

    editor.edit(doc => removeAsset(doc, "v1"), true);
    let doc = editor.store.getState().document;
    expect(doc.nodes.some(n => n.id === "v1")).toBe(false);
    expect(doc.nodes.some(n => n.id === "v1-copy")).toBe(true);
    expect(doc.nodes.some(n => n.id === "exported-1")).toBe(true);
    // 两个剪辑器来自 v1 的片段均移除，剪辑器 2 的独立副本片段保留
    expect(readEditorDraft(doc.nodes.find(n => n.id === "ed-1")!, doc).videoClips).toHaveLength(0);
    expect(readEditorDraft(doc.nodes.find(n => n.id === "ed-2")!, doc).videoClips.map(c => c.id)).toEqual(["ed2-copy-clip"]);

    // 撤销恢复 v1 节点、全部连线以及两个剪辑器的精确裁剪区间与版本
    await editor.undo();
    doc = editor.store.getState().document;
    expect(doc.nodes.some(n => n.id === "v1")).toBe(true);
    expect(doc.edges.filter(e => e.source === "v1")).toHaveLength(2);
    expect(readEditorDraft(doc.nodes.find(n => n.id === "ed-1")!, doc).videoClips.map(c => [c.id, c.trimStartSec, c.trimEndSec])).toEqual([
      ["intro", 0, 3],
      ["outro", 6, 10],
    ]);
    expect(readEditorDraft(doc.nodes.find(n => n.id === "ed-2")!, doc).videoClips.map(c => [c.id, c.trimStartSec, c.trimEndSec])).toEqual([
      ["ed2-clip", 1, 5],
      ["ed2-copy-clip", 0, 4],
    ]);

    // 重做再次删除
    await editor.redo();
    doc = editor.store.getState().document;
    expect(doc.nodes.some(n => n.id === "v1")).toBe(false);
    expect(readEditorDraft(doc.nodes.find(n => n.id === "ed-1")!, doc).videoClips).toHaveLength(0);
  });
});

describe("助手时间轴协作：整批一次撤销与 409 版本冲突保留人工编辑", () => {
  it("助手批量调音和改字幕仅占一个撤销步，一次撤销还原助手改动并保留此前人工裁剪", async () => {
    const { files } = makeFiles();
    const editor = createEditor(files, "ep1.json", {
      document: multiEditorDoc(),
      revision: "1",
      fileId: "file-canvas-1",
    });
    const controller = new AbortController();

    // 1. 人工先将片头裁剪为 0..2s
    editor.edit(doc => {
      const ed = doc.nodes.find(n => n.id === "ed-1")!;
      const draft = trimVideoClip(readEditorDraft(ed, doc), "intro", 0, 2);
      return writeEditorDraft(doc, "ed-1", draft);
    }, true);
    await editor.flush();

    // 2. 助手读取当前草稿
    const snapshot = await scriptCall(editor, {
      name: "getVideoEditorDraft",
      args: { editorId: "ed-1" },
    }, controller.signal) as { revision: string; draft: { videoClips: Array<{ trimEndSec: number }> } };
    expect(snapshot.draft.videoClips[0].trimEndSec).toBe(2);

    // 3. 助手提交批量调音 + 改字幕
    await scriptCall(editor, {
      name: "updateVideoEditorDraft",
      args: {
        editorId: "ed-1",
        expectedRevision: snapshot.revision,
        audioUpdates: [{ id: "bgm-1", volume: 30, fadeInSec: 1.5, fadeOutSec: 2.0 }],
        subtitleUpdates: [{ id: "sub-1", text: "助手润色后的字幕" }],
      },
    }, controller.signal);

    let afterAssistant = readEditorDraft(editor.store.getState().document.nodes.find(n => n.id === "ed-1")!);
    expect(afterAssistant.videoClips[0].trimEndSec).toBe(2);
    expect(afterAssistant.audioClips[0].volume).toBe(30);
    expect(afterAssistant.audioClips[0].fadeInSec).toBe(1.5);
    expect(afterAssistant.subtitles[0].text).toBe("助手润色后的字幕");

    // 4. 一次撤销：助手批量调音与改字幕整体还原，但人工裁剪的 0..2s 保持不变！
    await editor.undo();
    const afterOneUndo = readEditorDraft(editor.store.getState().document.nodes.find(n => n.id === "ed-1")!);
    expect(afterOneUndo.videoClips[0].trimEndSec).toBe(2);
    expect(afterOneUndo.audioClips[0].volume).toBe(70);
    expect(afterOneUndo.audioClips[0].fadeInSec).toBe(0.5);
    expect(afterOneUndo.subtitles[0].text).toBe("初始字幕");

    // 5. 重做恢复助手整批改动
    await editor.redo();
    const afterRedo = readEditorDraft(editor.store.getState().document.nodes.find(n => n.id === "ed-1")!);
    expect(afterRedo.audioClips[0].volume).toBe(30);
    expect(afterRedo.subtitles[0].text).toBe("助手润色后的字幕");
  });

  it("遇到过期的 expectedRevision 或 409 FILE_VERSION_CONFLICT 时保留人工本地修改且不覆盖", async () => {
    const { files } = makeFiles("1");
    const editor = createEditor(files, "ep1.json", {
      document: multiEditorDoc(),
      revision: "1",
      fileId: "file-canvas-1",
    });
    const controller = new AbortController();

    // 人工先修改片头为 0..2.5s 并保存（版本变为 2）
    editor.edit(doc => {
      const ed = doc.nodes.find(n => n.id === "ed-1")!;
      const draft = trimVideoClip(readEditorDraft(ed, doc), "intro", 0, 2.5);
      return writeEditorDraft(doc, "ed-1", draft);
    }, true);
    await editor.flush();
    expect(editor.revision()).toBe("2");

    // 助手仍基于旧版本 "1" 试图写入 -> 应报冲突且绝不覆盖人工修改
    await expect(scriptCall(editor, {
      name: "updateVideoEditorDraft",
      args: {
        editorId: "ed-1",
        expectedRevision: "1",
        subtitleUpdates: [{ id: "sub-1", text: "不应覆盖的旧版助手修改" }],
      },
    }, controller.signal)).rejects.toThrow(/冲突|版本/);

    const preserved = readEditorDraft(editor.store.getState().document.nodes.find(n => n.id === "ed-1")!);
    expect(preserved.videoClips[0].trimEndSec).toBe(2.5);
    expect(preserved.subtitles[0].text).toBe("初始字幕");
  });

  it("助手写入落盘时触发服务端 409 FILE_VERSION_CONFLICT，保留本地人工修改、不污染撤销栈且标记冲突状态", async () => {
    const { files, setFailConflict } = makeFiles("1");
    const editor = createEditor(files, "ep1.json", {
      document: multiEditorDoc(),
      revision: "1",
      fileId: "file-canvas-1",
    });
    const controller = new AbortController();

    // 1. 先执行一次人工裁剪并落盘（产生 1 条有效撤销记录）
    editor.edit(doc => {
      const ed = doc.nodes.find(n => n.id === "ed-1")!;
      const draft = trimVideoClip(readEditorDraft(ed, doc), "intro", 0, 2.2);
      return writeEditorDraft(doc, "ed-1", draft);
    }, true);
    await editor.flush();

    // 2. 助手写入时触发服务端 409 冲突
    setFailConflict(true);
    await expect(scriptCall(editor, {
      name: "updateVideoEditorDraft",
      args: {
        editorId: "ed-1",
        expectedRevision: editor.revision(),
        subtitleUpdates: [{ id: "sub-1", text: "并发冲突写入" }],
      },
    }, controller.signal)).rejects.toThrow(/冲突/);

    expect(editor.store.getState().status).toBe("conflict");
    const preserved = readEditorDraft(editor.store.getState().document.nodes.find(n => n.id === "ed-1")!);
    expect(preserved.videoClips[0].trimEndSec).toBe(2.2);
    expect(preserved.subtitles[0].text).toBe("初始字幕");

    // 3. 验证撤销栈未被重复项污染：一次 undo 直接回到人工裁剪前的 3.0s
    setFailConflict(false);
    editor.store.setState({ status: "saved", error: "" });
    await editor.undo();
    const afterUndo = readEditorDraft(editor.store.getState().document.nodes.find(n => n.id === "ed-1")!);
    expect(afterUndo.videoClips[0].trimEndSec).toBe(3);
  });

  it.each(["成功", "暂时失败", "持续失败", "冲突"])("助手写入%s时人工移动必须实际保存或保持离开保护", async outcome => {
    const { files } = makeFiles();
    const original = multiEditorDoc();
    const started = Promise.withResolvers<void>();
    const release = Promise.withResolvers<void>();
    let stored = original;
    const versions: string[] = [];
    files.writeJsonSnapshot = async (_path, data, revision) => {
      versions.push(String(revision));
      if (versions.length === 1) {
        started.resolve();
        await release.promise;
        if (outcome === "冲突") throw Error("409 FILE_VERSION_CONFLICT");
        if (outcome !== "成功") throw Error("503");
      }
      if (outcome === "持续失败") throw Error("503");
      stored = data as CanvasDocument;
      return String(Number(revision) + 1);
    };
    const editor = createEditor(files, "ep1.json", { document: original, revision: "1", fileId: "file-canvas-1" });
    const writing = editor.commitUndoable(doc => ({
      ...doc, nodes: doc.nodes.map(n => n.id === "ed-1" ? { ...n, data: { ...n.data, label: "助手修改" } } : n),
    }));
    await started.promise;
    editor.edit(doc => ({
      ...doc, nodes: doc.nodes.map(n => n.id === "ed-1" ? { ...n, position: { x: 80, y: 90 } } : n),
    }), Symbol());
    const leaving = editor.flush();
    release.resolve();
    expect((await writing).ok).toBe(outcome === "成功");
    const saved = outcome === "成功" || outcome === "暂时失败";
    expect(await leaving).toBe(saved);
    const state = editor.store.getState();
    expect(state.document.nodes.find(n => n.id === "ed-1")?.position.x).toBe(80);
    expect(state.status).toBe(saved ? "saved" : outcome === "冲突" ? "conflict" : "error");
    expect(versions).toEqual(outcome === "冲突" ? ["1"] : ["1", outcome === "成功" ? "2" : "1"]);
    if (saved) {
      expect(stored).toEqual(state.document);
      expect(stored.nodes.find(n => n.id === "ed-1")?.data?.label).toBe(outcome === "成功" ? "助手修改" : "剪辑器 1");
    }
  });

  it.each(["检查版本时修改", "写入时修改", "写入时删除"])("同一剪辑器人工%s，助手不能回报已应用", async phase => {
    const { files } = makeFiles();
    const editor = createEditor(files, "ep1.json", { document: multiEditorDoc(), revision: "1", fileId: "file-canvas-1" });
    function manualEdit() {
      editor.edit(doc => {
        if (phase === "写入时删除") return removeAsset(doc, "ed-1");
        const draft = readEditorDraft(doc.nodes.find(n => n.id === "ed-1")!);
        return writeEditorDraft(doc, "ed-1", { ...draft, subtitles: draft.subtitles.map(s => ({ ...s, text: "人工字幕" })) });
      }, true);
    }
    const stat = files.stat;
    files.stat = async (...args) => {
      if (phase === "检查版本时修改") manualEdit();
      return stat(...args);
    };
    const write = files.writeJsonSnapshot;
    files.writeJsonSnapshot = async (...args) => {
      const result = await write(...args);
      if (phase !== "检查版本时修改" && args[2] === "1") manualEdit();
      return result;
    };
    await expect(scriptCall(editor, {
      name: "updateVideoEditorDraft",
      args: { editorId: "ed-1", expectedRevision: "1", subtitleUpdates: [{ id: "sub-1", text: "助手字幕" }] },
    }, new AbortController().signal)).rejects.toThrow(/冲突/);
    expect(editor.store.getState().status).toBe("saved");
    const current = editor.store.getState().document.nodes.find(n => n.id === "ed-1");
    if (phase === "写入时删除") expect(current).toBeUndefined();
    else expect(readEditorDraft(current!).subtitles[0].text).toBe("人工字幕");
  });

  it("助手写入遇到非 409 保存错误时干净回滚，不残留未落库草稿也不污染撤销栈", async () => {
    const { files } = makeFiles("1", { failWriteError: "500 Internal Server Error" });
    const editor = createEditor(files, "ep1.json", {
      document: multiEditorDoc(),
      revision: "1",
      fileId: "file-canvas-1",
    });
    const controller = new AbortController();

    await expect(scriptCall(editor, {
      name: "updateVideoEditorDraft",
      args: {
        editorId: "ed-1",
        expectedRevision: "1",
        subtitleUpdates: [{ id: "sub-1", text: "未落库幽灵字幕" }],
      },
    }, controller.signal)).rejects.toThrow(/500|保存/);

    const current = readEditorDraft(editor.store.getState().document.nodes.find(n => n.id === "ed-1")!);
    expect(current.subtitles[0].text).toBe("初始字幕");
    expect(editor.store.getState().canUndo).toBe(false);
  });
});
