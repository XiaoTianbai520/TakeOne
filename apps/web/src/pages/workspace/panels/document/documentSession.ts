import { markRaw, ref, shallowReactive, type Component } from "vue";
import axios from "axios";
import type { ExtContext, ExtDefinition, ExtResource } from "@/extensions/runtime";
import useWorkspaceFiles, { type TextSnapshot } from "@/lib/workspaceFiles";
import { writeClipboardText } from "@/lib/clipboard";
import { extensionConfig, saveExtensionConfig } from "./extensions";

type NodeState = { dirty: boolean; error: string; deleted: boolean };
type NodeObserver = (onState: (state: NodeState) => void) => Promise<{ release(): void; flushSave(): Promise<void> }>;
export function documentError(error: unknown) {
  return axios.isAxiosError(error) ? error.response?.data?.message || error.message : error instanceof Error ? error.message : `文档操作失败`;
}

export function createDocumentSession(resource: ExtResource, extension: ExtDefinition, mountNode: ExtContext["mountNode"], observeNode?: NodeObserver, onDeleted?: () => void, openFile?: ExtContext["openFile"]) {
  const files = useWorkspaceFiles(resource.directory);
  let disposed = false;
  let revision = 0;
  let readController: AbortController | undefined;
  let refreshing: Promise<void> | undefined;
  let queuedRevision = -1;
  let saving = Promise.resolve();
  let timer: ReturnType<typeof setTimeout> | undefined;
  let disk: TextSnapshot | undefined;
  let nodeLease: Awaited<ReturnType<NodeObserver>> | undefined;
  const loading = ref(true);
  const locks = ref(0);
  const context = shallowReactive<ExtContext>({
    resource, files, text: "", error: "", dirty: false, active: true,
    get loading() { return loading.value || locks.value > 0; },
    get config() { return extensionConfig(extension.id); },
    saveConfig: config => saveExtensionConfig(extension.id, config),
    writeClipboardText, mountNode,
    openFile: openFile ?? (async () => { throw new Error("当前宿主不支持打开链接文件"); }),
    updateText(text) {
      if (disposed || context.loading || !extension.text || context.text === text) return;
      cancelRead();
      context.text = text;
      context.dirty = true;
      context.error = "";
      revision++;
      clearTimeout(timer);
      if (!session.conflict) {
        timer = setTimeout(() => { void flushSave().catch(() => {}); }, 400);
      }
    },
    flushSave,
  });

  function cancelRead() {
    readController?.abort();
    readController = undefined;
    refreshing = undefined;
    loading.value = false;
  }

  function conflictError() {
  const error = new Error("文件已在其他位置被修改，请载入最新版本后再保存");
  error.name = "ESTALE";
  return error;
}

async function flushSave() {
    if (resource.kind === "canvasNode") {
      try { await session.ready; }
      catch (error) { if (nodeLease || context.dirty) throw error; }
      return nodeLease?.flushSave();
    }
    while (!disposed) {
      clearTimeout(timer);
      if (session.conflict) throw conflictError();
      if (context.dirty && queuedRevision !== revision) {
        const currentRevision = revision;
        const text = context.text;
        queuedRevision = currentRevision;
        // ACT: 保存始终绑定打开时的目录和文件，排队期间切换 Tab 不改变写入目标。
        saving = saving.catch(() => {}).then(async () => {
          if (disposed) return;
          if (session.conflict) throw conflictError();
          if (!disk) throw new Error("文件尚未读取，不能保存");
          const nextRevision = await files.writeTextSnapshot(resource.path, text, disk);
          disk = { ...disk, text, revision: nextRevision };
        }).then(() => {
          if (disposed || currentRevision !== revision) return;
          context.dirty = false;
          context.error = "";
          session.conflict = false;
        }).catch(error => {
          if (queuedRevision === currentRevision) queuedRevision = -1;
          if (session.conflict) throw error;
          session.conflict = axios.isAxiosError(error) && error.response?.status === 409 && error.response?.data?.data?.code === "ESTALE";
          // 冲突时保留未保存内容，交由冲突横幅引导载入最新版本，而不是继续自动重试覆盖他人修改。
          if (session.conflict) return Promise.reject(conflictError());
          context.error = documentError(error);
          throw error;
        });
      }
      const pending = saving;
      await pending;
      // 保存期间仍可继续输入；退出工作区前必须一并落盘等待期间产生的新版本。
      if (pending === saving && !context.dirty) return;
    }
  }

  const session = shallowReactive({
    context, extension, component: undefined as Component | undefined,
    closing: false, handleId: "", conflict: false,
    ready: Promise.resolve(),
    lock() {
      locks.value++;
      let released = false;
      return () => {
        if (released) return;
        released = true;
        locks.value--;
      };
    },
    async load() {
      if (disposed) return;
      cancelRead();
      const controller = readController = new AbortController();
      loading.value = true;
      context.error = "";
      try {
        const [module, snapshot] = await Promise.all([
          extension.load(), extension.text ? files.readTextSnapshot(resource.path, { signal: controller.signal }) : Promise.resolve(undefined),
        ]);
        if (disposed || controller.signal.aborted) return;
        disk = snapshot;
        context.text = snapshot?.text ?? "";
        if (observeNode && !nodeLease) {
          const lease = await observeNode(state => {
            if (disposed || controller.signal.aborted) return;
            context.dirty = state.dirty;
            context.error = state.error;
            if (state.deleted) onDeleted?.();
          });
          if (disposed || controller.signal.aborted) { lease.release(); return; }
          nodeLease = lease;
        }
        session.component = markRaw(module.default);
      } catch (error) {
        if (disposed || controller.signal.aborted) return;
        context.error = documentError(error);
        controller.abort();
        throw error;
      } finally {
        if (readController === controller) { readController = undefined; loading.value = false; }
      }
    },
    async reloadDisk() {
      if (!extension.text || disposed) return;
      clearTimeout(timer);
      cancelRead();
      const controller = readController = new AbortController();
      const release = session.lock();
      try {
        await saving.catch(() => {});
        if (disposed || controller.signal.aborted) return;
        saving = Promise.resolve();
        // 冲突场景下被拒绝的保存会让 context.dirty 保持 true；载入服务器版本时按用户确认放弃本地改动。
        context.dirty = false;
        const snapshot = await files.readTextSnapshot(resource.path, { signal: controller.signal });
        if (disposed || controller.signal.aborted) return;
        disk = snapshot;
        context.text = snapshot.text;
        context.dirty = false;
        context.error = "";
        session.conflict = false;
        revision++;
        queuedRevision = -1;
      } catch (error) {
        if (disposed || controller.signal.aborted) return;
        context.dirty = true;
        context.error = documentError(error);
        throw error;
      } finally {
        if (readController === controller) readController = undefined;
        release();
      }
    },
    refreshDisk(): Promise<void> {
      if (!extension.text || disposed || context.loading || context.dirty) return Promise.resolve();
      if (refreshing) return refreshing;
      const currentRevision = revision;
      // ACT: 已有未保存内容时不再静默拉取服务器版本；交给冲突横幅或用户显式“载入服务器版本”，避免丢弃输入。
      const controller = readController = new AbortController();
      refreshing = (async () => {
        try {
          const snapshot = await files.readTextSnapshot(resource.path, { signal: controller.signal });
          if (disposed || controller.signal.aborted || context.dirty || context.loading || currentRevision !== revision) return;
          disk = snapshot;
          context.text = snapshot.text;
          context.error = "";
          // 磁盘内容已同步到基线，之前的保存冲突随之解除。
          session.conflict = false;
        } catch (error) {
          if (!disposed && !controller.signal.aborted && currentRevision === revision) throw error;
        } finally {
          if (readController === controller) { readController = undefined; refreshing = undefined; }
        }
      })();
      return refreshing;
    },
    cancelSave() { clearTimeout(timer); disposed = true; cancelRead(); nodeLease?.release(); },
  });
  session.ready = session.load();
  void session.ready.catch(() => {});
  return session;
}

export type DocumentSession = ReturnType<typeof createDocumentSession>;
export type TabAction = "close" | "closeOthers" | "closeRight" | "closeAll" | "reopen" | "splitRight" | "splitDown" | "keepOpen";
export type EditorView = { preview: boolean; description: string; location?: ExtContext["location"] };
export type EditorParams = { session: DocumentSession; view: EditorView; close: () => Promise<void>; action: (action: TabAction) => void };
