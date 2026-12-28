import { request } from "@/session";
import { isWorkspaceRevisionConflict } from "./workspaceFileClient";

const BASE = "/api/workspaces/text";

export type CanvasRef = {
  projectId: number;
  path: string;
  fileId: string;
  revision: string;
};

export type CanvasReadRef = {
  projectId: number;
  path: string;
  fileId: string;
  revision?: string;
};

export type TextRange = {
  start: number;
  end: number;
};

export type CanvasTextRef = {
  kind: "canvasText";
  canvas: CanvasRef;
  nodeId: string;
  fileId: string;
  revision: string;
  range?: TextRange;
};

export type CanvasTextReadInput = {
  kind: "canvasText";
  canvas: CanvasReadRef;
  nodeId: string;
  fileId?: string;
  revision?: string;
  range?: TextRange;
};

export type PrivateMarkdownRef = {
  kind: "privateMarkdown";
  projectId: number;
  attachmentId: string;
  revision: string;
  range?: TextRange;
};

export type PrivateMarkdownReadInput = {
  kind: "privateMarkdown";
  projectId: number;
  attachmentId: string;
  revision?: string;
  range?: TextRange;
};

export type TextSourceRef = CanvasTextRef | PrivateMarkdownRef;
export type TextReadInput = CanvasTextReadInput | PrivateMarkdownReadInput;

export type TextReadResult<T extends TextSourceRef = TextSourceRef> = {
  source: T;
  text: string;
};

export type TextSaveInput =
  | { canvas: CanvasRef; nodeId: string; text: string }
  | { canvas: CanvasRef; nodeId: string; fileId: string; revision: string; text: string; range?: TextRange };

export type TextPosition = { x: number; y: number };

export type TextCopyInput = {
  source: CanvasTextRef;
  canvas: CanvasRef;
  label: string;
  position: TextPosition;
};

export type TextImportInput = {
  canvas: CanvasRef;
  fileName: string;
  mimeType: "text/markdown";
  base64: string;
  position: TextPosition;
};

export type TextImportResult = {
  source: CanvasTextRef;
  original: { path: string; fileId: string; revision: string };
};

export type PrivateMarkdownUploadInput = {
  projectId: number;
  fileName: string;
  mimeType: "text/markdown";
  base64: string;
};

export type TextSharePrepareInput = {
  source: TextSourceRef;
  canvas: CanvasRef;
  label: string;
  position: TextPosition;
};

export type TextShareMember = string | { userId?: number; username: string; nickname?: string; role?: string; joinedAt?: string };

export type TextSharePlan = {
  token: string;
  expiresAt: string;
  projectName: string;
  members: TextShareMember[];
  source: TextSourceRef;
  text: string;
  canvas: CanvasRef;
  label: string;
  position: TextPosition;
};

const MAX_MARKDOWN_BYTES = 20 * 1024 * 1024;
const ALLOWED_MARKDOWN_MIMES = new Set(["", "text/markdown", "text/x-markdown", "text/plain", "application/octet-stream"]);

function isHighSurrogate(code: number) {
  return code >= 0xd800 && code <= 0xdbff;
}

function isLowSurrogate(code: number) {
  return code >= 0xdc00 && code <= 0xdfff;
}

export function validateTextRange(text: string, range: TextRange): TextRange {
  const { start, end } = range;
  if (!Number.isSafeInteger(start) || !Number.isSafeInteger(end) || start < 0 || end <= start || end > text.length) {
    throw new Error("选段范围无效");
  }
  if (isLowSurrogate(text.charCodeAt(start)) || isHighSurrogate(text.charCodeAt(end - 1))) {
    throw new Error("选段范围不能切开字符代理对");
  }
  return { start, end };
}

export function isMarkdownFilename(name: string) {
  const base = name.split(/[\\/]/).pop()?.trim() ?? "";
  return /\.(?:md|markdown)$/i.test(base) && !base.startsWith(".");
}

export function markdownOnlyError(name: string) {
  return `仅支持 Markdown 文档（.md / .markdown），不自动转换；图片、视频和音频不受影响：${name}`;
}

export function encodeBytesToBase64(bytes: Uint8Array): string {
  const chunkSize = 0x8000;
  let binary = "";
  for (let offset = 0; offset < bytes.length; offset += chunkSize) {
    const slice = bytes.subarray(offset, offset + chunkSize);
    binary += String.fromCharCode(...slice);
  }
  return btoa(binary);
}

export async function validateMarkdownFile(file: File): Promise<{ fileName: string; mimeType: "text/markdown"; base64: string; text: string }> {
  const fileName = file.name.split(/[\\/]/).pop()?.trim() ?? "";
  if (!fileName || !isMarkdownFilename(fileName)) {
    throw new Error(markdownOnlyError(file.name));
  }
  const normalizedMime = file.type.split(";")[0].trim().toLowerCase();
  if (!ALLOWED_MARKDOWN_MIMES.has(normalizedMime)) {
    throw new Error(markdownOnlyError(file.name));
  }
  if (file.size > MAX_MARKDOWN_BYTES) {
    throw new Error(`Markdown 文档超过 20 MiB 上限：${fileName}`);
  }
  const buffer = await file.arrayBuffer();
  const bytes = new Uint8Array(buffer);
  if (bytes.length >= 4 && bytes[0] === 0x25 && bytes[1] === 0x50 && bytes[2] === 0x44 && bytes[3] === 0x46) {
    throw new Error(markdownOnlyError(fileName));
  }
  if (bytes.length >= 4 && bytes[0] === 0x50 && bytes[1] === 0x4b && (bytes[2] === 0x03 || bytes[2] === 0x05)) {
    throw new Error(markdownOnlyError(fileName));
  }
  let text: string;
  try {
    text = new TextDecoder("utf-8", { fatal: true }).decode(bytes);
  } catch {
    throw new Error(`仅支持 UTF-8 编码的 Markdown 文档：${fileName}`);
  }
  if (text.includes("\0")) {
    throw new Error(markdownOnlyError(fileName));
  }
  return {
    fileName,
    mimeType: "text/markdown",
    base64: encodeBytesToBase64(bytes),
    text,
  };
}

export function formatShareMembers(members: TextShareMember[]) {
  return members.map(member => (typeof member === "string" ? member : member.nickname || member.username || "")).filter(Boolean);
}

export function nextCanvasCopyPath(paths: string[], currentPath: string) {
  const existing = new Set(paths.map(item => item.toLowerCase()));
  const base = currentPath.replace(/\.json$/i, "");
  let candidate = `${base} 副本.json`;
  for (let i = 2; existing.has(candidate.toLowerCase()); i++) {
    candidate = `${base} 副本 ${i}.json`;
  }
  return candidate;
}

export const isTextVersionConflict = isWorkspaceRevisionConflict;

function cleanCanvasRef(canvas: CanvasRef): CanvasRef {
  return { projectId: canvas.projectId, path: canvas.path, fileId: canvas.fileId, revision: canvas.revision };
}

function cleanCanvasReadRef(canvas: CanvasReadRef): CanvasReadRef {
  const result: CanvasReadRef = { projectId: canvas.projectId, path: canvas.path, fileId: canvas.fileId };
  if (canvas.revision !== undefined) result.revision = canvas.revision;
  return result;
}

function cleanRange(range?: TextRange): TextRange | undefined {
  return range ? { start: range.start, end: range.end } : undefined;
}

export function cleanTextSource(source: TextSourceRef): TextSourceRef {
  const range = cleanRange(source.range);
  if (source.kind === "canvasText") {
    const result: CanvasTextRef = {
      kind: "canvasText",
      canvas: cleanCanvasRef(source.canvas),
      nodeId: source.nodeId,
      fileId: source.fileId,
      revision: source.revision,
    };
    if (range) result.range = range;
    return result;
  }
  const result: PrivateMarkdownRef = {
    kind: "privateMarkdown",
    projectId: source.projectId,
    attachmentId: source.attachmentId,
    revision: source.revision,
  };
  if (range) result.range = range;
  return result;
}

function cleanReadInput(source: TextReadInput): TextReadInput {
  const range = cleanRange(source.range);
  if (source.kind === "canvasText") {
    const result: CanvasTextReadInput = {
      kind: "canvasText",
      canvas: cleanCanvasReadRef(source.canvas),
      nodeId: source.nodeId,
    };
    if (source.fileId !== undefined) result.fileId = source.fileId;
    if (source.revision !== undefined) result.revision = source.revision;
    if (range) result.range = range;
    return result;
  }
  const result: PrivateMarkdownReadInput = {
    kind: "privateMarkdown",
    projectId: source.projectId,
    attachmentId: source.attachmentId,
  };
  if (source.revision !== undefined) result.revision = source.revision;
  if (range) result.range = range;
  return result;
}

export function saveCanvasText(input: TextSaveInput, signal?: AbortSignal) {
  const data: Record<string, unknown> = {
    canvas: cleanCanvasRef(input.canvas),
    nodeId: input.nodeId,
    text: input.text,
  };
  if ("fileId" in input) {
    data.fileId = input.fileId;
    data.revision = input.revision;
    if (input.range) data.range = cleanRange(input.range);
  }
  return request<CanvasTextRef>({ method: "POST", url: `${BASE}/save`, data, signal });
}

export function readCanvasText<T extends TextSourceRef = TextSourceRef>(source: TextReadInput, signal?: AbortSignal) {
  return request<TextReadResult<T>>({ method: "POST", url: `${BASE}/read`, data: cleanReadInput(source), signal });
}

export function duplicateCanvas(canvas: CanvasRef, target: string, signal?: AbortSignal) {
  return request<CanvasRef>({
    method: "POST",
    url: `${BASE}/duplicate`,
    data: { canvas: cleanCanvasRef(canvas), target },
    signal,
  });
}

export function copyCanvasText(input: TextCopyInput, signal?: AbortSignal) {
  return request<CanvasTextRef>({
    method: "POST",
    url: `${BASE}/copy`,
    data: {
      source: cleanTextSource(input.source),
      canvas: cleanCanvasRef(input.canvas),
      label: input.label,
      position: { x: input.position.x, y: input.position.y },
    },
    signal,
  });
}

export function importMarkdownToCanvas(input: TextImportInput, signal?: AbortSignal) {
  return request<TextImportResult>({
    method: "POST",
    url: `${BASE}/import`,
    data: {
      canvas: cleanCanvasRef(input.canvas),
      fileName: input.fileName,
      mimeType: input.mimeType,
      base64: input.base64,
      position: { x: input.position.x, y: input.position.y },
    },
    signal,
  });
}

export function uploadPrivateMarkdown(input: PrivateMarkdownUploadInput, signal?: AbortSignal) {
  return request<PrivateMarkdownRef>({
    method: "POST",
    url: `${BASE}/attachments`,
    data: {
      projectId: input.projectId,
      fileName: input.fileName,
      mimeType: input.mimeType,
      base64: input.base64,
    },
    signal,
  });
}

export function prepareTextShare(input: TextSharePrepareInput, signal?: AbortSignal) {
  return request<TextSharePlan>({
    method: "POST",
    url: `${BASE}/share/prepare`,
    data: {
      source: cleanTextSource(input.source),
      canvas: cleanCanvasRef(input.canvas),
      label: input.label,
      position: { x: input.position.x, y: input.position.y },
    },
    signal,
  });
}

export function confirmTextShare(token: string, signal?: AbortSignal) {
  return request<CanvasTextRef>({
    method: "POST",
    url: `${BASE}/share/confirm`,
    data: { token, confirm: true },
    signal,
  });
}

export function cancelTextShare(token: string, signal?: AbortSignal) {
  return request<null>({
    method: "POST",
    url: `${BASE}/share/cancel`,
    data: { token },
    signal,
  });
}
