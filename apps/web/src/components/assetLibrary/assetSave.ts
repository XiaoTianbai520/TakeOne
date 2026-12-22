/** 保存画布节点产物到素材库时的命名与 MIME 辅助（纯函数，便于单测）。 */

const MIME_EXTENSIONS: Record<string, string> = {
  "image/png": "png",
  "image/jpeg": "jpg",
  "image/jpg": "jpg",
  "image/webp": "webp",
  "image/gif": "gif",
  "image/svg+xml": "svg",
  "image/bmp": "bmp",
  "image/avif": "avif",
  "video/mp4": "mp4",
  "video/webm": "webm",
  "video/quicktime": "mov",
  "audio/mpeg": "mp3",
  "audio/mp3": "mp3",
  "audio/wav": "wav",
  "audio/x-wav": "wav",
  "audio/ogg": "ogg",
  "audio/webm": "webm",
  "audio/aac": "aac",
  "audio/flac": "flac",
  "text/plain": "txt",
  "text/markdown": "md",
  "text/html": "html",
  "text/csv": "csv",
  "application/json": "json",
  "application/pdf": "pdf",
};

export function normalizeMimeType(mimeType: string | null | undefined): string {
  return (mimeType ?? "").split(";")[0].trim().toLowerCase();
}

export function mimeExtension(mimeType: string | null | undefined): string {
  return MIME_EXTENSIONS[normalizeMimeType(mimeType)] ?? "bin";
}

/** 提交前补齐或纠正扩展名，保证与声明 MIME 一致（后端 complete 会校验扩展名与 MIME 匹配）。 */
export function withCompatibleExtension(fileName: string, mimeType: string | null | undefined): string {
  const trimmed = (fileName ?? "").trim();
  const extension = mimeExtension(mimeType);
  if (!trimmed) return `未命名素材.${extension}`;
  if (extension === "bin") return trimmed;
  const lower = trimmed.toLowerCase();
  const compatible = extension === "jpg" ? ["jpg", "jpeg"] : [extension];
  if (compatible.some(ext => lower.endsWith(`.${ext}`))) return trimmed;
  return `${trimmed}.${extension}`;
}

export function suggestSaveFileName(label: string | null | undefined, mimeType: string | null | undefined): string {
  const base = (label ?? "").trim() || "未命名素材";
  return withCompatibleExtension(base, mimeType);
}

export function validateSaveFileName(fileName: string | null | undefined): true | string {
  const trimmed = (fileName ?? "").trim();
  if (!trimmed) return "素材名称不能为空";
  if (/[\\/]/.test(trimmed)) return "素材名称不能包含 / 或 \\";
  if ([...trimmed].length > 200) return "素材名称不能超过 200 个字符";
  return true;
}
