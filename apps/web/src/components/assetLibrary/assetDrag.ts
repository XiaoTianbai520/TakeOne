/**
 * 素材卡片拖入画布的跨组件载荷。
 * 与旧文件树使用的 application/toonflow-asset（工作区路径）不同：
 * 素材库卡片只携带素材 ID 与作用域，由画布在落点处按当前作用域换取内容，避免把个人素材路径带进项目。
 */
export const ASSET_LIBRARY_DRAG_TYPE = "application/toonflow-library-asset";

export interface AssetDragPayload {
  id: string;
  name: string;
  mimeType: string;
  mediaType: string;
  /** 缺失表示旧版载荷，按个人素材处理（加入项目画布前必须确认独立副本）。 */
  scope?: "personal" | "project";
  projectId?: number | null;
}

export interface AssetDragTransfer {
  setData(type: string, value: string): void;
  getData(type: string): string;
}

export function writeAssetDragPayload(
  transfer: Pick<AssetDragTransfer, "setData">,
  payload: AssetDragPayload,
): void {
  const body: Record<string, unknown> = {
    id: payload.id,
    name: payload.name,
    mimeType: payload.mimeType,
    mediaType: payload.mediaType,
  };
  if (payload.scope === "personal" || payload.scope === "project") body.scope = payload.scope;
  if (payload.projectId === null || (typeof payload.projectId === "number" && Number.isSafeInteger(payload.projectId) && payload.projectId > 0)) {
    body.projectId = payload.projectId;
  }
  transfer.setData(ASSET_LIBRARY_DRAG_TYPE, JSON.stringify(body));
}

/** 读取外部或损坏载荷时返回 null，不抛出异常；非法作用域与项目 ID 被忽略。 */
export function readAssetDragPayload(
  transfer: Pick<AssetDragTransfer, "getData"> | null | undefined,
): AssetDragPayload | null {
  if (!transfer) return null;
  let raw = "";
  try {
    raw = transfer.getData(ASSET_LIBRARY_DRAG_TYPE) ?? "";
  } catch {
    return null;
  }
  if (!raw) return null;
  try {
    const parsed: unknown = JSON.parse(raw);
    if (!parsed || typeof parsed !== "object") return null;
    const record = parsed as Record<string, unknown>;
    if (
      typeof record.id !== "string" ||
      !record.id ||
      typeof record.name !== "string" ||
      !record.name ||
      typeof record.mimeType !== "string" ||
      typeof record.mediaType !== "string"
    ) {
      return null;
    }
    const payload: AssetDragPayload = {
      id: record.id,
      name: record.name,
      mimeType: record.mimeType,
      mediaType: record.mediaType,
    };
    if (record.scope === "personal" || record.scope === "project") payload.scope = record.scope;
    if (
      record.projectId === null ||
      (typeof record.projectId === "number" && Number.isSafeInteger(record.projectId) && record.projectId > 0)
    ) {
      payload.projectId = record.projectId;
    }
    return payload;
  } catch {
    return null;
  }
}
