import { hashKey, useQuery } from "@tanstack/react-query";
import axios from "axios";
import { useEffect, useRef, useState } from "react";
import { useCanvas, useEditor } from "./editor";
import type { CanvasNode } from "./files";
import { errorText, queryClient, request, type AuthUser } from "../session";

type View = {
  requestId:string; projectId:number; fileId:string; nodeId:string; canvasRevision:string;
  state:"waiting"|"submitting"|"checking"|"retryable"|"accepted"|"invalidated"|"expired";
  taskId?:string; attempt:number;
};
type Input = Record<string, unknown>;
type Marker = {owner:number; key:string};
type Packet = {scope:string; previous?:Marker; key:string; revision:string; data:Input};
const requests = "/api/ai/media/requests/";

export function pending(node?: CanvasNode) {
  const job = node?.data?.generation;
  if (!job || typeof job !== "object" || !("owner" in job) || typeof job.owner !== "number"
      || !("key" in job) || typeof job.key !== "string" || !job.key) return;
  return { owner: job.owner, key: job.key };
}

export function currentUser(owner:number) {
  return queryClient.getQueryData<AuthUser>(["session"])?.id === owner;
}

export function missing(error:unknown) {
  return axios.isAxiosError(error) && error.response?.status === 404;
}

function same(a?:Marker,b?:Marker) {
  return a?.owner === b?.owner && a?.key === b?.key;
}

export function useGenerationRecovery(node:CanvasNode, owner:number) {
  const editor = useEditor();
  const {projectId} = editor.files;
  const {path,fileId} = editor;
  const id = node.id;
  const revision = useCanvas(s => s.status === "saved" ? editor.revision() : null);
  const scope = hashKey([owner,projectId,path,fileId,id,node.type]);
  const [local,setLocal] = useState<Packet>();
  const [sending,setSending] = useState(false);
  const [message,setMessage] = useState("");
  const posting = useRef(false);
  const marker = pending(node);
  // 首包仅保留在当前编辑器内。服务端标记一旦出现，立即以持久绑定为准。
  const packet = local?.scope === scope && same(marker,local.previous) ? local : undefined;
  const job = packet ? {owner,key:packet.key} : marker;
  const key = job?.owner === owner ? job.key : undefined;
  const url = requests + encodeURIComponent(key ?? "");
  const queryKey = ["generationRequest",scope,key,!!packet,revision] as const;

  function current() {
    const target = editor.store.getState().document.nodes.find(n => n.id===id && n.type===node.type);
    return !!target && currentUser(owner) && same(pending(target),marker);
  }
  const lookup = useQuery<View | {state:"absent"|"changed"}>({
    queryKey, enabled:!!key && !!fileId && !sending, retry:false, gcTime:0,
    refetchInterval:q => q.state.data?.state==="accepted" && !packet ? false : 1500,
    queryFn:async ({signal}):Promise<View | {state:"absent"|"changed"}> => {
      let view:View;
      try {
        view = await request<View>({url,signal,timeout:10000,params:{projectId}});
      } catch (reason) {
        if (!missing(reason)) throw reason;
        // 查不到请求时先核对真实文件。保留标记的 404 不能开放重试。
        await editor.refreshIfSaved(() => {
          signal.throwIfAborted();
          if (!current()) throw reason;
        });
        if (!packet || !current()) throw reason;
        return {state:packet.revision===editor.revision() ? "absent" : "changed"};
      }
      if (view.requestId!==key || view.fileId!==fileId || view.projectId!==projectId || view.nodeId!==id ||
          !Number.isSafeInteger(view.attempt) || view.attempt<1 || (view.state==="accepted" && !view.taskId)) {
        throw new Error("请求回执与当前节点不匹配");
      }
      if (packet || view.state==="invalidated" || view.state==="expired" ||
          (view.state==="retryable" && view.canvasRevision!==revision)) {
        // 本地未保存或重读失败不能阻止跟踪已受理的任务。
        if (view.state==="accepted" && !revision) return view;
        try {
          await editor.refreshIfSaved(() => {
            signal.throwIfAborted();
            if (!current()) throw new Error("画布已更改");
          });
        } catch (error) {
          if (view.state==="accepted" && current() && !signal.aborted) return view;
          throw error;
        }
        if (packet && current() && view.canvasRevision===editor.revision()) {
          if (view.state==="accepted") void queryClient.invalidateQueries({queryKey:["generationHistory",owner]});
          return {state:"changed"};
        }
      }
      return view;
    },
  });
  const view = lookup.data;
  useEffect(() => {
    if (local && (!packet || view?.state==="changed")) setLocal(undefined);
  },[local,packet,view]);

  async function post(first?:Packet,attempt?:number) {
    if (posting.current || !current() || !revision || revision!==editor.revision() ||
        editor.store.getState().status!=="saved") return;
    posting.current = true;
    setSending(true);
    setMessage("");
    if (first) setLocal(first);
    try {
      await request({method:"POST",timeout:30000,url:first ? "/api/ai/media/tasks" : url+"/retry",
        data:first?.data ?? {...editor.identity(),nodeId:id,attempt}});
    } catch (error) {
      const status = axios.isAxiosError(error) && error.response?.status;
      if (status && status>=400 && status<500 && status!==408 && current()) {
        if (first) setLocal(undefined);
        setMessage(errorText(error));
        if (status===409 || first) await editor.refreshIfSaved(() => {
          if (!current()) throw new Error("画布已更改");
        }).catch(() => undefined);
      }
      // 断网、408 或服务端失败都可能已经登记，交给只读查询恢复。
    } finally {
      if (current()) void queryClient.invalidateQueries({queryKey:["generationRequest",scope]});
      posting.current = false;
      setSending(false);
    }
  }
  function submit(input:Input) {
    if (!revision || !input.revision || !fileId || packet) return;
    const key = crypto.randomUUID();
    const data = {...input,canvasInput:{path,fileId,revision,nodeId:id},projectId,idempotencyKey:key};
    return post({scope,key,previous:marker,revision,data});
  }
  function retry(input:Input) {
    if (packet) {
      const next = {...input,canvasInput:packet.data.canvasInput,projectId,idempotencyKey:packet.key};
      if (hashKey([next])!==hashKey([packet.data])) {
        setLocal(undefined);
        setMessage("输入已变化，请核对后重新生成");
        return;
      }
      return post(packet);
    }
    if (view?.state==="retryable") return post(undefined,view.attempt);
  }
  const allowed = !sending && revision && !lookup.isError && !lookup.isPaused &&
    (packet ? view?.state==="absent" && revision===packet.revision :
      view?.state==="retryable" && revision===view.canvasRevision);
  return {job,key,waiting:view?.state==="waiting",submit,sending,message,setMessage,retry:allowed ? retry : undefined,
    recheck:key && lookup.isError && !sending ? () => void lookup.refetch() : undefined,
    reconnecting:lookup.isError || lookup.isPaused, taskId:view?.state==="accepted" ? view.taskId : undefined};
}
