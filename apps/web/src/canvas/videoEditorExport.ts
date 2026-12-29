import { queryClient, request, type AuthUser } from "../session";
import type { CanvasEditor } from "./editor";

export type CompositionJobStatus = "queued" | "running" | "succeeded" | "failed" | "cancelled";

export type CompositionJobResult = {
  assetId?: string;
  exportedNodeId?: string;
  canvasRevision?: string;
  canvasPath?: string;
  canvasFileId?: string;
  durationMs?: number;
  width?: number;
  height?: number;
  fps?: number;
  format?: string;
  sizeBytes?: number;
  hasThumbnail?: boolean;
};

export type CompositionJobView = {
  id: string;
  projectId: number;
  createdBy?: number;
  status: CompositionJobStatus;
  errorCode?: string | null;
  errorMessage?: string | null;
  idempotencyKey?: string | null;
  outputAssetId?: string | null;
  result?: CompositionJobResult | null;
  createdAt?: string;
  startedAt?: string | null;
  finishedAt?: string | null;
  replayed?: boolean;
};

export type CompositionExportPayload = {
  idempotencyKey: string;
  projectId: number;
  canvasPath: string;
  canvasFileId: string;
  canvasRevision: string;
  clips: { nodeId: string; resultId: string; version: number; startMs: number; endMs: number }[];
  keepOriginalAudio: boolean;
  aspectRatio: "first" | "16:9" | "9:16" | "1:1";
};

export function submitCompositionExport(payload: CompositionExportPayload, signal?: AbortSignal) {
  const { idempotencyKey, ...data } = payload;
  return request<CompositionJobView>({
    method: "POST", url: "/api/compositions", headers: { "Idempotency-Key": idempotencyKey }, data, signal,
  });
}

export function getCompositionExportJob(jobId: string, signal?: AbortSignal) {
  return request<CompositionJobView>({
    method: "GET",
    url: "/api/compositions/" + encodeURIComponent(jobId),
    signal,
  });
}

export function cancelCompositionExportJob(jobId: string, signal?: AbortSignal) {
  return request<CompositionJobView>({
    method: "POST",
    url: "/api/compositions/" + encodeURIComponent(jobId) + "/cancel",
    signal,
  });
}

// 作业完成后只接受对应文件中的交付，不覆盖本地编辑或复活已删除的节点。
export async function reloadDeliveredExportNode(
  editor: CanvasEditor, job: CompositionJobView, expectedUserId: number,
): Promise<{ exportedNodeId?: string; statusMessage?: string }> {
  const { result } = job;
  const active = () => queryClient.getQueryData<AuthUser>(["session"])?.id === expectedUserId;
  if (!active() || job.status !== "succeeded" || !result?.exportedNodeId || !result.canvasRevision ||
      job.projectId !== editor.files.projectId || result.canvasFileId !== editor.fileId || result.canvasPath !== editor.path) return {};
  await editor.refreshIfSaved();
  if (!active()) return {};
  const { document, status } = editor.store.getState();
  if (status !== "saved" || BigInt(editor.revision()) < BigInt(result.canvasRevision)) {
    return { statusMessage: "成片已保存到历史。请先保存本地修改，再刷新画布。" };
  }
  const node = document.nodes.find(n => n.id === result.exportedNodeId && n.type === "videoNode" &&
    n.data?.exportJobId === job.id && n.data.origin === "composed");
  return node ? { exportedNodeId: node.id } : { statusMessage: "原节点已移除或替换，成片仍可从历史下载。" };
}
