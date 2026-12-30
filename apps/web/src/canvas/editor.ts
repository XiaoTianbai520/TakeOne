import { hashKey } from "@tanstack/react-query";
import { createContext, useContext } from "react";
import { createStore, useStore } from "zustand";
import type { TextDraft } from "../markdown/draft";
import { saveCanvasText, type CanvasTextRef } from "@/lib/canvasText";
import { errorText } from "../session";
import { getNodeOutputMedia } from "./connections";
import { rewriteReferences } from "./mentions";
import { label, nextAssetName, nodeLabels } from "./nodeTypes";
import { readCanvasDocument, writeCanvasDocument, type CanvasDocument, type ProjectFiles } from "./files";

type State = {
  document: CanvasDocument;
  status: "saved" | "pending" | "saving" | "error" | "conflict";
  error: string;
  textDraft?: TextDraft;
  scriptId?: string;
  scriptFileId?: string;
  writingSelection?: CanvasTextRef;
  selected?: Set<string>;
  view?: {
    reportError?(message:string): void;
    measure?(id: string): { width?: number; height?: number } | undefined;
    select(ids: string[]): void;
    restoreViewport?(viewport: CanvasDocument["viewport"]): void;
    fit(ids: string[]): Promise<void>;
    arrange(): Promise<void>;
  };
  managerOpen?: boolean;
  placed?: string[];
  locateId?: string;
  revealId?: string;
  undoUntil?: number;
  redoUntil?: number;
  canUndo: boolean;
  canRedo: boolean;
};

// 助手批量编辑在写入期间若发生拖动或视角变化，沿用最新位置。
// 同一节点的内容已被人工改写或移除时优先保留人工结果。
function mergeCommittedData(before: CanvasDocument, committed: CanvasDocument, latest: CanvasDocument) {
  const previous = new Map(before.nodes.map(node => [node.id, node.data]));
  const changed = new Map(committed.nodes.filter(node => node.data !== previous.get(node.id)).map(node => [node.id, node.data]));
  let applied = false;
  const nodes = latest.nodes.map(node => {
    if (!changed.has(node.id) || node.data !== previous.get(node.id)) return node;
    applied = true;
    return { ...node, data: changed.get(node.id) };
  });
  const current = new Map(nodes.map(node => [node.id,node]));
  const added = committed.nodes.filter(node => !previous.has(node.id) && !current.has(node.id));
  if (!added.length) return applied ? { ...latest, nodes } : latest;
  const targets = new Set(added.map(node => node.id));
  const incoming = committed.edges.filter(edge => targets.has(edge.target));
  for (const node of added) {
    const name = label(node);
    const base = nodeLabels[node.type as keyof typeof nodeLabels] ?? name;
    const next = nodes.some(item => label(item) === name) ? nextAssetName(nodes,base) : name;
    const appended = next === name ? node : { ...node,data:{...node.data,label:next} };
    nodes.push(appended);
    current.set(node.id,appended);
    previous.set(node.id,node.data);
  }
  let merged = { ...latest, nodes, edges:[...latest.edges,...incoming] };
  // 只重建新节点的引用。写入期间删除或改名的上游按人工操作处理。
  for (const edge of incoming) {
    const source = current.get(edge.source);
    if (source && previous.get(source.id)?.label === source.data?.label) continue;
    merged = rewriteReferences(merged, edge.source, source && label(source), edge.target);
  }
  return merged;
}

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
  type HistoryEntry = { document: CanvasDocument; until: number; restoreView?: boolean };
  const history: HistoryEntry[] = [];
  const redoHistory: HistoryEntry[] = [];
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
  function remember(document: CanvasDocument, restoreView = false) {
    if (history.length >= 50) history.shift();
    history.push({ document, restoreView, until: Date.now() + 29 * 60_000 });
    redoHistory.length = 0;
  }

  // 只有同一个已保存的节点、输出和标记才能继续接收结果。撤销不能复活已失效的标记。
  function restore(document: CanvasDocument) {
    const current = new Map(saved.nodes.map(node => [node.id,node]));
    let changed = false;
    const nodes = document.nodes.map(node => {
      if (!node.data?.generation) return node;
      const prior = current.get(node.id);
      if (prior?.type === node.type &&
          hashKey([prior?.data?.generation,prior?.data?.outputs]) === hashKey([node.data.generation,node.data.outputs])) return node;
      changed = true;
      const data = { ...node.data };
      delete data.generation;
      return { ...node, data };
    });
    return changed ? { ...document, nodes } : document;
  }

  async function drain() {
    try {
      while (saved !== store.getState().document) {
        const current = store.getState().document;
        store.setState({ status: "saving", error: "" });
        revision = await writeCanvasDocument(files, path, current, revision, snapshot.fileId);
        saved = current;
        // 删除的写回尚未返回时，用户也可能已经撤销。
        const latest = store.getState().document;
        if (latest !== saved) {
          const restored = restore(latest);
          if (restored !== latest) store.setState({ document:restored });
        }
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

  let lastGesture: symbol | undefined;
  function edit(change: (current: CanvasDocument) => CanvasDocument, undoable: boolean | symbol = false) {
    const state = store.getState();
    const document = change(state.document);
    if (document === state.document) return;
    if (undoable) {
      // 一次指针拖动只保留起点。
      if (undoable !== lastGesture) remember(state.document);
      lastGesture = typeof undoable === "symbol" ? undoable : undefined;
    }
    else if (document.nodes !== state.document.nodes || document.edges !== state.document.edges) {
      lastGesture = undefined;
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
    const nextDoc = change(beforeDoc);
    if (nextDoc === beforeDoc) return { ok: true };

    clearTimeout(timer);
    let failure: { ok: false; conflict: boolean; error: string } | undefined;
    const work = (async () => {
      store.setState({ status: "saving", error: "" });
      try {
        revision = await writeCanvasDocument(files, path, nextDoc, revision, snapshot.fileId);
        saved = nextDoc;
      } catch (error) {
        const conflict = files.isRevisionConflict(error);
        failure = { ok: false, conflict, error: conflict ? "画布版本冲突，已保留本地人工修改，请重新读取最新草稿" : "保存失败，" + errorText(error) };
        if (conflict) {
          store.setState({ status: "conflict", error: "画布版本冲突。其他成员已保存修改，你的编辑仍保留在此页面。" });
          saving = undefined;
          return false;
        }
        // 助手变更未发布到本地。仅续写此期间的人工修改，沿用原版本校验。
        return drain();
      }
      const latest = store.getState().document;
      const merged = latest === beforeDoc ? nextDoc : mergeCommittedData(beforeDoc, nextDoc, latest);
      if (merged !== latest) {
        remember(latest);
        lastGesture = undefined;
        store.setState({ document: merged, ...historyState() });
      }
      // flush 的等待者必须等到最新人工修改也已落盘，不能提前放行导航。
      return drain();
    })();
    saving = work;
    const complete = await work;
    if (failure) return failure;
    if (!complete) {
      const state = store.getState();
      return { ok: false, conflict: state.status === "conflict", error: state.error };
    }
    return { ok: true };
  }

  function apply(document: CanvasDocument) {
    store.setState({ document, ...historyState() });
    if (saving || store.getState().error) return;
    store.setState({ status: "pending" });
    clearTimeout(timer);
    timer = setTimeout(flush, 450);
  }

  function reveal(nodeId: string) {
    store.getState().view?.select([nodeId]);
    store.setState({ revealId: nodeId });
  }

  function locate(nodeId: string) {
    if (!store.getState().document.nodes.some(node => node.id === nodeId)) throw new Error("节点已不存在，请重新查找");
    store.setState({ locateId: nodeId });
  }

  // 首页只会新增独立媒体。仅当回执与刚打开的版本完全匹配时，恢复这一次操作的撤销点。
  function receivePlacement(ids: string[]) {
    const added = new Set(ids);
    if (!ids.length || added.size !== ids.length || saved.edges.some(e => added.has(e.source) || added.has(e.target))) return;
    const nodes = saved.nodes.filter(node => !added.has(node.id));
    if (nodes.length + ids.length !== saved.nodes.length) return;
    remember({ ...saved, nodes }, true);
    store.setState({ ...historyState(), placed: ids });
  }

  function openScript(nodeId: string, fileId?: string) {
    if (!store.getState().scriptId) store.setState({ scriptId: nodeId, scriptFileId: fileId });
  }

  function restoreEntry(item: HistoryEntry, destination: HistoryEntry[]) {
    if (destination.length >= 50) destination.shift();
    const { document, view } = store.getState();
    destination.push({ document, until: Date.now() + 29 * 60_000, restoreView: item.restoreView });
    const viewport = item.restoreView ? item.document.viewport : document.viewport;
    apply({ ...restore(item.document), viewport });
    if (item.restoreView) view?.restoreViewport?.(viewport);
    return flush();
  }

  function undo() {
    lastGesture = undefined;
    const item = history.pop();
    if (!item || Date.now() >= item.until) {
      history.length = 0;
      store.setState(historyState());
      return;
    }
    return restoreEntry(item, redoHistory);
  }

  function redo() {
    lastGesture = undefined;
    const item = redoHistory.pop();
    if (!item || Date.now() >= item.until) {
      redoHistory.length = 0;
      store.setState(historyState());
      return;
    }
    return restoreEntry(item, history);
  }

  async function acceptPlacement(expected: string, committed: string, arrange?: (doc: CanvasDocument) => CanvasDocument) {
    const next = await readCanvasDocument(files, path);
    if (next.fileId !== snapshot.fileId) throw new Error("画布文件已被替换，请重新打开");
    if (revision !== expected || saved !== store.getState().document || saving) {
      if (revision === next.revision && saved === store.getState().document) return;
      throw new Error("已添加到画布。页面另有修改，请先处理版本冲突");
    }
    if (next.revision === committed) remember(saved, next.document.nodes.length > saved.nodes.length);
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

  // 交付与输入可能交错。仅当服务端差异完全等于本次已核实的作品替换时，
  // 才能把等待自动保存的输入合并到新版本。其他差异继续走正常的版本冲突。
  async function refreshGeneration(id: string, marker: {owner:number; key:string}, result: {resultId:string; version:number}) {
    if (saving) await saving;
    const initial = revision;
    const before = saved.nodes.find(node => node.id === id);
    if (!before || hashKey([before.data?.generation]) !== hashKey([marker])) return;
    const next = await readCanvasDocument(files,path);
    if (next.fileId !== snapshot.fileId) throw new Error("画布文件已被替换，请重新打开");
    if (saving) await saving;
    if (revision !== initial || next.revision === initial) return;
    const local = store.getState();
    if (local.status === "error" || local.status === "conflict" && local.document === saved) return;
    let document = next.document;
    if (local.document !== saved) {
      const delivered = next.document.nodes.find(node => node.id === id);
      const after = delivered && getNodeOutputMedia(delivered);
      if (!after || after.resultId !== result.resultId || after.version !== result.version || delivered?.data?.generation) return;
      const updated = { outputs:delivered.data?.outputs, generation:undefined, origin:undefined, exportJobId:undefined };
      const merge = (doc:CanvasDocument) => ({ ...doc, nodes:doc.nodes.map(node => node.id === id
        ? { ...node, data:{ ...node.data, ...updated } } : node) });
      const target = local.document.nodes.find(node => node.id === id);
      if (!target || hashKey([target.data?.generation,target.data?.outputs]) !== hashKey([marker,before.data?.outputs])
          || hashKey([merge(saved)]) !== hashKey([next.document])) return;
      document = merge(local.document);
    }
    history.length = 0;
    redoHistory.length = 0;
    saved = next.document;
    revision = next.revision;
    // 请求与查询交错时自动保存可能已收到 409。上面逐项核对仅差本次交付后，
    // 使用刚读回的文件版本条件保存一次，有其他改动时仍由正常冲突流程处理。
    if (local.status === "conflict") {
      store.setState({ document, status:"pending", error:"", ...historyState() });
      await flush();
    } else store.setState({document, ...historyState()});
  }

  // 主动核对时先验证当前操作仍可继续，并将错误反馈给调用者。后台刷新保持原有静默行为。
  async function refreshIfSaved(verify?: (doc: CanvasDocument) => void) {
    const expected = revision;
    function requireSaved() {
      if (saving || saved !== store.getState().document || revision !== expected ||
          (verify && store.getState().status !== "saved")) {
        throw new Error("画布另有修改，请先处理保存状态后再核对");
      }
    }
    try {
      requireSaved();
      const next = await readCanvasDocument(files, path);
      requireSaved();
      if (next.fileId !== snapshot.fileId) throw new Error("画布文件已被替换，请重新打开");
      verify?.(next.document);
      if (next.revision === expected) return;
      history.length = 0;
      redoHistory.length = 0;
      revision = next.revision;
      saved = next.document;
      store.setState({ document: saved, status: "saved", error: "", ...historyState() });
    } catch (error) {
      if (verify) throw error;
      // 任务与当前页面独立；网络恢复前保留原画布与原版本。
    }
  }

  async function createScript(nodeId: string, text: string, signal: AbortSignal, expectedRevision?: string) {
    if (!await flush()) throw new Error(store.getState().error);
    const expected = identity();
    if (expectedRevision && expectedRevision !== expected.revision) throw new Error("画布版本冲突，请核对最新正文");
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

  return { reveal, receivePlacement, createScript, identity, fileId: snapshot.fileId, key: path + ":" + snapshot.revision, files, path, store, flush, edit, commitUndoable, locate, openScript,
    undo, redo, refreshIfSaved, refreshGeneration,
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
