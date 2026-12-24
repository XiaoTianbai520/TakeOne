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
  scope: "personal" | "project";
  projectId: number | null;
}

export interface AssetDragTransfer {
  setData(type: string, value: string): void;
  getData(type: string): string;
}

export function writeAssetDragPayload(
  transfer: Pick<AssetDragTransfer, "setData">,
  payload: AssetDragPayload,
): void {
  const { id, name, mimeType, mediaType, scope, projectId } = payload;
  transfer.setData(ASSET_LIBRARY_DRAG_TYPE, JSON.stringify({ id, name, mimeType, mediaType, scope, projectId }));
}

/** 读取外部或损坏载荷时返回 null，不抛出异常；拒绝不匹配的作用域和项目 ID。 */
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
    const { scope, projectId } = record;
    if (scope !== "personal" && scope !== "project") return null;
    if (scope === "personal" ? projectId !== null : typeof projectId !== "number" || !Number.isSafeInteger(projectId) || projectId <= 0) return null;
    return {
      id: record.id,
      name: record.name,
      mimeType: record.mimeType,
      mediaType: record.mediaType,
      scope,
      projectId: projectId as number | null,
    };
  } catch {
    return null;
  }
}
