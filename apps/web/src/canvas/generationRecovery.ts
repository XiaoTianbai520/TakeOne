import { hashKey, useQuery } from "@tanstack/react-query";
import type { CanvasEditor } from "./editor";
import { useCanvas, useEditor } from "./editor";
import { useUser } from "../session";

export type GenerationInput = Record<string, unknown>;
export type Recovery = {
  key:string;
  original?:object;
  send:(data:object, revision?:string)=>void;
  withdraw:(revision:string)=>void;
};

export function submission(editor:CanvasEditor, nodeId:string, idempotencyKey:string, input:GenerationInput) {
  const { projectId, path, fileId, revision } = editor.identity();
  return { ...input, canvasInput: { path, fileId, revision, nodeId }, projectId, idempotencyKey };
}

export function receiptKey(editor:CanvasEditor, owner:number, nodeId:string, key:string) {
  return "TakeOne:submission:" + JSON.stringify([owner,editor.files.projectId,editor.fileId,editor.path,nodeId,key]);
}

// hashKey 只负责规范化对象键。仅向本标签页写入画布版本与 SHA-256，不保存提示词或参考路径。
async function digest(data:object) {
  const bytes = new TextEncoder().encode(hashKey([data]));
  const result = new Uint8Array(await crypto.subtle.digest("SHA-256",bytes));
  return Array.from(result,byte => byte.toString(16).padStart(2,"0")).join("");
}

export async function remember(key:string, data:ReturnType<typeof submission>) {
  try {
    const receipt = {revision:data.canvasInput.revision,digest:await digest(data)};
    sessionStorage.setItem(key,JSON.stringify(receipt));
  } catch {
    // 浏览器限制存储时仍可在内存中按原包重试。
  }
}

export function forget(key:string) {
  try { sessionStorage.removeItem(key); } catch { /* 本标签页禁止存储。 */ }
}

export function useGenerationRecovery(nodeId:string, recovery?:Recovery, input?:GenerationInput) {
  const editor = useEditor();
  const {id:owner} = useUser();
  const revision = useCanvas(state => state.status === "saved" ? editor.revision() : null);
  const name = recovery && receiptKey(editor,owner,nodeId,recovery.key);
  const candidate = recovery && !recovery.original && revision && input
    ? submission(editor,nodeId,recovery.key,input) : undefined;
  const check = useQuery({
    queryKey:["generationRecovery",name,candidate],
    enabled:!!candidate,
    gcTime:0,
    retry:false,
    queryFn:async () => {
      const receipt = JSON.parse(sessionStorage.getItem(name!) ?? "null");
      if (!receipt) return "本标签页没有原请求的校验记录";
      if (receipt.revision !== revision) return "画布版本已变化";
      return receipt.digest === await digest(candidate!) ? "" : "模型或输入与原请求不一致";
    },
  });
  if (!recovery) return {};
  const {original,send} = recovery;
  if (original) return {retry:()=>send(original)};
  if (candidate && revision && check.data === "") return {retry:()=>send(candidate,revision)};
  const reason = check.isError ? "无法校验原请求" : check.data;
  return {
    withdraw:revision && (reason || !input) ? () => recovery.withdraw(revision) : undefined,
    warning:reason ? reason + "，无法重试。请核对生成历史，确认未受理后可撤回。" : "",
  };
}
