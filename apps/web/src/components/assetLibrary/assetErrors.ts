/**
 * 素材库错误识别与用户可读提示。
 * 后端错误响应：HTTP 状态码 + `{ code: <status>, message, data: { code: "VERSION_CONFLICT" | ... } }`。
 */

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null;
}

function serverMessage(error: unknown): string {
  if (!isRecord(error)) return "";
  const response = error.response;
  if (!isRecord(response)) return "";
  const data = response.data;
  if (!isRecord(data)) return "";
  return typeof data.message === "string" ? data.message.trim() : "";
}

/** 服务端业务/错误码（`data.data.code` 或传输层 name）。 */
export function assetErrorCode(error: unknown): string | null {
  if (!isRecord(error)) return null;
  const response = error.response;
  if (isRecord(response) && isRecord(response.data) && isRecord(response.data.data)) {
    const code = response.data.data.code;
    if (typeof code === "string" && code.length > 0) return code;
  }
  if (typeof error.name === "string" && error.name === "UploadTransportError") return "UPLOAD_TRANSPORT";
  return null;
}

/** HTTP 状态码或传输层状态。 */
export function assetErrorStatus(error: unknown): number | null {
  if (!isRecord(error)) return null;
  if (typeof error.status === "number" && error.status > 0) return error.status;
  const response = error.response;
  if (isRecord(response) && typeof response.status === "number") return response.status;
  return null;
}

/** 悲观锁冲突（PATCH/DELETE 携带的 expectedVersion 已过期）。 */
export function isAssetConflictError(error: unknown): boolean {
  return assetErrorCode(error) === "VERSION_CONFLICT";
}

/** 存储预签名地址过期 / 被拒绝（403），可续签或重试。 */
export function isPresignExpiredError(error: unknown): boolean {
  return assetErrorStatus(error) === 403;
}

/** 把任意异常转成适合展示给用户的一句中文。 */
export function describeAssetError(error: unknown, fallback: string): string {
  const code = assetErrorCode(error);
  if (code === "VERSION_CONFLICT") return "素材已被其他操作更新，请刷新后重试";
  if (code === "ASSET_IN_USE") return "该素材正被进行中的任务使用，暂时无法删除";
  if (code === "DELETE_CONFIRMATION_INVALID" || code === "DELETE_CONFIRMATION_EXPIRED" || code === "DELETE_CONFIRMATION_CONSUMED" || code === "DELETE_CONFIRMATION_CANCELLED") {
    return "删除确认已失效，请重新确认删除影响后再试";
  }
  if (code === "UPLOAD_EXPIRED") return "上传会话已过期，请重新上传";
  if (code === "UPLOAD_SIZE_MISMATCH") return "文件大小与上传会话不一致，请重新选择文件";
  if (code === "CONTENT_TYPE_MISMATCH" || code === "UNSUPPORTED_FILE_TYPE") {
    return "仅支持图片、音视频与文本类文件，且文件内容需与扩展名一致";
  }
  if (code === "IDEMPOTENCY_CONFLICT") return "上传请求与之前不一致，请重新上传";
  if (code === "IDEMPOTENCY_KEY_CONFLICT") return "本次操作编号已失效，请重试";
  if (code === "IDEMPOTENCY_KEY_REQUIRED" || code === "INVALID_IDEMPOTENCY_KEY") {
    return "缺少有效的操作编号，请重新打开确认窗口";
  }
  if (code === "SOURCE_UNAVAILABLE") return "原件暂不可用，当前副本保持不变，请稍后重试";
  if (code === "SOURCE_VERSION_CONFLICT") return "原件在你确认期间已更新，请刷新后重新确认";
  if (code === "COPY_TARGET_GONE") return "目标副本已不存在，请刷新素材列表后重试";
  if (code === "NOT_A_COPY") return "只有项目中的复制副本才能从原件主动更新";
  if (code === "INVALID_VERSION") return "素材版本已变化，请刷新后重试";
  if (code === "TARGET_PROJECT_REQUIRED") return serverMessage(error) || "请先选择可写入的目标项目";
  if (code === "INVALID_TARGET_PROJECT") return serverMessage(error) || "目标项目不可用，请重新选择";
  const message = serverMessage(error);
  if (message) return message;
  if (isRecord(error) && error.isAxiosError === true && !isRecord(error.response)) {
    return "网络异常，请检查网络连接后重试";
  }
  if (error instanceof Error && error.message.trim()) return error.message.trim();
  return fallback;
}
