import axios from "axios";
import { useEffect, useRef, useState } from "react";
import { z } from "zod";
import { queryClient, errorText, useUser, type AuthUser } from "../session";
import { useEditor } from "./editor";
import {
  getCompositionExportJob, cancelCompositionExportJob, reloadDeliveredExportNode, submitCompositionExport,
  type CompositionExportPayload,
} from "./videoEditorExport";

type Settings = Pick<CompositionExportPayload, "aspectRatio" | "keepOriginalAudio" | "clips">;
const unknownResult = "暂时无法确认拼接结果，请按原请求重试";
// 仅保留未确认的请求身份与参数，不保存素材、文件 URL 或可重开的剪辑草稿。
const pending = z.strictObject({
  jobId: z.string().min(1).optional(),
  payload: z.strictObject({
    clips: z.array(z.strictObject({
      nodeId: z.string(), resultId: z.string(), version: z.int().positive(),
      startMs: z.int().nonnegative(), endMs: z.int().positive(),
    })).min(2),
    keepOriginalAudio: z.boolean(), aspectRatio: z.enum(["first","16:9","9:16","1:1"]),
    projectId: z.int().positive(), canvasPath: z.string(), canvasFileId: z.string(),
    canvasRevision: z.string().regex(/^\d+$/), idempotencyKey: z.uuid(),
  }),
});
type Pending = z.infer<typeof pending>;

function recover(key: string) {
  try {
    return pending.safeParse(JSON.parse(sessionStorage.getItem(key) ?? "null")).data;
  } catch {
    return undefined;
  }
}

export function useSpliceJob(close: () => void) {
  const editor = useEditor();
  const { id } = useUser();
  const key = "takeOne.splice." + JSON.stringify([id,editor.files.projectId,editor.fileId,editor.path]);
  const [busy, setBusy] = useState(false);
  const [message, report] = useState("");
  const [error, warn] = useState("");
  const [retry, allowRetry] = useState<Pending>();
  const [running, allowCancel] = useState<Pending>();
  const current = useRef<AbortController>(undefined);

  useEffect(() => {
    const saved = recover(key);
    if (saved && saved.payload.projectId === editor.files.projectId &&
        saved.payload.canvasFileId === editor.fileId && saved.payload.canvasPath === editor.path) {
      if (saved.jobId) void run(saved);
      else { allowRetry(saved); warn(unknownResult); }
    }
    return () => { current.current?.abort(); current.current = undefined; };
  }, [key,editor]);
  useEffect(() => {
    if (!message || busy) return;
    const timer = setTimeout(() => report(""), 5000);
    return () => clearTimeout(timer);
  }, [message,busy]);

  async function run(operation: Settings | Pending, cancel = false) {
    if (current.current && !cancel) return;
    current.current?.abort();
    const controller = current.current = new AbortController();
    const { signal } = controller;
    const active = () => !signal.aborted && queryClient.getQueryData<AuthUser>(["session"])?.id === id;
    setBusy(true);
    allowRetry(undefined);
    allowCancel(undefined);
    report(cancel ? "正在取消…" : "提交中…");
    warn("");
    let attempt: Pending | undefined;
    try {
      if ("payload" in operation) attempt = operation;
      else {
        if (!await editor.flush()) throw new Error("请先处理画布保存问题");
        if (!active()) return;
        const {projectId,path,fileId,revision} = editor.identity();
        attempt = { payload: {
          ...operation, projectId, canvasPath:path, canvasFileId:fileId, canvasRevision:revision,
          idempotencyKey: crypto.randomUUID(),
        }};
        sessionStorage.setItem(key,JSON.stringify(attempt));
      }
      const { payload, jobId } = attempt;
      let job = jobId ? await (cancel ? cancelCompositionExportJob : getCompositionExportJob)(jobId,signal)
        : await submitCompositionExport(payload,signal);
      while (active()) {
        if (job.projectId !== payload.projectId || job.idempotencyKey !== payload.idempotencyKey ||
            !job.id || (attempt.jobId && job.id !== attempt.jobId)) throw new Error("作业身份不匹配");
        if (job.status === "queued" || job.status === "running") {
          if (!attempt.jobId) {
            attempt = { payload, jobId:job.id };
            sessionStorage.setItem(key,JSON.stringify(attempt));
          }
          report(job.status === "queued" ? "排队中…" : "拼接中…");
          allowCancel(attempt);
          await new Promise(resolve => setTimeout(resolve,800));
          if (!active()) return;
          job = await getCompositionExportJob(job.id,signal);
          continue;
        }
        allowCancel(undefined);
        if (job.status === "succeeded") {
          void queryClient.invalidateQueries({queryKey:["generationHistory"]});
          const result = await reloadDeliveredExportNode(editor,job,id);
          if (!active()) return;
          if (!result.exportedNodeId) throw new Error(result.statusMessage || "无法定位该成片，请检查画布版本");
          close();
          editor.locate(result.exportedNodeId);
          report("拼接成功");
        } else if (job.status === "cancelled") report("拼接已取消");
        else throw new Error(job.errorMessage || "拼接失败");
        return;
      }
    } catch (e) {
      if (!active()) return;
      report("");
      if (attempt && axios.isAxiosError(e) && (!e.response || e.response.status >= 500 || e.response.status === 408)) {
        allowRetry(attempt);
        warn(unknownResult);
        return;
      }
      warn(errorText(e));
    } finally {
      if (active()) {
        setBusy(false);
        allowCancel(undefined);
        current.current = undefined;
      }
    }
  }

  useEffect(() => {
    if (!busy && !retry && (message || error)) sessionStorage.removeItem(key);
  }, [busy,retry,message,error,key]);

  return {
    submit:(settings: Settings) => void run(settings),
    cancel:running ? () => void run(running,true) : undefined,
    retry:retry ? () => void run(retry) : undefined,
    dismiss:() => warn(""),
    busy:busy || !!retry, message, error,
  };
}
