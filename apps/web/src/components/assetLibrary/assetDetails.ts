import type { AssetView } from "./types";
import { formatAssetDate, formatBytes, formatDuration, mediaTypeLabel } from "./assetFormat";

/** 素材来源（后端 asset_item.origin）→ 可读名称；未知来源保留原值便于排查。 */
const ORIGIN_LABELS: Record<string, string> = {
  upload: "本地上传",
  generation: "生成产物",
  generated: "生成产物",
  task: "生成产物",
  artifact: "项目产物",
  copy: "复制副本",
  copied: "复制副本",
  import: "导入整理",
  imported: "导入整理",
  workspace: "画布保存",
  save: "画布保存",
  composed: "成片合成",
};

export function originLabel(origin: string | null | undefined): string {
  const raw = (origin ?? "").trim();
  if (!raw) return "未知来源";
  return ORIGIN_LABELS[raw] ?? ORIGIN_LABELS[raw.toLowerCase()] ?? raw;
}

export interface AssetDetailRow {
  key: string;
  label: string;
  value: string;
  /** 完整值（如完整 SHA-256），悬停可见。 */
  title?: string;
}

export interface AssetDetailInput {
  asset: AssetView;
  folderLabel: string;
  libraryLabel: string;
}

/**
 * 按需展开的素材详情：名称、类型、来源、归属、文件夹与已有扩展信息；
 * 空字段不输出，避免占用预览侧栏或误导为“缺失”。
 */
export function buildAssetDetailRows(input: AssetDetailInput): AssetDetailRow[] {
  const { asset } = input;
  const rows: AssetDetailRow[] = [];
  const push = (key: string, label: string, value: string, title?: string): void => {
    if (!value) return;
    rows.push(title ? { key, label, value, title } : { key, label, value });
  };
  const mime = (asset.mimeType ?? "").split(";")[0]?.trim() || "未知格式";
  push("name", "名称", asset.name);
  push("type", "类型", `${mediaTypeLabel(asset.mediaType)} · ${mime}`);
  push("origin", "来源", originLabel(asset.origin), asset.origin || undefined);
  push("library", "所在素材库", input.libraryLabel);
  push("folder", "所在文件夹", input.folderLabel);
  push("size", "文件大小", formatBytes(asset.sizeBytes));
  let dimensions = "";
  if ((asset.mediaType === "video" || asset.mediaType === "audio") && asset.durationMs !== null && asset.durationMs !== undefined) {
    dimensions = formatDuration(asset.durationMs);
  } else if (asset.mediaType === "image" && asset.width && asset.height) {
    dimensions = `${asset.width}×${asset.height}`;
  }
  push("dimensions", asset.mediaType === "image" ? "尺寸" : "时长", dimensions);
  push("createdAt", "创建时间", formatAssetDate(asset.createdAt));
  push("updatedAt", "更新时间", formatAssetDate(asset.updatedAt));
  if (asset.lastUsedAt) push("lastUsedAt", "最近使用", formatAssetDate(asset.lastUsedAt));
  push("version", "版本", `v${asset.version}`);
  if (asset.tags.length) push("tags", "标签", asset.tags.map(tag => `#${tag}`).join(" "));
  if (asset.sha256) {
    const short = asset.sha256.length > 12 ? `${asset.sha256.slice(0, 12)}…` : asset.sha256;
    push("sha256", "校验值", short, asset.sha256);
  }
  if (asset.sourceAssetId) {
    const suffix = asset.sourceVersion !== null && asset.sourceVersion !== undefined ? ` · v${asset.sourceVersion}` : "";
    push("source", "来源素材", `${asset.sourceAssetId}${suffix}`);
  }
  if (asset.sourceProjectId !== null && asset.sourceProjectId !== undefined) {
    push("sourceProject", "来源项目", `#${asset.sourceProjectId}`);
  }
  if (asset.generationTaskId) push("generationTask", "生成任务", asset.generationTaskId);
  push("workflow", "画布工作流", asset.hasWorkflow ? "有" : "无");
  return rows;
}
