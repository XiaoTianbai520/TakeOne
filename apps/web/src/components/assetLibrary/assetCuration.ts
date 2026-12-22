import type { AssetLibraryView, AssetView } from "./types";
import { formatDuration } from "./assetFormat";

/**
 * #33 生成产物精选与详情展示的纯逻辑（不依赖 DOM，便于单测）。
 * 精选沿用同一素材身份：只通过 PATCH curated 翻转状态，不改 ID、不移动对象。
 */

/** 是否显示精选开关：服务端 capabilities.canCurate 为唯一依据（管理员/项目权限由服务端判定）。 */
export function canToggleCurated(asset: AssetView | null | undefined): boolean {
  return !!asset?.capabilities?.canCurate;
}

/** 精选切换后的 PATCH 载荷，仅翻转 curated。 */
export function curationPatch(asset: AssetView): { curated: boolean } {
  return { curated: !asset.curated };
}

export function curationLabel(asset: AssetView | null | undefined): string {
  return asset?.curated ? "已精选" : "加入精选";
}

/**
 * 列表在收到素材更新后是否应移除该项：
 * - 收藏视图取消收藏后离开当前视图；
 * - 常规素材库（view=library）取消精选后离开常规列表；
 * - 全部产物/最近视图保留候选稿。
 */
export function shouldRemoveAfterUpdate(view: AssetLibraryView, updated: AssetView): boolean {
  if (view === "favorites" && !updated.favorite) return true;
  if (view === "library" && !updated.curated) return true;
  return false;
}

export interface GenerationParamItem {
  label: string;
  value: string;
}

export interface GenerationInfo {
  sourceLabel: string;
  modelLabel: string;
  workflowLabel: string;
  outputLabel: string;
  params: GenerationParamItem[];
}

const SOURCE_LABELS: Record<string, string> = {
  canvas: "画布",
  agent: "助手",
  composition: "成片合成",
};

/**
 * #38 成片合成的脱敏元数据（source=composition）：展示格式与合成参数，
 * 输入只给出计数与画布追溯汇总（不含对象键或他人不可见素材内容）。
 */
function describeCompositionMeta(meta: Record<string, unknown>): GenerationInfo {
  const format = text(meta.format);
  const params: GenerationParamItem[] = [];
  const jobId = text(meta.jobId);
  if (jobId) params.push({ label: "任务", value: jobId });
  const width = finiteNumber(meta.width);
  const height = finiteNumber(meta.height);
  if (width !== null && height !== null && width > 0 && height > 0) {
    params.push({ label: "分辨率", value: `${width}×${height}` });
  }
  const fps = finiteNumber(meta.fps);
  if (fps !== null && fps > 0) params.push({ label: "帧率", value: `${fps} fps` });
  const durationMs = finiteNumber(meta.durationMs);
  if (durationMs !== null && durationMs >= 0) {
    params.push({ label: "时长", value: formatDuration(durationMs) });
  }

  const inputs = Array.isArray(meta.inputs) ? meta.inputs : [];
  let videoCount = 0;
  let audioCount = 0;
  const nodeIds = new Set<string>();
  const canvasIds = new Set<string>();
  for (const entry of inputs) {
    const item = asRecord(entry);
    if (!item) continue;
    const role = text(item.role);
    if (role === "video") videoCount += 1;
    else if (role === "audio") audioCount += 1;
    const nodeId = text(item.sourceNodeId);
    if (nodeId) nodeIds.add(nodeId);
    const canvasId = text(item.sourceCanvasId);
    if (canvasId) canvasIds.add(canvasId);
  }
  if (videoCount > 0) params.push({ label: "视频片段", value: `${videoCount} 段` });
  if (audioCount > 0) params.push({ label: "音频轨", value: `${audioCount} 条` });
  const canvasParts: string[] = [];
  if (nodeIds.size > 0) canvasParts.push(`${nodeIds.size} 个节点`);
  if (canvasIds.size > 0) canvasParts.push(`${canvasIds.size} 个画布`);
  if (canvasParts.length > 0) params.push({ label: "画布来源", value: canvasParts.join(" · ") });

  return {
    sourceLabel: "成片合成",
    modelLabel: "",
    workflowLabel: "",
    outputLabel: format.toUpperCase(),
    params,
  };
}

function asRecord(value: unknown): Record<string, unknown> | null {
  if (value === null || value === undefined || typeof value !== "object" || Array.isArray(value)) return null;
  return value as Record<string, unknown>;
}

function text(value: unknown): string {
  return typeof value === "string" ? value.trim() : "";
}

function finiteNumber(value: unknown): number | null {
  return typeof value === "number" && Number.isFinite(value) ? value : null;
}

function formatParamValue(value: unknown): string | null {
  if (value === null || value === undefined) return null;
  if (typeof value === "string") return value;
  if (typeof value === "number" || typeof value === "boolean") return String(value);
  try {
    return JSON.stringify(value);
  } catch {
    return String(value);
  }
}

/**
 * 把服务端下发的脱敏 generationMeta（对象或 JSON 字符串）整理为详情可读信息。
 * 缺失或无法解析时返回 null；脱敏由服务端保证，前端只负责展示。
 */
export function describeGenerationMeta(asset: AssetView | null | undefined): GenerationInfo | null {
  if (!asset) return null;
  const raw = asset.generationMeta;
  let meta: Record<string, unknown> | null;
  if (typeof raw === "string") {
    const trimmed = raw.trim();
    if (!trimmed) return null;
    try {
      meta = asRecord(JSON.parse(trimmed));
    } catch {
      return null;
    }
  } else {
    meta = asRecord(raw);
  }
  if (!meta) return null;
  if (text(meta.source) === "composition") return describeCompositionMeta(meta);

  const source = text(meta.taskSource);
  const sourceLabel = source ? SOURCE_LABELS[source] ?? source : "";

  const providerId = text(meta.providerId);
  const modelId = text(meta.modelId);
  const modelLabel = providerId && modelId ? `${providerId} / ${modelId}` : providerId || modelId;

  const workflow = asRecord(meta.workflow);
  let workflowLabel = "";
  if (workflow) {
    const workflowId = text(workflow.workflowId);
    const versionId = text(workflow.versionId);
    const versionNumber = finiteNumber(workflow.versionNumber);
    workflowLabel = [workflowId, versionNumber !== null ? `v${versionNumber}` : "", versionId]
      .filter(part => part.length > 0)
      .join(" · ");
  }

  const outputIndex = finiteNumber(meta.outputIndex);
  const outputCount = finiteNumber(meta.outputCount);
  let outputLabel = "";
  if (outputIndex !== null && outputIndex >= 0) {
    const position = Math.floor(outputIndex) + 1;
    if (outputCount !== null && outputCount > 0) {
      outputLabel = `第 ${position} / ${Math.floor(outputCount)} 项`;
    } else {
      outputLabel = `第 ${position} 项`;
    }
  }

  const params: GenerationParamItem[] = [];
  const rawParams = asRecord(meta.params);
  if (rawParams) {
    for (const [label, value] of Object.entries(rawParams)) {
      const formatted = formatParamValue(value);
      if (formatted === null) continue;
      params.push({ label, value: formatted });
    }
  }

  if (!sourceLabel && !modelLabel && !workflowLabel && !outputLabel && params.length === 0) return null;
  return { sourceLabel, modelLabel, workflowLabel, outputLabel, params };
}
