import axios from "axios";

export type ComfyUiTaskStatus = "pending" | "submitting" | "running" | "completed" | "failed" | "cancelled";
export type ComfyUiTaskSource = "canvas" | "agent" | "dry_run";
export type ComfyUiCancelState = "requested" | "confirmed" | "uncertain" | null;

export interface ComfyUiTaskPreviewResult {
  promptId?: string;
  mediaType?: string;
  mimeType?: string;
  fileName?: string;
  dataUrl?: string;
  byteSize?: number;
}

export interface ComfyUiTaskItem {
  id: string;
  userId: number;
  projectId: number | null;
  mediaType: "image" | "video" | "audio";
  providerId: string;
  modelId: string;
  comfyuiInstanceId: string | null;
  serviceKey: string | null;
  workflowId: string | null;
  workflowName: string | null;
  workflowVersionId: string | null;
  workflowVersionNumber: number | null;
  taskSource: ComfyUiTaskSource;
  status: ComfyUiTaskStatus;
  progress: number;
  externalTaskId: string | null;
  errorMessage: string | null;
  cancelState: ComfyUiCancelState;
  cancelMessage: string | null;
  resultFiles: string[] | null;
  previewResult: ComfyUiTaskPreviewResult | null;
  promptPreview: string;
  canCancel: boolean;
  queueAheadCount: number;
  createdAt: string | null;
  updatedAt: string | null;
  completedAt: string | null;
}

interface ApiEnvelope<T> {
  code: number;
  data: T;
  message?: string;
}

function unwrap<T>(payload: ApiEnvelope<T>, fallback: string): T {
  if (!payload || payload.code !== 200) {
    throw new Error(payload?.message || fallback);
  }
  return payload.data;
}

export async function listComfyUiInstanceTasks(instanceId: string, limit = 30): Promise<ComfyUiTaskItem[]> {
  const res = await axios.get<ApiEnvelope<ComfyUiTaskItem[]>>(
    `/api/comfyui/instances/${encodeURIComponent(instanceId)}/tasks`,
    { params: { limit } },
  );
  return unwrap(res.data, "读取实例任务队列失败") ?? [];
}

export async function getComfyUiTask(taskId: string): Promise<ComfyUiTaskItem> {
  const res = await axios.get<ApiEnvelope<ComfyUiTaskItem>>(
    `/api/comfyui/tasks/${encodeURIComponent(taskId)}`,
  );
  return unwrap(res.data, "读取任务详情失败");
}

export async function cancelComfyUiTask(taskId: string): Promise<ComfyUiTaskItem> {
  const res = await axios.post<ApiEnvelope<ComfyUiTaskItem>>(
    `/api/comfyui/tasks/${encodeURIComponent(taskId)}/cancel`,
    {},
  );
  return unwrap(res.data, "取消任务失败");
}

export function isComfyUiTaskActive(status: string | null | undefined): boolean {
  return status === "pending" || status === "submitting" || status === "running";
}

export function getComfyUiTaskStatusMeta(status: string | null | undefined): {
  label: string;
  type: "info" | "warning" | "primary" | "success" | "danger";
} {
  switch (status) {
    case "pending":
      return { label: "排队中", type: "info" };
    case "submitting":
      return { label: "提交中", type: "warning" };
    case "running":
      return { label: "生成中", type: "primary" };
    case "completed":
      return { label: "已完成", type: "success" };
    case "failed":
      return { label: "失败", type: "danger" };
    case "cancelled":
      return { label: "已取消", type: "info" };
    default:
      return { label: status || "未知", type: "info" };
  }
}

export function getComfyUiTaskSourceLabel(source: string | null | undefined): string {
  switch (source) {
    case "agent":
      return "助手";
    case "dry_run":
      return "试运行";
    case "canvas":
    default:
      return "画布";
  }
}

export function formatTaskVersionBadge(
  task: Pick<ComfyUiTaskItem, "workflowVersionNumber" | "workflowVersionId" | "taskSource">,
): string {
  if (task.workflowVersionNumber && task.workflowVersionNumber > 0) {
    return `v${task.workflowVersionNumber}`;
  }
  return task.taskSource === "dry_run" ? "草稿" : "-";
}

export function summarizeCancelFeedback(
  task: Pick<ComfyUiTaskItem, "status" | "cancelState" | "cancelMessage">,
): { kind: "success" | "warning" | "info"; message: string } {
  if (task.status === "cancelled" || task.cancelState === "confirmed") {
    return {
      kind: "success",
      message: task.cancelMessage || "任务已取消",
    };
  }
  if (task.cancelState === "uncertain") {
    return {
      kind: "warning",
      message: task.cancelMessage || "无法确认 ComfyUI 已停止远端任务，请稍后刷新查看真实状态",
    };
  }
  if (task.cancelState === "requested") {
    return {
      kind: "info",
      message: task.cancelMessage || "已提交取消请求，正在等待 ComfyUI 确认",
    };
  }
  return {
    kind: "info",
    message: task.cancelMessage || `任务当前状态：${getComfyUiTaskStatusMeta(task.status).label}`,
  };
}
