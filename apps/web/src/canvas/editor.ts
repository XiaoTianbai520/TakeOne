import { createContext, useContext } from "react";
import { createStore, useStore } from "zustand";
import { saveCanvasText } from "@/lib/canvasText";
import { errorText } from "../session";
import { readCanvasDocument, writeCanvasDocument, type CanvasDocument, type ProjectFiles } from "./files";

type State = {
  document: CanvasDocument;
  status: "saved" | "pending" | "saving" | "error" | "conflict";
  error: string;
  scriptId?: string;
  scriptFileId?: string;
  videoEditorId?: string;
  videoEditorPickerId?: string;
  selected?: Set<string>;
  view?: {
    select(ids: string[]): void;
    fit(ids: string[]): Promise<void>;
    arrange(): Promise<void>;
  };
  managerOpen?: boolean;
  locateId?: string;
  undoUntil?: number;
  redoUntil?: number;
  canUndo: boolean;
  canRedo: boolean;
};

// 每个实例绑定一次读取的项目、路径和版本。只排队不可变的文档，不将 React Flow 的展示状态写回文件。
export function createEditor(files: ProjectFiles, path: string, snapshot: { document: CanvasDocument; revision: string; fileId?: string }) {
  const store = createStore<State>(() => ({
    document: snapshot.document,
    status: "saved",
    error: "",
    canUndo: false,
    canRedo: false,
  }));
  let { revision, document: saved } = snapshot;
  let timer: ReturnType<typeof setTimeout> | undefined;
  let saving: Promise<boolean> | undefined;

  // 服务端从成功保存删除起保留媒体 30 分钟。客户端从编辑起算，预留一分钟提交窗口。
  const history: { document: CanvasDocument; until: number }[] = [];
  const redoHistory: { document: CanvasDocument; until: number }[] = [];
  function historyState() {
    const undoUntil = history.at(-1)?.until;
    const redoUntil = redoHistory.at(-1)?.until;
    const now = Date.now();
    return {
      undoUntil,
      redoUntil,
      canUndo: !!undoUntil && now < undoUntil,
      canRedo: !!redoUntil && now < redoUntil,
    };
  }
  function remember(document: CanvasDocument) {
    if (history.length >= 50) history.shift();
    history.push({ document, until: Date.now() + 29 * 60_000 });
    redoHistory.length = 0;
  }

  async function drain() {
    try {
      while (saved !== store.getState().document) {
        const current = store.getState().document;
        store.setState({ status: "saving", error: "" });
        revision = await writeCanvasDocument(files, path, current, revision, snapshot.fileId);
        saved = current;
      }
      store.setState({ status: "saved" });
      return true;
    } catch (error) {
      const conflict = files.isRevisionConflict(error);
      store.setState({
        status: conflict ? "conflict" : "error",
        error: conflict ? "画布版本冲突。其他成员已保存修改，你的编辑仍保留在此页面。" : "保存失败，" + errorText(error),
      });
      return false;
    } finally {
      saving = undefined;
    }
  }

  function flush() {
    clearTimeout(timer);
    if (saving) return saving;
    if (store.getState().status === "conflict") return Promise.resolve(false);
    if (saved === store.getState().document) return Promise.resolve(true);
    return saving = drain();
  }

  function edit(change: (current: CanvasDocument) => CanvasDocument, undoable = false) {
    const state = store.getState();
    const document = change(state.document);
    if (document === state.document) return;
    if (undoable) remember(state.document);
    else if (document.nodes !== state.document.nodes || document.edges !== state.document.edges) {
      history.length = 0;
      redoHistory.length = 0;
    }
    apply(document);
  }

  // 先落盘再记录撤销栈：发生 409 或非 409 失败时绝不污染撤销栈、不覆盖并发人工编辑、不残留未落库状态。
  async function commitUndoable(
    change: (current: CanvasDocument) => CanvasDocument,
  ): Promise<{ ok: true } | { ok: false; conflict: boolean; error: string }> {
    if (!await flush()) {
      const state = store.getState();
      return { ok: false, conflict: state.status === "conflict", error: state.error || "画布未保存，请先处理冲突" };
    }
    const beforeDoc = store.getState().document;
    const beforeStatus = store.getState().status;
    const nextDoc = change(beforeDoc);
    if (nextDoc === beforeDoc) return { ok: true };

    clearTimeout(timer);
    let result: { ok: true } | { ok: false; conflict: boolean; error: string } = { ok: false, conflict: false, error: "" };
    const work = (async () => {
      try {
        store.setState({ status: "saving", error: "" });
        const nextRevision = await writeCanvasDocument(files, path, nextDoc, revision, snapshot.fileId);
        revision = nextRevision;
        saved = nextDoc;
        if (store.getState().document === beforeDoc) {
          remember(beforeDoc);
          store.setState({ document: nextDoc, status: "saved", error: "", ...historyState() });
        } else {
          // 落盘期间发生了新的本地编辑：保留用户最新本地编辑并保持待保存状态。
          store.setState({ status: "pending", error: "", ...historyState() });
        }
        result = { ok: true };
        return true;
      } catch (error) {
        const conflict = files.isRevisionConflict(error);
        if (conflict) {
          store.setState({
            status: "conflict",
            error: "画布版本冲突。其他成员已保存修改，你的编辑仍保留在此页面。",
          });
        } else {
          store.setState({ status: beforeStatus, error: "" });
        }
        result = { ok: false, conflict, error: conflict ? "画布版本冲突，已保留本地人工修改，请重新读取最新草稿" : "保存失败，" + errorText(error) };
        return false;
      } finally {
        saving = undefined;
      }
    })();
    saving = work;
    await work;
    return result;
  }

  function apply(document: CanvasDocument) {
    store.setState({ document, ...historyState() });
    if (saving || store.getState().error) return;
    store.setState({ status: "pending" });
    clearTimeout(timer);
    timer = setTimeout(flush, 450);
  }

  function locate(nodeId: string) {
    if (!store.getState().document.nodes.some(node => node.id === nodeId)) throw new Error("节点已不存在，请重新查找");
    store.setState({ locateId: nodeId });
  }

  function openScript(nodeId: string, fileId?: string) {
    if (!store.getState().scriptId) store.setState({ scriptId: nodeId, scriptFileId: fileId });
  }

  function openVideoEditor(nodeId: string) {
    if (!store.getState().document.nodes.some(node => node.id === nodeId && node.type === "videoEditorNode")) {
      throw new Error("原剪辑器已不存在，请重新查找");
    }
    store.setState({ videoEditorId: nodeId });
  }

  function closeVideoEditor() {
    store.setState({ videoEditorId: undefined });
  }

  function openVideoEditorPicker(nodeId: string) {
    if (store.getState().document.nodes.some(node => node.id === nodeId && node.type === "videoEditorNode")) {
      store.setState({ videoEditorPickerId: nodeId });
    }
  }

  function closeVideoEditorPicker() {
    store.setState({ videoEditorPickerId: undefined });
  }

  function undo() {
    const item = history.pop();
    if (!item || Date.now() >= item.until) {
      history.length = 0;
      store.setState(historyState());
      return;
    }
    if (redoHistory.length >= 50) redoHistory.shift();
    redoHistory.push({ document: store.getState().document, until: Date.now() + 29 * 60_000 });
    apply({ ...item.document, viewport: store.getState().document.viewport });
    return flush();
  }

  function redo() {
    const item = redoHistory.pop();
    if (!item || Date.now() >= item.until) {
      redoHistory.length = 0;
      store.setState(historyState());
      return;
    }
    if (history.length >= 50) history.shift();
    history.push({ document: store.getState().document, until: Date.now() + 29 * 60_000 });
    apply({ ...item.document, viewport: store.getState().document.viewport });
    return flush();
  }

  async function acceptPlacement(expected: string, committed: string, arrange?: (doc: CanvasDocument) => CanvasDocument) {
    const next = await readCanvasDocument(files, path);
    if (next.fileId !== snapshot.fileId) throw new Error("画布文件已被替换，请重新打开");
    if (revision !== expected || saved !== store.getState().document || saving) {
      if (revision === next.revision && saved === store.getState().document) return;
      throw new Error("已添加到画布。页面另有修改，请先处理版本冲突");
    }
    if (next.revision === committed) remember(saved);
    else {
      history.length = 0;
      redoHistory.length = 0;
    }
    saved = next.document;
    revision = next.revision;
    store.setState({ document: saved, status: "saved", error: "", ...historyState() });
    // 只在本次确认的版本上接线、定位。与放入共用一个撤销点。
    if (arrange && revision === committed) {
      const changed = arrange(saved);
      if (changed !== saved) apply(changed);
    }
  }

  async function refreshIfSaved() {
    if (saving || saved !== store.getState().document) return;
    const expected = revision;
    try {
      const next = await readCanvasDocument(files, path);
      if (next.fileId !== snapshot.fileId || revision !== expected || saved !== store.getState().document || saving || next.revision === expected) return;
      history.length = 0;
      redoHistory.length = 0;
      revision = next.revision;
      saved = next.document;
      store.setState({ document: saved, status: "saved", error: "", ...historyState() });
    } catch {
      // 任务与当前页面独立；网络恢复前保留原画布与原版本。
    }
  }

  async function createScript(nodeId: string, text: string, signal: AbortSignal) {
    if (!await flush()) throw new Error(store.getState().error);
    const expected = identity();
    const result = await saveCanvasText({ canvas: expected, nodeId, text }, signal);
    // 正文和引用已经一起提交。不能用旧撤销点单独移除引用。
    await refreshIfSaved();
    if (revision !== result.canvas.revision) throw new Error("正文已保存，画布另有修改，请重新打开");
    return result;
  }

  function identity() {
    if (!snapshot.fileId) throw new Error("画布身份已失效，请重新打开");
    return { projectId: files.projectId, path, fileId: snapshot.fileId, revision } as const;
  }

  return { createScript, identity, fileId: snapshot.fileId, key: path + ":" + snapshot.revision, files, path, store, flush, edit, commitUndoable, locate, openScript,
    openVideoEditor, closeVideoEditor, openVideoEditorPicker, closeVideoEditorPicker, undo, redo, refreshIfSaved,
    revision: () => revision, acceptPlacement };
}

export type CanvasEditor = ReturnType<typeof createEditor>;
export const EditorContext = createContext<CanvasEditor | null>(null);

export function useEditor() {
  const editor = useContext(EditorContext);
  if (!editor) throw new Error("请先打开画布");
  return editor;
}

export function useCanvas<T>(select: (state: State) => T) {
  return useStore(useEditor().store, select);
}
