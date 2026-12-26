import { createContext, useContext } from "react";
import { createStore, useStore } from "zustand";
import { errorText } from "../session";
import { writeCanvasDocument, type CanvasDocument, type ProjectFiles } from "./files";

type State = {
  document: CanvasDocument;
  status: "saved" | "pending" | "saving" | "error" | "conflict";
  error: string;
  scriptId?: string;
};

// 每个实例绑定一次读取的项目、路径和版本。只排队不可变的文档，不将 React Flow 的展示状态写回文件。
export function createEditor(files: ProjectFiles, path: string, snapshot: { document: CanvasDocument; revision: string }) {
  const store = createStore<State>(() => ({ document: snapshot.document, status: "saved", error: "" }));
  let { revision, document: saved } = snapshot;
  let timer: ReturnType<typeof setTimeout> | undefined;
  let saving: Promise<boolean> | undefined;

  async function drain() {
    try {
      while (saved !== store.getState().document) {
        const current = store.getState().document;
        store.setState({ status: "saving", error: "" });
        revision = await writeCanvasDocument(files, path, current, revision);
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

  function edit(change: (current: CanvasDocument) => CanvasDocument) {
    const state = store.getState();
    const document = change(state.document);
    if (document === state.document) return;
    store.setState({ document });
    if (saving || state.error) return;
    store.setState({ status: "pending" });
    clearTimeout(timer);
    timer = setTimeout(flush, 450);
  }

  function openScript(nodeId: string) {
    if (!store.getState().scriptId) store.setState({ scriptId: nodeId });
  }

  return { key: path + ":" + snapshot.revision, files, path, store, flush, edit, openScript };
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
