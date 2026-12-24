import { requireProjectId } from "@/lib/projectId";
import { computed, ref } from "vue";
import { currentUser } from "@/stores/auth";
import {
  cancelMediaTask,
  clearTrackedNodeTask,
  findRecoverableNodeTask,
  formatNodeTaskStatusText,
  getMediaTask,
  isMediaTaskActive,
  listProjectMediaTasks,
  loadTrackedNodeTask,
  pollMediaTaskUntilTerminal,
  saveTrackedNodeTask,
  submitMediaTask,
  toMediaResults,
  type MediaTaskRecord,
  type TypedMediaResult,
} from "./mediaTaskClient";

export interface UseMediaNodeTaskOptions<T extends "image" | "video" | "audio"> {
  mediaType: T;
  nodeId: string;
  getWorkspaceDirectory: () => Promise<string>;
  onResult: (results: TypedMediaResult<T>[]) => void;
  onNotice?: (message: string) => void;
}

function createIdempotencyKey(nodeId: string): string {
  const random = typeof crypto !== "undefined" && typeof crypto.randomUUID === "function"
    ? crypto.randomUUID()
    : `${Date.now()}-${Math.random().toString(36).slice(2, 10)}`;
  return `node-${nodeId}-${random}`.slice(0, 128);
}

function isAbortError(error: unknown): boolean {
  return error instanceof Error && error.name === "AbortError";
}

export function useMediaNodeTask<T extends "image" | "video" | "audio">(options: UseMediaNodeTaskOptions<T>) {
  const activeTask = ref<MediaTaskRecord | null>(null);
  const taskStatusText = computed(() => formatNodeTaskStatusText(activeTask.value));
  const outputDirectory = `assets/${options.nodeId}`;

  let pollController: AbortController | undefined;
  let activeDirectory = "";
  let disposed = false;

  async function pollExistingTask(taskId: string, directory: string): Promise<void> {
    const controller = new AbortController();
    pollController = controller;
    activeDirectory = directory;
    const uid = currentUser.value?.id;
    saveTrackedNodeTask(uid, directory, options.nodeId, taskId);

    try {
      const finalTask = await pollMediaTaskUntilTerminal(taskId, {
        signal: controller.signal,
        onUpdate: (updated) => {
          if (!disposed) {
            activeTask.value = updated;
          }
        },
      });
      if (disposed) return;
      activeTask.value = finalTask;
      clearTrackedNodeTask(uid, directory, options.nodeId);

      if (finalTask.status === "completed") {
        const results = toMediaResults(finalTask, options.mediaType);
        if (results.length === 0) {
          throw new Error("供应商未返回有效产物");
        }
        options.onResult(results);
        return;
      }
      if (finalTask.status === "cancelled") {
        const abortErr = new Error(finalTask.cancelMessage || "生成已取消");
        abortErr.name = "AbortError";
        throw abortErr;
      }
      throw new Error(finalTask.errorMessage || "媒体生成失败");
    } catch (error) {
      // 仅在组件卸载触发的本地轮询中断时保留 trackedTaskId，以便刷新/切回项目后自动恢复
      if (disposed && isAbortError(error)) {
        return;
      }
      throw error;
    } finally {
      if (pollController === controller) {
        pollController = undefined;
      }
      if (!disposed && activeTask.value && !isMediaTaskActive(activeTask.value.status)) {
        activeTask.value = null;
      }
    }
  }

  async function execute(input: Record<string, unknown>, directory: string): Promise<void> {
    const controller = new AbortController();
    pollController = controller;
    activeDirectory = directory;
    const uid = currentUser.value?.id;

    const submitted = await submitMediaTask(
      options.mediaType,
      { ...input, projectId: requireProjectId(directory) },
      createIdempotencyKey(options.nodeId),
      controller.signal,
    );
    activeTask.value = submitted;
    saveTrackedNodeTask(uid, directory, options.nodeId, submitted.id);

    if (submitted.status === "completed") {
      clearTrackedNodeTask(uid, directory, options.nodeId);
      const results = toMediaResults(submitted, options.mediaType);
      if (results.length === 0) {
        throw new Error("供应商未返回有效产物");
      }
      activeTask.value = null;
      options.onResult(results);
      return;
    }
    await pollExistingTask(submitted.id, directory);
  }

  async function cancel(): Promise<void> {
    const taskId = activeTask.value?.id;
    const uid = currentUser.value?.id;
    if (!taskId) {
      pollController?.abort();
      return;
    }
    try {
      const updated = await cancelMediaTask(taskId);
      if (!disposed) {
        activeTask.value = updated;
      }
      if (updated.status === "cancelled") {
        if (activeDirectory) {
          clearTrackedNodeTask(uid, activeDirectory, options.nodeId);
        }
        pollController?.abort();
      } else if (updated.cancelState === "uncertain") {
        options.onNotice?.(updated.cancelMessage || "无法确认 ComfyUI 已停止远端任务，请稍后刷新查看真实状态");
      } else if (updated.status === "completed") {
        if (activeDirectory) {
          clearTrackedNodeTask(uid, activeDirectory, options.nodeId);
        }
        const results = toMediaResults(updated, options.mediaType);
        if (results.length > 0 && !disposed) {
          options.onResult(results);
        }
        pollController?.abort();
      }
    } catch (error) {
      options.onNotice?.(error instanceof Error ? error.message : "取消任务失败");
    }
  }

  async function reconnect(runWrapper: (fn: () => Promise<void>) => Promise<void>): Promise<void> {
    if (disposed) return;
    let directory = "";
    try {
      directory = await options.getWorkspaceDirectory();
    } catch {
      return;
    }
    if (!directory || disposed) return;

    const uid = currentUser.value?.id;
    const trackedId = loadTrackedNodeTask(uid, directory, options.nodeId);
    let candidate: MediaTaskRecord | null = null;
    try {
      const tasks = await listProjectMediaTasks(directory, 30);
      candidate = findRecoverableNodeTask(tasks, outputDirectory, trackedId);
      if (!candidate && trackedId) {
        try {
          const direct = await getMediaTask(trackedId);
          if (direct && direct.workspaceDir === directory) {
            candidate = direct;
          }
        } catch {
          clearTrackedNodeTask(uid, directory, options.nodeId);
        }
      }
    } catch {
      return;
    }
    if (!candidate || disposed) return;

    if (isMediaTaskActive(candidate.status)) {
      activeTask.value = candidate;
      await runWrapper(() => pollExistingTask(candidate!.id, directory));
      return;
    }

    clearTrackedNodeTask(uid, directory, options.nodeId);
    if (candidate.status === "completed" && trackedId === candidate.id) {
      const results = toMediaResults(candidate, options.mediaType);
      if (results.length > 0) {
        options.onResult(results);
      }
    }
  }

  /** 组件卸载时仅停止本地轮询，不取消后端正在排队或执行的任务。 */
  function detach(): void {
    disposed = true;
    pollController?.abort();
    pollController = undefined;
  }

  return {
    activeTask,
    taskStatusText,
    execute,
    cancel,
    reconnect,
    detach,
  };
}
