import { inferMimeType } from "@/components/assetLibrary/assetFormat";
import type { AgentAttachment, AgentMention } from "@/lib/agentTypes";
import {
  cleanTextSource,
  isMarkdownFilename,
  markdownOnlyError,
  uploadPrivateMarkdown,
  validateMarkdownFile,
  type CanvasTextRef,
  type PrivateMarkdownRef,
} from "@/lib/canvasText";
import type { ProjectFiles } from "../canvas/files";
import { uploadExternalMedia } from "../library/upload";

export type Enclosure =
  | { key: string; kind: "media"; name: string; file: File }
  | { key: string; kind: "privateMarkdownFile"; name: string; file: File; uploaded?: PrivateMarkdownRef; text?: string }
  | { key: string; kind: "canvasText"; name: string; source: CanvasTextRef; scopeLabel?: string };

export function localFile(file: File): Enclosure {
  const key = crypto.randomUUID();
  const name = file.name;
  if (!file.size) throw new Error(name + " 为空");
  const mediaMime = inferMimeType(name, file.type);
  if (mediaMime.startsWith("image/") && file.size > 10 * 1024 * 1024) {
    throw new Error("对话图片不能超过 10 MiB，请压缩后重新添加 · " + name);
  }
  if (/^(image|audio|video)\//.test(mediaMime)) {
    return { key, kind: "media", file, name };
  }
  if (!isMarkdownFilename(name)) {
    throw new Error(markdownOnlyError(name));
  }
  const normalizedMime = file.type.split(";")[0].trim().toLowerCase();
  if (normalizedMime && !["text/markdown", "text/x-markdown", "text/plain", "application/octet-stream"].includes(normalizedMime)) {
    throw new Error(markdownOnlyError(name));
  }
  if (file.size > 20 * 1024 * 1024) {
    throw new Error("Markdown 文档超过 20 MiB 上限 · " + name);
  }
  return { key, kind: "privateMarkdownFile", file, name };
}

// 私人 Markdown 走 /api/workspaces/text/attachments（仅本人与助手可读，不先写入共享项目）；
// 画布正文选段直接传 S + UTF-16 range，不重复发送全文；媒体仍沿用素材上传入口。
export async function prepareAttachments(
  files: ProjectFiles, items: Enclosure[], signal: AbortSignal,
  onUploaded?: (item: Extract<Enclosure, { kind: "privateMarkdownFile" }>) => void,
) {
  if (items.length > 20) throw new Error("每条消息最多 20 个附件");
  const attachments: AgentAttachment[] = [];
  const mentions: AgentMention[] = [];
  for (const item of items) {
    signal.throwIfAborted();
    if (item.kind === "canvasText") {
      attachments.push(cleanTextSource(item.source));
      continue;
    }
    if (item.kind === "privateMarkdownFile") {
      if (item.uploaded) {
        attachments.push(cleanTextSource(item.uploaded));
      } else {
        const parsed = await validateMarkdownFile(item.file);
        signal.throwIfAborted();
        const uploaded = await uploadPrivateMarkdown(
          {
            projectId: files.projectId,
            fileName: parsed.fileName,
            mimeType: parsed.mimeType,
            base64: parsed.base64,
          },
          signal,
        );
        onUploaded?.({ ...item, uploaded, text: parsed.text });
        attachments.push(cleanTextSource(uploaded));
      }
      continue;
    }
    const asset = await uploadExternalMedia(files.projectId, item.file, item.key, signal);
    mentions.push({
      id: item.key,
      label: item.name,
      dataType: asset.mediaType.toUpperCase(),
      value: null,
      source: { kind: "asset", assetId: asset.id, scope: "project", projectId: files.projectId, version: asset.version },
    });
  }
  signal.throwIfAborted();
  return { attachments, mentions };
}
