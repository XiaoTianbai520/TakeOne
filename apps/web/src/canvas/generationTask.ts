import { useQuery } from "@tanstack/react-query";
import axios from "axios";
import { useEffect, useRef, useState } from "react";
import type { NodeMediaValue } from "@/nodes/nodeCore/values";
import type { MediaType } from "../mediaModels";
import { errorText, queryClient, request, useUser, type AuthUser } from "../session";
import { useEditor, type CanvasEditor } from "./editor";
import type { CanvasNode } from "./files";
import { forget, receiptKey, remember, submission } from "./generationRecovery";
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

function pending(node?: CanvasNode) {
  const job = node?.data?.generation;
  if (!job || typeof job !== "object" || !("owner" in job) || typeof job.owner !== "number"
      || !("key" in job) || typeof job.key !== "string" || !job.key) return;
  return { owner: job.owner, key: job.key };
}

function missing(error: unknown) {
  return axios.isAxiosError(error) && error.response?.status === 404;
}

function terminal(output?: Output) {
  return !!output && ["completed", "failed", "cancelled"].includes(output.status);
}

function currentUser(owner: number) {
  return queryClient.getQueryData<AuthUser>(["session"])?.id === owner;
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
  const job = pending(node);
  const key = job?.owner === owner ? job.key : undefined;
  const [sending, setSending] = useState(false);
  const [cancelling, setCancelling] = useState(false);
  const [message, setMessage] = useState("");
  const packet = useRef<{ idempotencyKey: string; data: object }>(undefined);
  const queryKey = [key ? "canvasTask" : "sharedResult", owner, projectId, editor.fileId, editor.path,
    node.id, job?.owner, job?.key] as const;

  function validate(task: Task) {
    if (task.idempotencyKey !== key || task.projectId !== projectId || node.type !== task.mediaType + "Node") {
      throw new Error("任务回执与当前节点不匹配");
    }
    return task;
  }

  const lookup = useQuery<Output>({
    queryKey,
    queryFn: async ({ signal }) => key
      ? validate(await request<Task>({ url: tasks + "/by-key", signal, params: { projectId, idempotencyKey: key } }))
      : request<Output>({ url: tasks + "/shared-result", signal,
        params: { projectId, fileId: editor.fileId, path: editor.path, nodeId: node.id } }),
    enabled: !!job && !!editor.fileId && !sending,
    retry: (count, error) => missing(error) && count < 2,
    retryDelay: 1000,
    refetchInterval: query => terminal(query.state.data) ? false : 1500,
    refetchOnWindowFocus: query => !terminal(query.state.data),
  });
  const output = lookup.data;
  const task = key ? output as Task | undefined : undefined;
  const unconfirmed = !!job && !output && lookup.isError && missing(lookup.error);
  const busy = sending || (!!job && !["failed", "cancelled"].includes(output?.status ?? ""));

  useEffect(() => {
    if (!job || !output || !terminal(output)) return;
    packet.current = undefined;
    if (job.owner === owner) forget(receiptKey(editor,owner,node.id,job.key));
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

  function mark(value: { owner: number; key: string } | undefined, expected = job) {
    editor.edit(current => {
      const target = current.nodes.find(item => item.id === node.id && item.type === node.type);
      if (!target || pending(target)?.key !== expected?.key || pending(target)?.owner !== expected?.owner) return current;
      return { ...current, nodes: current.nodes.map(item => item === target
        ? { ...target, data: { ...target.data, generation: value } } : item) };
    });
  }

  async function send(idempotencyKey: string, data: object) {
    packet.current = { idempotencyKey, data };
    try {
      await request({ method: "POST", url: tasks, timeout: 30000, data });
    } catch (error) {
      const status = axios.isAxiosError(error) ? error.response?.status : undefined;
      if (status && status >= 400 && status < 500 && status !== 408 && currentUser(owner)) {
        packet.current = undefined;
        forget(receiptKey(editor,owner,node.id,idempotencyKey));
        if (job?.key !== idempotencyKey) {
          mark(job, { owner, key: idempotencyKey });
        }
        setMessage(errorText(error));
      }
      // 未知结果只按原键查询。只有明确的 404 允许本人主动重放原包。
    } finally {
      setSending(false);
    }
  }

  async function submit(input: Record<string, unknown>) {
    const current = editor.store.getState();
    const target = current.document.nodes.find(item => item.id === node.id);
    if (!target || busy || current.status !== "saved" || !input.revision || !editor.fileId ||
        pending(target)?.key !== job?.key || pending(target)?.owner !== job?.owner) return;
    const idempotencyKey = crypto.randomUUID();
    const marker = { owner, key: idempotencyKey };
    setSending(true);
    setMessage("");
    mark(marker);
    const marked = editor.store.getState().document;
    if (!await editor.flush() || !currentUser(owner) || marked !== editor.store.getState().document) {
      mark(job, marker);
      setMessage("画布已更改，请核对后重新生成");
      setSending(false);
      return;
    }
    const data = submission(editor,node.id,idempotencyKey,input);
    const receipt = receiptKey(editor,owner,node.id,idempotencyKey);
    await remember(receipt,data);
    if (!currentUser(owner) || marked !== editor.store.getState().document) {
      forget(receipt);
      mark(job,marker);
      setMessage("画布已更改，请核对后重新生成");
      setSending(false);
      return;
    }
    await send(idempotencyKey,data);
  }

  async function cancel() {
    if (!task || cancelling || !currentUser(owner) || terminal(task)) return;
    setCancelling(true);
    try {
      const result = validate(await request<Task>({ method:"POST", url:tasks + "/" + encodeURIComponent(task.id) + "/cancel" }));
      if (!currentUser(owner)) return;
      await queryClient.cancelQueries({ queryKey });
      queryClient.setQueryData(queryKey, result);
    } catch (error) {
      setMessage(errorText(error));
    } finally { setCancelling(false); }
  }

  async function withdraw(idempotencyKey:string) {
    try {
      const result = await request<{withdrawn:boolean; revision:string}>({
        method:"POST",url:tasks+"/withdraw-draft",
        data:{...editor.identity(),nodeId:node.id,idempotencyKey},
      });
      if (!result.withdrawn || !result.revision) throw new Error("撤回结果未确认，请核对画布");
      forget(receiptKey(editor,owner,node.id,idempotencyKey));
      packet.current = undefined;
    } catch (reason) {
      setMessage(errorText(reason));
    }
    // 只认服务端的最新绑定。撤回与提交竞争时，原键查询仍可恢复已入队任务。
    if (currentUser(owner)) await editor.refreshIfSaved();
  }

  async function retry(data:object | undefined, revision?:string) {
    if (!key || !currentUser(owner) || !unconfirmed || sending) return;
    setSending(true);
    setMessage("");
    try {
      await queryClient.cancelQueries({queryKey});
      const found = await request<Task>({url:tasks+"/by-key",params:{projectId,idempotencyKey:key}});
      if (currentUser(owner)) queryClient.setQueryData(queryKey,validate(found));
    } catch (error) {
      if (!missing(error)) {
        setMessage(errorText(error));
      } else {
        const state = editor.store.getState();
        const marker = pending(state.document.nodes.find(n=>n.id===node.id && n.type===node.type));
        if (currentUser(owner) && marker?.owner===owner && marker.key===key &&
            (!revision || (state.status==="saved" && editor.revision()===revision))) {
          if (data) await send(key,data);
          else if (revision) await withdraw(key);
        } else setMessage("画布版本已变化，请核对生成历史");
      }
    } finally { setSending(false); }
  }

  let status = "";
  if (sending) status = "正在提交…";
  else if (output?.status === "failed") status = task?.errorMessage || "生成失败";
  else if (output?.status === "cancelled") status = "生成已取消";
  else if (output?.status === "completed") status = "正在读取作品…";
  else if (unconfirmed) status = "未查到任务，正在核对";
  else if (job && (lookup.isError || lookup.isPaused)) status = "暂时无法获取进度，正在重连…";
  else if (job && !key) status = "其他成员正在生成";
  else if (job && !task) status = "正在查询任务…";
  else if (job && task?.workflowVersionNumber) status = "v" + task.workflowVersionNumber + " · " + queueProgress(task);
  else if (job) status = task?.status === "pending" ? "排队中" : "生成中 " + (task?.progress ?? 0) + "%";
  return { status, message, busy, submit, cancelling,
    cancel: task && !terminal(task) && task.canCancel !== false ? cancel : undefined,
    recovery: unconfirmed && key && !sending ? {
      key, original:packet.current?.idempotencyKey===key ? packet.current.data : undefined, send:retry,
      withdraw:(revision:string) => retry(undefined,revision),
    } : undefined };
}
