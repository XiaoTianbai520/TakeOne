import { v4 } from "uuid";
import axios from "axios";
import { ElMessage } from "element-plus";
import type { useVueFlow } from "@vue-flow/core";
import { uploadNodeFile } from "@/nodes/nodeCore/workspaceFiles";
import type { NodeOutput } from "@/nodes/nodeCore/values";
import useWorkspaceFiles from "@/lib/workspaceFiles";
import { assetRawUrl, copyAssetToProject, prepareShare, type SharePlan } from "@/components/assetLibrary/api";
import { ASSET_LIBRARY_DRAG_TYPE, readAssetDragPayload, type AssetDragPayload } from "@/components/assetLibrary/assetDrag";
import { resolveAssetAdd } from "@/components/assetLibrary/assetReuse";

const assetDragType = "application/toonflow-asset";
const fileMimeTypes: Record<string, string> = {
  png: "image/png", jpg: "image/jpeg", jpeg: "image/jpeg", webp: "image/webp", gif: "image/gif",
  avif: "image/avif", apng: "image/apng", bmp: "image/bmp", svg: "image/svg+xml", ico: "image/x-icon",
  mp4: "video/mp4", m4v: "video/mp4", webm: "video/webm", mov: "video/quicktime", mkv: "video/x-matroska", avi: "video/x-msvideo",
  mp3: "audio/mpeg", wav: "audio/wav", ogg: "audio/ogg", opus: "audio/ogg", flac: "audio/flac", m4a: "audio/mp4", aac: "audio/aac",
  txt: "text/plain", md: "text/markdown", markdown: "text/markdown", csv: "text/csv", log: "text/plain",
  json: "application/json", xml: "application/xml", html: "text/html", css: "text/css", js: "text/javascript", ndjson: "application/x-ndjson",
};

const mediaExtensions: Record<string, string> = {
  "image/png": "png", "image/jpeg": "jpg", "image/webp": "webp", "image/gif": "gif", "image/avif": "avif",
  "image/apng": "apng", "image/bmp": "bmp", "image/svg+xml": "svg", "image/x-icon": "ico",
  "audio/mpeg": "mp3", "audio/wav": "wav", "audio/ogg": "ogg", "audio/mp4": "m4a", "audio/aac": "aac", "audio/flac": "flac",
  "video/mp4": "mp4", "video/webm": "webm", "video/quicktime": "mov", "video/x-matroska": "mkv", "video/x-msvideo": "avi",
};

function inferredMediaType(file: File) {
  const type = file.type.split(";")[0]?.trim().toLowerCase() ?? "";
  if (/^(image|audio|video)\//.test(type)) return type;
  const extension = file.name.split(".").pop()?.toLowerCase() ?? "";
  return fileMimeTypes[extension] ?? "";
}

function clipboardMediaName(type: string, index: number) {
  const extension = mediaExtensions[type] ?? (type.split("/")[1]?.replace(/[^a-z0-9]/gi, "") || "bin");
  return "pasted-media-" + Date.now() + "-" + (index + 1) + "." + extension;
}

export function createClipboardMediaFile(blob: Blob, index = 0) {
  const file = blob instanceof File ? blob : undefined;
  const type = (file && inferredMediaType(file)) || (/^(image|audio|video)\//.test(blob.type) ? blob.type : "application/octet-stream");
  return new File([blob], clipboardMediaName(type, index), { type });
}

export function getClipboardMediaFiles(event: ClipboardEvent) {
  const transfer = event.clipboardData;
  if (!transfer) return [];
  const files: File[] = [];
  for (const item of transfer.items) {
    if (item.kind !== "file") continue;
    const file = item.getAsFile();
    if (file && inferredMediaType(file)) files.push(file);
  }
  if (!files.length) files.push(...Array.from(transfer.files).filter(file => !!inferredMediaType(file)));
  return files.map((file, index) => createClipboardMediaFile(file, index));
}

export function startAssetDrag(event: DragEvent, entry: { type: string; path: string }) {
  if (entry.type !== "file" || !event.dataTransfer) return;
  event.dataTransfer.effectAllowed = "copy";
  event.dataTransfer.setData(assetDragType, entry.path);
}

export function isCanvasFileDrag(event: DragEvent) {
  return (
    event.dataTransfer?.types.some(
      type => type === assetDragType || type === ASSET_LIBRARY_DRAG_TYPE || type === "Files",
    ) ?? false
  );
}

/** 节点与素材库的稳定关联：只记录素材 ID，不保存临时链接或个人路径。 */
export type CanvasNodeProvenance = { kind: "asset-library"; assetId: string; scope: "project" };

export type CanvasFileContext = {
  directory: string;
  availableNodes: { type: string }[];
  signal: AbortSignal;
  flow: Pick<ReturnType<typeof useVueFlow>, "addNodes" | "screenToFlowCoordinate">;
  /** 当前打开的项目；个人素材必须复制到该项目后才能进入画布。 */
  activeProjectId?: number | null;
  /** 个人素材复制前的确认；返回 false 时中止，不产生副本、节点或上传。 */
  confirmCopy?: (plan: SharePlan, projectId: number) => Promise<boolean>;
  /** 导入完成时需要写入新节点的素材来源。 */
  provenance?: CanvasNodeProvenance;
};

async function addLibraryAsset(asset: AssetDragPayload, position: { x: number; y: number }, context: CanvasFileContext): Promise<boolean> {
  const { signal } = context;
  try {
    signal.throwIfAborted();
    const plan = resolveAssetAdd(asset, context.activeProjectId);
    if (plan.mode === "blocked") {
      showError(new Error(plan.reason));
      return false;
    }
    let assetId: string;
    if (plan.mode === "copy") {
      if (!context.confirmCopy) return false;
      const share = await prepareShare(asset.id, plan.targetProjectId, signal);
      signal.throwIfAborted();
      if (!(await context.confirmCopy(share, plan.targetProjectId))) return false;
      signal.throwIfAborted();
      // 先在目标项目生成独立副本；服务端校验素材授权与项目成员身份，取消或失败都不会读取个人原件。
      const copied = await copyAssetToProject(asset.id, plan.targetProjectId, share.token);
      assetId = copied.id;
    } else {
      assetId = plan.assetId;
    }
    signal.throwIfAborted();
    const { data } = await axios.get<Blob>(assetRawUrl(assetId), { responseType: "blob", signal });
    signal.throwIfAborted();
    const type = asset.mimeType || data.type || "application/octet-stream";
    const file = new File([data], asset.name, { type });
    return await importFilesWithResult([file], position, {
      ...context,
      provenance: { kind: "asset-library", assetId, scope: "project" },
    });
  } catch (error) {
    if (!signal.aborted) showError(error);
    return false;
  }
}

/** 从两库点击「加入画布」或拖放到指定位置：个人素材先确认复制，项目素材按稳定 ID 引用。 */
export function addLibraryAssetToCanvas(asset: AssetDragPayload, position: { x: number; y: number }, context: CanvasFileContext): Promise<boolean> {
  return addLibraryAsset(asset, position, context);
}

export async function dropCanvasFiles(event: DragEvent, context: CanvasFileContext) {
  const transfer = event.dataTransfer;
  if (!transfer) return;
  const path = transfer.getData(assetDragType);
  const libraryAsset = path ? null : readAssetDragPayload(transfer);
  let droppedFiles = Array.from(transfer.files);
  const { signal, flow } = context;
  const position = flow.screenToFlowCoordinate({ x: event.clientX, y: event.clientY });
  try {
    signal.throwIfAborted();
    if (path) {
      const { data } = await axios.get<Blob>("/api/assets/read", { params: { path }, responseType: "blob", signal });
      droppedFiles = [new File([data], path.split("/").pop()!, { type: data.type })];
    } else if (libraryAsset) {
      // 素材库卡片只有素材 ID：个人素材先确认复制为项目副本，项目素材按稳定 ID 读取；避免把个人素材路径写进项目。
      await addLibraryAsset(libraryAsset, position, context);
      return;
    }
    await importCanvasFiles(droppedFiles, position, context);
  } catch (error) {
    if (!signal.aborted) showError(error);
  }
}

/** 导入文件并生成节点；历史批次调用方只关心完成，不消费返回值。 */
export async function importCanvasFiles(droppedFiles: File[], position: { x: number; y: number }, context: CanvasFileContext): Promise<void> {
  await importFilesWithResult(droppedFiles, position, context);
}

async function importFilesWithResult(droppedFiles: File[], position: { x: number; y: number }, context: CanvasFileContext): Promise<boolean> {
  const { signal, flow, availableNodes } = context;
  const files = useWorkspaceFiles(context.directory);
  let placed = 0;
  let failed = 0;
  for (const [index, file] of droppedFiles.entries()) {
    if (signal.aborted) break;
    const id = v4();
    let copiedPath: string | undefined;
    try {
      const fileType = file.type.split(";")[0]!.trim().toLowerCase();
      const extension = file.name.split(".").pop()!.toLowerCase();
      const mimeType = !fileType || fileType === "application/octet-stream" ? fileMimeTypes[extension] ?? fileType : fileType;
      const kind = mimeType.startsWith("image/") ? "image" : mimeType.startsWith("audio/") ? "audio" : mimeType.startsWith("video/") ? "video"
        : mimeType.startsWith("text/") || /^application\/(json|xml|javascript|x-ndjson)$/.test(mimeType) ? "text" : undefined;
      if (!kind) throw new Error(`${file.name}：该文件类型暂不支持导入画布`);
      const type = `${kind}Node`;
      if (!availableNodes.some(node => node.type === type)) throw new Error(`${file.name}：对应的内置节点不可用`);
      let output: NodeOutput | undefined;
      let textSnapshot: string | undefined;
      if (kind === "text") {
        textSnapshot = await file.text();
      } else {
        copiedPath = await uploadNodeFile(files, id, file);
        output = { dataType: kind === "image" ? "IMAGE" : kind === "audio" ? "AUDIO" : "VIDEO", value: { url: copiedPath, mimeType } };
      }
      signal.throwIfAborted();
      flow.addNodes({ id, type, position: { x: position.x + index * 32, y: position.y + index * 32 },
        data: {
          ...(kind === "text" ? { label: file.name, textSnapshot } : { label: file.name, outputs: { [kind]: output } }),
          ...(context.provenance ? { provenance: context.provenance } : {}),
        } });
      placed += 1;
    } catch (error) {
      failed += 1;
      if (copiedPath) await files.remove(copiedPath).catch(showError);
      if (!signal.aborted) showError(error);
    }
  }
  return placed > 0 && failed === 0;
}

function showError(error: unknown) {
  ElMessage.error(axios.isAxiosError<{ message: string }>(error) ? error.response?.data.message || error.message : error instanceof Error ? error.message : "文件导入失败");
}
