import { useQuery } from "@tanstack/react-query";
import { useEffect, useState } from "react";
import type { NodeMediaValue } from "@/nodes/nodeCore/values";
import type { MediaType } from "../mediaModels";
import { errorText, queryClient, request, useUser } from "../session";
import { useEditor, type CanvasEditor } from "./editor";
import type { CanvasNode } from "./files";
import { currentUser, missing, useGenerationRecovery } from "./generationRecovery";
import { queueProgress, type QueueTask } from "../comfyQueue";

type Task = QueueTask & {
  projectId: number;
  idempotencyKey: string;
  mediaType: MediaType;
  resultFiles: string[];
  resultAssets?: (NodeMediaValue & { assetId: string; resultId:string; version:number })[];
  errorMessage?: string;
};
type Output = Pick<Task, "mediaType" | "status" | "resultFiles" | "resultAssets">;

function terminal(output?: Output) {
  return !!output && ["completed", "failed", "cancelled"].includes(output.status);
}

// 助手只读服务端已经交付的版本，不根据公开任务回执拼造画布作品。
export async function syncGenerationResults(editor: CanvasEditor, owner: number, ids: string[], signal: AbortSignal) {
  signal.throwIfAborted();
  if (!currentUser(owner)) throw new Error("登录账号已变更");
  if (!await editor.flush()) throw new Error("请先处理画布冲突");
  if (ids.length) await editor.refreshIfSaved();
  signal.throwIfAborted();
}

const tasks = "/api/ai/media/tasks";

export function useGenerationTask(node: CanvasNode) {
  const { id: owner } = useUser();
  const editor = useEditor();
  const { projectId } = editor.files;
  const {job,key,taskId,waiting,submit,sending,message,setMessage,retry,recheck,reconnecting} = useGenerationRecovery(node,owner);
  const [cancelling, setCancelling] = useState(false);
  const queryKey = [key ? "canvasTask" : "sharedResult", owner, projectId, editor.fileId, editor.path,
    node.id, job?.owner, job?.key, taskId] as const;

  function validate(task: Task) {
    if (task.id !== taskId || task.idempotencyKey !== key || task.projectId !== projectId || node.type !== task.mediaType + "Node") {
      throw new Error("任务回执与当前节点不匹配");
    }
    return task;
  }

  const lookup = useQuery<Output>({
    queryKey,
    queryFn: async ({ signal }) => {
      if (key) return validate(await request<Task>({ url: tasks + "/by-key", timeout:10000, signal, params: { projectId, idempotencyKey: key } }));
      try {
        return await request<Output>({url:tasks+"/shared-result",timeout:10000,signal,
          params:{projectId,fileId:editor.fileId,path:editor.path,nodeId:node.id}});
      } catch (error) {
        // 其他成员只重读画布，自动清理后不再停留在旧节点状态。
        if (missing(error) && currentUser(owner)) await editor.refreshIfSaved(() => signal.throwIfAborted());
        throw error;
      }
    },
    enabled: !!job && !!editor.fileId && (!key || !!taskId),
    retry: (count, error) => missing(error) && count < 2,
    retryDelay: 1000,
    refetchInterval: query => terminal(query.state.data) ? false : 1500,
    refetchOnWindowFocus: query => !terminal(query.state.data),
  });
  const output = lookup.data;
  const task = key ? output as Task | undefined : undefined;
  const busy = sending || (!!job && !["failed", "cancelled"].includes(output?.status ?? ""));

  useEffect(() => {
    if (!job || !output || !terminal(output)) return;
    if (output.status !== "completed") return;
    if (node.type !== output.mediaType + "Node" || output.resultFiles?.length !== 1 ||
        output.resultAssets?.length !== 1 || !output.resultAssets[0].resultId || !output.resultAssets[0].version || output.resultAssets[0].url !== output.resultFiles[0]) {
      setMessage("生成回执异常，请核对历史作品");
      return;
    }
    void queryClient.invalidateQueries({ queryKey: ["generationHistory", owner] });
    // 仅刷新绑定文件。服务端在完成事务中核验旧结果和恢复标记，已被替换的作品只进历史。
    const result = output.resultAssets[0];
    let closed = false;
    let timer: ReturnType<typeof setTimeout> | undefined;
    async function refresh() {
      try { await editor.refreshGeneration(node.id, job!, result); }
      catch (error) {
        if (!closed) setMessage(errorText(error));
      }
      if (!closed && currentUser(owner) && editor.store.getState().status === "saved") timer = setTimeout(refresh, 2500);
    }
    void refresh();
    return () => { closed = true; clearTimeout(timer); };
  }, [editor, owner, job?.owner, job?.key, output, node.type, node.id]);

  async function cancel() {
    if (!task || cancelling || !currentUser(owner) || terminal(task)) return;
    setCancelling(true);
    try {
      const result = validate(await request<Task>({ method:"POST", timeout:30000, url:tasks + "/" + encodeURIComponent(task.id) + "/cancel" }));
      if (!currentUser(owner)) return;
      await queryClient.cancelQueries({ queryKey });
      queryClient.setQueryData(queryKey, result);
    } catch (error) {
      setMessage(errorText(error));
    } finally { setCancelling(false); }
  }

  let status = "";
  if (sending) status = "正在提交…";
  else if (output?.status === "failed") status = task?.errorMessage || "生成失败";
  else if (output?.status === "cancelled") status = "生成已取消";
  else if (output?.status === "completed") status = "正在读取作品…";
  else if (retry) status = "请求未受理，可重试";
  else if (job && (reconnecting || lookup.isError || lookup.isPaused)) status = "暂时无法获取进度，正在重连…";
  else if (job && !key) status = "其他成员正在生成";
  else if (waiting) status = "计划中 · 等待上游";
  else if (job && !task) status = "正在恢复生成请求…";
  else if (job && task?.workflowVersionNumber) status = "v" + task.workflowVersionNumber + " · " + queueProgress(task);
  else if (job) status = task?.status === "pending" ? "排队中" : "生成中 " + (task?.progress ?? 0) + "%";
  return { status, message, busy, submit, cancelling,
    cancel: task && !terminal(task) && task.canCancel !== false ? cancel : undefined,
    retry, recheck };
}
