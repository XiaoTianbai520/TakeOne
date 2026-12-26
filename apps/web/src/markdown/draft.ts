import { createStore } from "zustand";
import type { ProjectFiles } from "../canvas/files";
import { errorText } from "../session";

export const previewKey = (files: ProjectFiles, path: string) => ["textPreview", files.projectId, path];

export type Snapshot = Awaited<ReturnType<ProjectFiles["readTextSnapshot"]>>;

// 一次打开只操作首次读取的项目、文件和版本。写入中继续输入时，下一轮沿用刚返回的版本。
export function createDraft(files: ProjectFiles, path: string, initial: Snapshot) {
  const store = createStore(() => ({ dirty: false, error: "", conflict: false }));
  let saved = initial;
  let text = saved.text;
  let pending: Promise<boolean> | undefined;
  let timer: ReturnType<typeof setTimeout>;

  async function drain() {
    try {
      while (saved.text !== text) {
        const current = text;
        const revision = await files.writeTextSnapshot(path, current, saved);
        saved = { ...saved, text: current, revision };
      }
      store.setState({ dirty: false, error: "" });
      return true;
    } catch (error) {
      const conflict = files.isRevisionConflict(error);
      store.setState({
        conflict,
        error: conflict ? "正文版本冲突。其他成员已修改或移除文件，当前草稿仍可复制。" : "正文保存失败，" + errorText(error),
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
    return pending = drain().finally(() => { pending = undefined; });
  }

  function change(next: string) {
    text = next;
    if (!store.getState().dirty) store.setState({ dirty: true });
    if (pending || store.getState().error) return;
    clearTimeout(timer);
    timer = setTimeout(flush, 450);
  }

  function discard() {
    clearTimeout(timer);
    store.setState({ dirty: false });
  }

  return { store, initial, change, flush, discard };
}
