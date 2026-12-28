import { useQuery } from "@tanstack/react-query";
import axios from "axios";
import { useEffect, useState } from "react";
import { isNodeOutput, type NodeMediaValue } from "@/nodes/nodeCore/values";
import type { MediaType } from "../mediaModels";
import { errorText, queryClient, request, useUser, type AuthUser } from "../session";
import { useEditor, type CanvasEditor } from "./editor";
import type { CanvasNode } from "./files";
import { queueProgress, type QueueTask } from "../comfyQueue";

type Task = QueueTask & {
  mediaType: MediaType;
  resultFiles: string[];
  resultAssets?: { assetId: string; mimeType: string; durationMs?: number }[];
  errorMessage?: string;
};

function pending(node?: CanvasNode) {
  const job = node?.data?.generation;
  if (!job || typeof job !== "object" || !("owner" in job) || typeof job.owner !== "number"
      || !("key" in job) || typeof job.key !== "string" || !job.key) return;
  return { owner: job.owner, key: job.key };
}

export function candidatesOf(node: CanvasNode, type: MediaType): NodeMediaValue[] {
  const values = node.data?.candidates;
  if (!Array.isArray(values)) return [];
  return values.filter(value => isNodeOutput({ dataType: type.toUpperCase(), value }));
}

function selectedOutput(node: CanvasNode, type: MediaType, file: NodeMediaValue) {
  const outputs = node.data?.outputs;
  return { ...(outputs && typeof outputs === "object" ? outputs : {}), [type]: { dataType: type.toUpperCase(), value: file } };
}

type Output = Pick<Task, "mediaType" | "status" | "resultFiles" | "resultAssets">;

function results(task: Output): NodeMediaValue[] {
  return task.resultFiles.map(url => {
    const asset = task.resultAssets?.find(item => url.includes("-" + item.assetId + "."));
    return { url, assetId: asset?.assetId, durationMs: asset?.durationMs, mimeType: asset?.mimeType || task.mediaType + "/" + url.split(".").pop() };
  });
}

function missing(error: unknown) {
  return axios.isAxiosError(error) && error.response?.status === 404;
}

function finished(node: CanvasNode, task: Output) {
  if (task.status === "completed" && task.resultFiles.length) {
    const candidates = results(task);
    return { generation: undefined, candidates, selectedCandidateIndex: 0, outputs: selectedOutput(node, task.mediaType, candidates[0]) };
  }
  if (["completed", "failed", "cancelled"].includes(task.status)) return { generation: undefined, generationFailed: true };
}

// 工具拿到任务终态可能早于下一轮页面轮询。只查一次本人待处理的键，切换画布后仍写入原编辑器。
export async function syncGenerationResults(editor: CanvasEditor, owner: number, ids: string[], signal: AbortSignal) {
  const { projectId } = editor.files;
  await Promise.all(ids.map(async id => {
    const job = pending(editor.store.getState().document.nodes.find(item => item.id === id));
    if (job?.owner !== owner) return;
    const task = await request<Task>({ url: "/api/ai/media/tasks/by-key", signal,
      params: { projectId, idempotencyKey: job.key } });
    signal.throwIfAborted();
    editor.edit(current => {
      const target = current.nodes.find(item => item.id === id && item.type === task.mediaType + "GenerationNode");
      if (!target || pending(target)?.key !== job.key || pending(target)?.owner !== owner) return current;
      const changes = finished(target, task);
      if (!changes) return current;
      return { ...current, nodes: current.nodes.map(item => item === target
        ? { ...target, data: { ...target.data, ...changes } } : item) };
    });
  }));
}

export function useGenerationTask(node: CanvasNode, type: MediaType) {
  const { id: owner } = useUser();
  const editor = useEditor();
  const { projectId } = editor.files;
  const job = pending(node);
  const key = job?.owner === owner ? job.key : undefined;
  const [sending, setSending] = useState(false);
  const [message, setMessage] = useState("");

  // 持久化发起人和幂等键，重开、断网重连均只查询，不信任画布里记录的任何提交指令。
  const query = useQuery({
    queryKey: ["canvasTask", owner, projectId, key],
    queryFn: ({ signal }) => request<Task>({ url: "/api/ai/media/tasks/by-key", signal,
      params: { projectId, idempotencyKey: key } }),
    enabled: !!key && !sending,
    retry: failures => failures < 3,
    retryDelay: 1000,
    refetchInterval: 1500,
  });

  // 其他成员只能取回仍绑定于此文件、此节点的公开终态，不向取消控件提供任何任务信息。
  const shared = useQuery({
    queryKey: ["sharedResult", owner, projectId, editor.fileId, editor.path, node.id, job?.owner, job?.key],
    queryFn: ({ signal }) => request<Output>({ url: "/api/ai/media/tasks/shared-result", signal,
      params: { projectId, fileId: editor.fileId, path: editor.path, nodeId: node.id } }),
    enabled: !!job && !key && !!editor.fileId && !sending,
    retry: 3,
    retryDelay: 1000,
    refetchInterval: 1500,
  });

  function patch(changes: Record<string, unknown>, expectedKey?: string) {
    editor.edit(current => {
      const target = current.nodes.find(item => item.id === node.id && item.type === node.type);
      if (!target || (expectedKey && (pending(target)?.key !== expectedKey || pending(target)?.owner !== job?.owner))) return current;
      return { ...current, nodes: current.nodes.map(item => item === target
        ? { ...target, data: { ...target.data, ...changes } } : item) };
    });
  }

  const task = key ? query.data : undefined;
  const lookup = key ? query : shared;
  const output = lookup.data;
  useEffect(() => {
    if (!output || !job || output.mediaType !== type) return;
    const changes = finished(node, output);
    if (!changes) return;
    if ("generationFailed" in changes) setMessage(output.status === "cancelled" ? "生成已取消" : task?.errorMessage || "未获得产物");
    patch(changes, job.key);
  }, [job?.owner, job?.key, output, type]);

  const unconfirmed = !!job && lookup.isError && missing(lookup.error);
  const busy = sending || (!!job && !unconfirmed);

  async function submit(input: Record<string, unknown>) {
    const current = editor.store.getState().document.nodes.find(item => item.id === node.id);
    if (!current || busy || pending(current)?.key !== job?.key || pending(current)?.owner !== job?.owner) return;
    const idempotencyKey = key ?? crypto.randomUUID();
    setSending(true);
    setMessage("");
    patch({ generation: { owner, key: idempotencyKey }, generationFailed: undefined });
    try {
      // 先保存恢复标记。保存失败、节点已删除、会话已切换均不得调用生成。
      if (!await editor.flush() || queryClient.getQueryData<AuthUser>(["session"])?.id !== owner ||
          pending(editor.store.getState().document.nodes.find(item => item.id === node.id))?.key !== idempotencyKey) {
        patch({ generation: undefined }, idempotencyKey);
        setMessage("请先保存画布再生成");
        return;
      }
      const canvasInput = input.revision && editor.fileId
        ? { path: editor.path, fileId: editor.fileId, revision: editor.revision(), nodeId: node.id }
        : undefined;
      await request({ method: "POST", url: "/api/ai/media/tasks", timeout: 30000,
        data: { ...input, canvasInput, mediaType: type, projectId, idempotencyKey } });
    } catch (error) {
      if (axios.isAxiosError(error) && error.response && error.response.status < 500) {
        patch({ generation: undefined }, idempotencyKey);
        setMessage(errorText(error));
      }
      // 提交结果不确定时保留标记，按原键向服务端核对。
    } finally {
      setSending(false);
    }
  }

  let status = "";
  if (sending) status = "正在提交…";
  else if (unconfirmed) status = key ? "未查到任务，可按原请求重试" : "未查到共享任务，可自行生成";
  else if (job && (lookup.isError || lookup.isPaused)) status = "暂时无法获取进度，正在重连…";
  else if (job && !key) status = "其他成员正在生成";
  else if (job && task?.workflowVersionNumber) status = "v" + task.workflowVersionNumber + " · " + queueProgress(task);
  else if (job) status = task?.status === "pending" ? "排队中" : "生成中 " + (task?.progress ?? 0) + "%";
  else if (node.data?.generationFailed) status = "上次生成未完成";
  return { status, message, patch, busy, submit, task, retry: unconfirmed || !!node.data?.generationFailed,
    select: (file: NodeMediaValue) => {
      const list = candidatesOf(node, type);
      const index = list.findIndex(item => item.url === file.url);
      patch({ ...(index >= 0 ? { selectedCandidateIndex: index } : {}), outputs: selectedOutput(node, type, file) });
    } };
}
