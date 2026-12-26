import axios from "axios";
import { inferMimeType } from "@/components/assetLibrary/assetFormat";
import { getReadableFileExtension, getReadableFileMimeType } from "@/extensions/documentFormats";
import type { AgentAttachment, AgentMention } from "@/lib/agentTypes";
import type { ProjectFiles } from "../canvas/files";
import type { Entry } from "../files/entries";
import { uploadExternalMedia } from "../library/upload";

type Existing = Extract<Entry, { type: "file" }>;
export type Enclosure = { key: string; name: string } & (
  | { file: File; document?: { extension: string; mimeType: string }; shared?: boolean }
  | { entry: Existing }
);

export function localFile(file: File): Enclosure {
  const key = crypto.randomUUID();
  const name = file.name;
  if (!file.size) throw new Error(name + " 为空");
  if (/^(image|audio|video)\//.test(inferMimeType(name, file.type))) return { key, file, name };
  const mimeType = getReadableFileMimeType(name, file.type);
  const extension = getReadableFileExtension(name, file.type);
  if (!mimeType || !extension) throw new Error("不支持的文件格式 · " + name);
  if (file.size > (mimeType === "text/plain" ? 400000 : 100 * 1024 * 1024)) throw new Error("文档过大 · " + name);
  return { key, file, name, document: { mimeType, extension } };
}

export function needsConsent(item: Enclosure) {
  return "file" in item && item.document && !item.shared;
}

async function writeDocument(files: ProjectFiles, path: string, file: File, signal: AbortSignal) {
  for (const folder of ["assets", "assets/chat"]) {
    signal.throwIfAborted();
    try {
      await files.mkdir(folder);
    } catch (error) {
      if (!axios.isAxiosError(error) || error.response?.data?.data?.code !== "EEXIST") throw error;
    }
  }
  try {
    return await files.createBinary(path, file, signal);
  } catch (error) {
    // 上次独占写入成功但回包丢失时，只能复用内容相同的文件。
    if (!axios.isAxiosError(error) || error.response?.data?.data?.code !== "EEXIST") throw error;
    const hash = await crypto.subtle.digest("SHA-256", await file.arrayBuffer());
    const hex = Array.from(new Uint8Array(hash), byte => byte.toString(16).padStart(2, "0")).join("");
    const existing = await files.stat(path, signal);
    if (existing.sha256 !== hex) throw error;
    return existing;
  }
}

// 项目路径走附件协议。私人媒体仅传稳定素材标识，由 Agent 复核权限并读取真实图片。
export async function prepareAttachments(files: ProjectFiles, items: Enclosure[], signal: AbortSignal) {
  if (items.length > 20 || items.some(needsConsent)) throw new Error("请核对附件和文档共享范围");
  const attachments: AgentAttachment[] = [];
  const mentions: AgentMention[] = [];
  for (const item of items) {
    signal.throwIfAborted();
    const { key, name } = item;
    if ("entry" in item) {
      const { path, id, revision } = item.entry;
      const stat = await files.stat(path, signal);
      if (stat.id !== id || stat.revision !== revision) throw new Error("文件已变化，请重新引用 · " + path);
      attachments.push({ name, path, fileId: id, revision, mimeType: getReadableFileMimeType(name) ?? inferMimeType(name, "") });
    } else if (item.document) {
      const path = "assets/chat/" + key + "." + item.document.extension;
      const { id, revision } = await writeDocument(files, path, item.file, signal);
      attachments.push({ name, path, fileId: id, revision, mimeType: item.document.mimeType });
    } else {
      const asset = await uploadExternalMedia(files.projectId, item.file, key, signal);
      mentions.push({
        id: key, label: name, dataType: asset.mediaType.toUpperCase(), value: null,
        source: { kind: "asset", assetId: asset.id, scope: "project", projectId: files.projectId, version: asset.version },
      });
    }
  }
  signal.throwIfAborted();
  return { attachments, mentions };
}
