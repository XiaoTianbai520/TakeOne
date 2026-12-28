import { createStore, type StoreApi } from "zustand";
import { isTextVersionConflict, saveCanvasText, type CanvasTextRef } from "@/lib/canvasText";
import type { ProjectFiles } from "../canvas/files";
import { errorText } from "../session";

export const previewKey = (files: ProjectFiles, path: string) => ["textPreview", files.projectId, path];

export type Snapshot = Awaited<ReturnType<ProjectFiles["readTextSnapshot"]>>;

export type DraftState = { dirty: boolean; error: string; conflict: boolean };

export type TextDraft = {
  store: StoreApi<DraftState>;
  initialText: string;
  currentText: () => string;
  currentSource: () => CanvasTextRef | undefined;
  change: (next: string) => void;
  flush: (retry?: boolean) => Promise<boolean>;
  discard: () => void;
};

// 一次打开只操作首次读取的项目、节点正文身份与版本。写入中继续输入时，下一轮沿用刚返回的最新 S。
export function createTextDraft(initialSource: CanvasTextRef, initialText: string): TextDraft {
  const store = createStore<DraftState>(() => ({ dirty: false, error: "", conflict: false }));
  let source = initialSource;
  let savedText = initialText;
  let text = initialText;
  let pending: Promise<boolean> | undefined;
  let timer: ReturnType<typeof setTimeout> | undefined;

  async function drain() {
    try {
      while (savedText !== text) {
        const current = text;
        source = await saveCanvasText({
          canvas: source.canvas,
          nodeId: source.nodeId,
          fileId: source.fileId,
          revision: source.revision,
          text: current,
        });
        savedText = current;
      }
      store.setState({ dirty: false, error: "", conflict: false });
      return true;
    } catch (error) {
      const conflict = isTextVersionConflict(error);
      store.setState({
        conflict,
        error: conflict
          ? "正文版本冲突。其他成员已修改或移除了原正文，当前未提交草稿仍保留在此页面，可先复制后再放弃修改。"
          : "正文保存失败，" + errorText(error),
      });
      return false;
    }
  }

  function flush(retry = false) {
    clearTimeout(timer);
    if (pending) return pending;
    const { dirty, conflict, error } = store.getState();
    if (!dirty) return Promise.resolve(true);
    if (conflict || (error && !retry)) return Promise.resolve(false);
    if (retry) store.setState({ error: "" });
    return (pending = drain().finally(() => {
      pending = undefined;
    }));
  }

  function change(next: string) {
    text = next;
    if (!store.getState().dirty) store.setState({ dirty: true });
    if (pending || store.getState().error) return;
    clearTimeout(timer);
    timer = setTimeout(() => void flush(), 450);
  }

  function discard() {
    clearTimeout(timer);
    store.setState({ dirty: false });
  }

  return {
    store,
    initialText,
    currentText: () => text,
    currentSource: () => source,
    change,
    flush,
    discard,
  };
}

// 兼容通用工作区文本快照写入（非画布正文场景）。
export function createDraft(files: ProjectFiles, path: string, initial: Snapshot): TextDraft {
  const store = createStore<DraftState>(() => ({ dirty: false, error: "", conflict: false }));
  let saved = initial;
  let text = saved.text;
  let pending: Promise<boolean> | undefined;
  let timer: ReturnType<typeof setTimeout> | undefined;

  async function drain() {
    try {
      while (saved.text !== text) {
        const current = text;
        const revision = await files.writeTextSnapshot(path, current, saved);
        saved = { ...saved, text: current, revision };
      }
      store.setState({ dirty: false, error: "", conflict: false });
      return true;
    } catch (error) {
      const conflict = files.isRevisionConflict(error);
      store.setState({
        conflict,
        error: conflict
          ? "正文版本冲突。其他成员已修改或移除文件，当前草稿仍可复制。"
          : "正文保存失败，" + errorText(error),
      });
      return false;
    }
  }

  function flush(retry = false) {
    clearTimeout(timer);
    if (pending) return pending;
    const { dirty, conflict, error } = store.getState();
    if (!dirty) return Promise.resolve(true);
    if (conflict || (error && !retry)) return Promise.resolve(false);
    if (retry) store.setState({ error: "" });
    return (pending = drain().finally(() => {
      pending = undefined;
    }));
  }

  function change(next: string) {
    text = next;
    if (!store.getState().dirty) store.setState({ dirty: true });
    if (pending || store.getState().error) return;
    clearTimeout(timer);
    timer = setTimeout(() => void flush(), 450);
  }

  function discard() {
    clearTimeout(timer);
    store.setState({ dirty: false });
  }

  return {
    store,
    initialText: initial.text,
    currentText: () => text,
    currentSource: () => undefined,
    change,
    flush,
    discard,
  };
}
