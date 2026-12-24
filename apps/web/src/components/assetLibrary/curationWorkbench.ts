/**
 * #36 自动整理、人工纠错与授权后模型分析的纯逻辑（不依赖 DOM，便于单测）。
 *
 * - 规则/模型候选 → 可读标题、置信度、依据、冲突说明；
 * - 人工更正载荷与字段类型转换；
 * - 授权弹窗范围/费用摘要与授权/拒绝载荷（只来自待授权任务快照，不信任外部传入的范围）；
 * - 模型分析任务状态机（加载 / 待授权预览 / 授权调用中 / 完成 / 失败 / 超时 / 拒绝 / 过期 / 可核对错误）。
 */
import { assetErrorCode } from "./assetErrors";
import type { AssetScope, CreativeFieldDefinition, CreativeFieldType } from "./types";

// ------------------------------------------------------------------ REST 模型

export interface CurationEvidence {
  type?: string;
  label?: string;
  detail?: string;
  [key: string]: unknown;
}

export interface CurationSuggestion {
  id: string;
  assetId: string;
  assetName: string;
  assetMediaType?: string | null;
  assetMimeType?: string | null;
  assetOrigin?: string | null;
  assetVersion?: number;
  kind: "link" | "field" | string;
  source: "rule" | "model" | string;
  status: string;
  profileId?: string | null;
  profileName?: string | null;
  profileTypeKey?: string | null;
  profileTypeName?: string | null;
  fieldKey?: string | null;
  fieldLabel?: string | null;
  proposedValue?: unknown;
  confidence: number;
  reason?: string | null;
  evidence?: CurationEvidence[] | null;
  conflict?: boolean;
  analysisRequestId?: string | null;
  resolvedProfileId?: string | null;
  resolvedFieldKey?: string | null;
  resolvedValue?: unknown;
  canConfirm?: boolean;
  canCorrect?: boolean;
  canSkip?: boolean;
  canDismiss?: boolean;
  createdAt?: string;
  updatedAt?: string;
}

export interface CurationSuggestionList {
  items: CurationSuggestion[];
  total: number;
  conflictCount: number;
}

export interface CurationRunRequest {
  scope: AssetScope;
  projectId?: number | null;
  assetIds?: string[];
}

export interface CurationRunResult {
  scope?: string;
  projectId?: number | null;
  processedAssets: number;
  autoLinked: number;
  suggestionsCreated: number;
  pendingSuggestions: number;
  protectedAssets: number;
}

export interface CurationCorrectPayload {
  profileId?: string;
  fieldKey?: string;
  value?: unknown;
}

export interface CurationEstimate {
  inputTokens?: number | null;
  maxOutputTokens?: number | null;
  totalTokens?: number | null;
  amount?: number | null;
  priced?: boolean;
  currency?: string | null;
  note?: string | null;
  contentScope?: string | null;
}

export interface CurationAnalysisItem {
  assetId: string;
  displayName?: string;
  mediaType?: string;
  contentMode?: string | null;
  mimeType?: string;
  sizeBytes?: number;
  sha256?: string | null;
  version?: number | string;
  origin?: string;
  [key: string]: unknown;
}

export interface CurationAnalysis {
  id: string;
  scope: string;
  ownerUserId?: number | null;
  projectId?: number | null;
  status: string;
  createdBy?: number;
  providerId: string;
  modelId: string;
  modelLabel?: string | null;
  protocol?: string | null;
  assetCount: number;
  assetIds: string[];
  items: CurationAnalysisItem[];
  scopeHash: string;
  estimate?: CurationEstimate | null;
  estimateNote?: string | null;
  costBasis?: string | null;
  estimateTotalTokens?: number;
  expiresAt?: string | null;
  authorizedAt?: string | null;
  createdAt?: string;
  updatedAt?: string;
  completedAt?: string | null;
  errorCode?: string | null;
  errorMessage?: string | null;
  providerCallCount?: number;
  resultSummary?: Record<string, unknown> | null;
  suggestions?: CurationSuggestion[];
  authorizationToken?: string | null;
}

export interface CurationAnalysisList {
  items: CurationAnalysis[];
}

export interface CurationModelOption {
  providerId: string;
  providerLabel?: string | null;
  modelId: string;
  modelLabel?: string | null;
  protocol?: string | null;
  inputModalities?: string[] | null;
  priced?: boolean;
  inputPricePer1M?: number | null;
  outputPricePer1M?: number | null;
  currency?: string | null;
  note?: string | null;
}

export interface CurationModelList {
  items: CurationModelOption[];
}

export interface CurationAnalysisCreatePayload {
  assetIds: string[];
  providerId: string;
  modelId: string;
  idempotencyKey: string;
}

export interface CurationAnalysisAuthorizePayload {
  confirm: true;
  scopeHash: string;
  assetIds: string[];
  providerId: string;
  modelId: string;
}

export interface CurationAnalysisRejectPayload {
  scopeHash?: string;
}

// ------------------------------------------------------------------ 候选转换与展示

function cleanText(value: unknown): string {
  return typeof value === "string" ? value.trim() : "";
}

export function confidenceLabel(confidence: number): string {
  if (!Number.isFinite(confidence)) return "低";
  if (confidence >= 0.85) return "高";
  if (confidence >= 0.6) return "中";
  return "低";
}

export function suggestionKindLabel(kind: string): string {
  if (kind === "link") return "创作资产关联";
  if (kind === "field") return "创作资产字段";
  return "建议";
}

export function suggestionSourceLabel(source: string): string {
  if (source === "rule") return "规则整理";
  if (source === "model") return "模型分析";
  return cleanText(source) || "未知来源";
}

const SUGGESTION_STATUS_LABELS: Record<string, string> = {
  pending: "待精选",
  confirmed: "已确认",
  corrected: "已更正",
  skipped: "已跳过",
  dismissed: "已解除",
  superseded: "已失效",
};

export function suggestionStatusLabel(status: string): string {
  return SUGGESTION_STATUS_LABELS[status] || cleanText(status) || "未知状态";
}

export function proposedValueText(value: unknown): string {
  if (value === null || value === undefined) return "（空）";
  if (typeof value === "string") return value.trim() ? value : "（空）";
  if (typeof value === "number" || typeof value === "boolean") return String(value);
  if (Array.isArray(value)) {
    const parts = value.map(item => proposedValueText(item)).filter(part => part !== "（空）");
    return parts.length ? parts.join("、") : "（空）";
  }
  if (typeof value === "object") {
    try {
      return JSON.stringify(value);
    } catch {
      return "（无法显示）";
    }
  }
  return String(value);
}

export function suggestionTitle(suggestion: CurationSuggestion): string {
  const profileName = cleanText(suggestion.profileName) || "未知创作资产";
  if (suggestion.kind === "field") {
    const fieldLabel = cleanText(suggestion.fieldLabel) || cleanText(suggestion.fieldKey) || "字段";
    return `创作资产「${profileName}」· ${fieldLabel}`;
  }
  const typeName = cleanText(suggestion.profileTypeName);
  return `关联到创作资产「${profileName}」${typeName ? `（${typeName}）` : ""}`;
}

export function suggestionEvidenceLines(suggestion: CurationSuggestion): string[] {
  const lines: string[] = [];
  const evidence = Array.isArray(suggestion.evidence) ? suggestion.evidence : [];
  for (const entry of evidence) {
    if (!entry || typeof entry !== "object") continue;
    const label = cleanText(entry.label);
    const detail = cleanText(entry.detail);
    const type = cleanText(entry.type);
    const line = label && detail ? `${label}：${detail}` : detail || label || type;
    if (line) lines.push(line);
  }
  if (!lines.length) {
    const reason = cleanText(suggestion.reason);
    if (reason) lines.push(`依据：${reason}`);
  }
  return lines;
}

export function conflictText(suggestion: CurationSuggestion): string {
  return suggestion.conflict ? "存在冲突，请人工核对后再确认" : "";
}

export interface SuggestionAssetGroup {
  assetId: string;
  assetName: string;
  assetMediaType?: string | null;
  items: CurationSuggestion[];
}

export function groupSuggestionsByAsset(items: CurationSuggestion[]): SuggestionAssetGroup[] {
  const groups: SuggestionAssetGroup[] = [];
  const index = new Map<string, SuggestionAssetGroup>();
  for (const item of items) {
    const assetId = cleanText(item.assetId);
    if (!assetId) continue;
    let group = index.get(assetId);
    if (!group) {
      group = {
        assetId,
        assetName: cleanText(item.assetName) || assetId,
        assetMediaType: cleanText(item.assetMediaType) || null,
        items: [],
      };
      index.set(assetId, group);
      groups.push(group);
    }
    if (!group.assetMediaType && cleanText(item.assetMediaType)) {
      group.assetMediaType = cleanText(item.assetMediaType);
    }
    group.items.push(item);
  }
  return groups;
}

export function normalizeSuggestionList(payload: Partial<CurationSuggestionList> | null | undefined): CurationSuggestionList {
  const items = Array.isArray(payload?.items) ? payload!.items.filter(item => !!item && typeof item.id === "string") : [];
  const total = typeof payload?.total === "number" ? payload.total : items.length;
  const conflictCount =
    typeof payload?.conflictCount === "number"
      ? payload.conflictCount
      : items.filter(item => item.conflict === true).length;
  return { items, total, conflictCount };
}

export function suggestionListSummary(list: CurationSuggestionList): string {
  if (!list.total && !list.items.length) return "暂无待精选建议";
  const base = `共 ${list.total} 条待精选`;
  return list.conflictCount > 0 ? `${base}，其中 ${list.conflictCount} 条存在冲突` : base;
}

export function summarizeRunResult(result: CurationRunResult): string {
  const parts: string[] = [];
  if (result.autoLinked > 0) parts.push(`自动关联 ${result.autoLinked} 个`);
  if (result.suggestionsCreated > 0) parts.push(`新增候选 ${result.suggestionsCreated} 条`);
  if (result.pendingSuggestions > 0) parts.push(`当前待精选 ${result.pendingSuggestions} 条`);
  if (!parts.length) parts.push("没有新增候选");
  if (result.protectedAssets > 0) parts.push(`保留人工决定 ${result.protectedAssets} 个`);
  return `已整理 ${result.processedAssets} 个素材：${parts.join("，")}。`;
}

// ------------------------------------------------------------------ 人工更正

export interface CorrectChoice {
  profileId?: string | null;
  fieldKey?: string | null;
  value?: unknown;
}

/**
 * 构造人工更正载荷：未选择时退回候选自身建议；link 只能改目标档案，field 可同时改档案、字段与值。
 */
export function buildCorrectPayload(suggestion: CurationSuggestion, choice: CorrectChoice): CurationCorrectPayload {
  const profileId = cleanText(choice.profileId) || cleanText(suggestion.profileId);
  if (suggestion.kind === "field") {
    const fieldKey = cleanText(choice.fieldKey) || cleanText(suggestion.fieldKey);
    if (!profileId || !fieldKey) throw new Error("请选择创作资产和字段");
    const value =
      choice.value === undefined
        ? suggestion.proposedValue === undefined
          ? null
          : suggestion.proposedValue
        : choice.value;
    return { profileId, fieldKey, value };
  }
  if (!profileId) throw new Error("请选择目标创作资产");
  return { profileId };
}

/** 把人工输入按档案字段类型转换；无法转换时抛出可展示的中文提示。 */
export function coerceFieldValue(type: CreativeFieldType | string, raw: unknown): unknown {
  if (type === "number") {
    if (typeof raw === "number" && Number.isFinite(raw)) return raw;
    const text = String(raw ?? "").trim();
    const value = Number(text);
    if (!text || !Number.isFinite(value)) throw new Error("请输入有效数字");
    return value;
  }
  if (type === "boolean") {
    return raw === true || raw === "true";
  }
  if (type === "multiSelect") {
    if (Array.isArray(raw)) return raw.map(item => String(item).trim()).filter(Boolean);
    return String(raw ?? "")
      .split(/[,，\n]/)
      .map(item => item.trim())
      .filter(Boolean);
  }
  return String(raw ?? "").trim();
}

export interface CorrectProfileOption {
  value: string;
  label: string;
}

export function correctProfileOptions(
  profiles: Array<Pick<{ id: string; name: string; typeName: string }, "id" | "name" | "typeName">>,
): CorrectProfileOption[] {
  return profiles.map(profile => ({
    value: profile.id,
    label: profile.typeName ? `${profile.name}（${profile.typeName}）` : profile.name,
  }));
}

export function correctFieldOptions(profile: { fields?: CreativeFieldDefinition[] | null } | null | undefined): CorrectProfileOption[] {
  const fields = Array.isArray(profile?.fields) ? profile!.fields : [];
  return fields.map(field => ({ value: field.key, label: cleanText(field.label) || field.key }));
}

export function fieldInputMode(field: CreativeFieldDefinition | null | undefined): "select" | "text" {
  return Array.isArray(field?.options) && field!.options.length > 0 ? "select" : "text";
}

// ------------------------------------------------------------------ 授权范围与费用摘要

export function formatMoney(amount: number | null | undefined, currency?: string | null): string {
  if (typeof amount !== "number" || !Number.isFinite(amount)) return "—";
  const unit = cleanText(currency) || "USD";
  return `${unit} ${amount.toFixed(4)}`;
}

export interface FeeSummary {
  tokensLine: string;
  costLine: string;
  noteLine: string;
}

export function buildFeeSummary(estimate: CurationEstimate | null | undefined, estimateNote?: string | null): FeeSummary {
  const input = typeof estimate?.inputTokens === "number" ? estimate.inputTokens : 0;
  const output = typeof estimate?.maxOutputTokens === "number" ? estimate.maxOutputTokens : 0;
  const total = typeof estimate?.totalTokens === "number" ? estimate.totalTokens : input + output;
  const tokensLine = `预计输入约 ${input} tokens，最多输出约 ${output} tokens（合计上限约 ${total} tokens）`;
  const priced = estimate?.priced === true && typeof estimate?.amount === "number";
  const feeNote = cleanText(estimate?.note);
  const mediaPricing = !priced && /(图片|音频|视频|原件)/.test(feeNote);
  const costLine = priced
    ? `按模型配置单价估算约 ${formatMoney(estimate!.amount, estimate!.currency)}, 仅供参考，以供应商实际计费为准`.replace(", 仅供", "，仅供")
    : mediaPricing
      ? feeNote
      : "当前模型未配置计费单价，仅估算 token 用量，费用以供应商实际计费为准";
  const noteLine = cleanText(estimateNote) || cleanText(estimate?.note) || "以供应商实际计费为准";
  return { tokensLine, costLine, noteLine };
}

export function analysisScopeLabel(scope: string, projectId?: number | null, projectName?: string | null): string {
  if (scope === "personal") return "个人素材库（仅本人）";
  if (scope === "project") {
    const name = cleanText(projectName);
    if (name) return `项目「${name}」`;
    return projectId !== null && projectId !== undefined ? `项目 #${projectId}` : "项目空间";
  }
  return "当前空间";
}

export interface AuthorizationSummaryItem {
  label: string;
  value: string;
}

export interface AuthorizationSummary {
  items: AuthorizationSummaryItem[];
  lines: string[];
  confirmLabel: string;
  cancelLabel: string;
}

export function mediaTypeLabel(type: string | null | undefined): string {
  switch (cleanText(type)) {
    case "text":
      return "文本";
    case "image":
      return "图片";
    case "audio":
      return "音频";
    case "video":
      return "视频";
    default:
      return cleanText(type) || "其他";
  }
}

/** 实际内容处理方式：明确每个选中素材会作为文本原文还是原始媒体字节发送给模型。 */
export function contentModeLabel(mode: string | null | undefined): string {
  switch (cleanText(mode)) {
    case "utf8_text":
      return "读取原始 UTF-8 文本";
    case "original_image":
      return "发送原始图片内容（Base64）";
    case "original_audio":
      return "发送原始音频内容（Base64）";
    case "":
      return "仅发送素材元数据";
    default:
      return cleanText(mode);
  }
}

export function contentHandlingSummary(analysis: CurationAnalysis): string {
  const items = Array.isArray(analysis.items) ? analysis.items : [];
  if (!items.length) {
    return "仅发送授权范围内的素材元数据；内容仅在本次授权调用中传送，不写入建议";
  }
  const parts = items.map(item => {
    const name = cleanText(item.displayName) || cleanText(item.assetId);
    return `${name}：${contentModeLabel(item.contentMode)}`;
  });
  return `${parts.join("；")}。内容仅在本次授权调用中传送，不写入建议`;
}

export function buildAuthorizationSummary(
  analysis: CurationAnalysis,
  options: { projectName?: string | null } = {},
): AuthorizationSummary {
  const items = Array.isArray(analysis.items) ? analysis.items : [];
  const names = (items.length ? items : (analysis.assetIds || []).map(assetId => ({ assetId, displayName: assetId })))
    .map(item => cleanText(item.displayName) || cleanText(item.assetId))
    .filter(Boolean);
  const fee = buildFeeSummary(analysis.estimate, analysis.estimateNote);
  const modelName = cleanText(analysis.modelLabel) || `${cleanText(analysis.providerId)} / ${cleanText(analysis.modelId)}`;
  const expiresAt = cleanText(analysis.expiresAt);
  const summaryItems: AuthorizationSummaryItem[] = [
    { label: "拟处理对象", value: `${names.length} 个素材：${names.join("、")}` },
    { label: "范围", value: analysisScopeLabel(analysis.scope, analysis.projectId, options.projectName) },
    { label: "使用模型", value: modelName },
    { label: "内容处理方式", value: contentHandlingSummary(analysis) },
    { label: "预计费用", value: `${fee.tokensLine}；${fee.costLine}` },
    { label: "授权有效期", value: expiresAt ? `${expiresAt} 前有效，仅可授权一次` : "仅可授权一次" },
  ];
  return {
    items: summaryItems,
    lines: summaryItems.map(item => `${item.label}：${item.value}`),
    confirmLabel: "授权并分析",
    cancelLabel: "取消",
  };
}

export function buildAnalysisCreatePayload(
  assetIds: string[],
  providerId: string,
  modelId: string,
  idempotencyKey: string,
): CurationAnalysisCreatePayload {
  const ids: string[] = [];
  for (const raw of Array.isArray(assetIds) ? assetIds : []) {
    const id = cleanText(raw);
    if (id && !ids.includes(id)) ids.push(id);
  }
  if (!ids.length) throw new Error("请先选择要分析的素材");
  const provider = cleanText(providerId);
  const model = cleanText(modelId);
  const idem = cleanText(idempotencyKey);
  if (!provider || !model || !idem) throw new Error("请选择模型后重试");
  return { assetIds: ids, providerId: provider, modelId: model, idempotencyKey: idem };
}

/**
 * 构造“授权并分析”载荷：所有字段只取自已落库的待授权任务快照，
 * 不接受界面另行传入的素材/模型；范围缺失或数量不一致时拒绝，交由服务端再次校验 scopeHash。
 */
export function buildAuthorizePayload(analysis: CurationAnalysis): CurationAnalysisAuthorizePayload {
  const scopeHash = cleanText(analysis.scopeHash);
  const assetIds = (Array.isArray(analysis.assetIds) ? analysis.assetIds : []).map(id => cleanText(id)).filter(Boolean);
  const providerId = cleanText(analysis.providerId);
  const modelId = cleanText(analysis.modelId);
  const countOk = typeof analysis.assetCount === "number" ? assetIds.length === analysis.assetCount : assetIds.length > 0;
  if (!scopeHash || !assetIds.length || !countOk || !providerId || !modelId) {
    throw new Error("授权范围不完整，请重新发起分析");
  }
  return { confirm: true, scopeHash, assetIds, providerId, modelId };
}

export function buildRejectPayload(analysis: CurationAnalysis): CurationAnalysisRejectPayload {
  const scopeHash = cleanText(analysis.scopeHash);
  return scopeHash ? { scopeHash } : {};
}

export function modelOptionLabel(model: CurationModelOption): string {
  const modelName = cleanText(model.modelLabel) || cleanText(model.modelId);
  const providerName = cleanText(model.providerLabel) || cleanText(model.providerId);
  return `${modelName}（${providerName}）`;
}

export function modelPricingHint(model: CurationModelOption): string {
  if (
    model.priced === true &&
    typeof model.inputPricePer1M === "number" &&
    typeof model.outputPricePer1M === "number"
  ) {
    const currency = cleanText(model.currency) || "USD";
    return `输入 ${formatMoney(model.inputPricePer1M, currency)} / 1M tokens，输出 ${formatMoney(model.outputPricePer1M, currency)} / 1M tokens；以供应商实际计费为准`;
  }
  return "未配置计费单价，仅估算 token 用量；以供应商实际计费为准";
}

export function modelCapabilitiesHint(model: CurationModelOption | null | undefined): string {
  if (!model) return "";
  if (!Array.isArray(model.inputModalities)) {
    return "未声明可接收的内容类型时仅按文本处理；图片、音频或视频请更换模型或手动整理";
  }
  const labels: string[] = [];
  for (const mode of model.inputModalities) {
    const label = mediaTypeLabel(mode);
    if (label && !labels.includes(label)) labels.push(label);
  }
  const supported = labels.length ? labels.join("、") : "文本";
  return `支持内容：${supported}；未支持的类型会在授权前提示并阻止调用，可继续手动整理`;
}

export interface ContentCapabilitySubject {
  assetId?: string;
  displayName?: string;
  assetName?: string;
  mediaType?: string | null;
  assetMediaType?: string | null;
}

/** 授权预览前的本地预检：模型明确声明能力时提前告知不支持的内容类型，服务端仍会二次校验。 */
export function contentSupportIssue(
  subjects: ContentCapabilitySubject[],
  model: CurationModelOption | null | undefined,
): string {
  if (!model || !Array.isArray(model.inputModalities)) return "";
  const declared = new Set(model.inputModalities.map(mode => cleanText(mode)).filter(Boolean));
  const unsupported = (Array.isArray(subjects) ? subjects : []).filter(subject => {
    const mediaType = cleanText(subject.mediaType) || cleanText(subject.assetMediaType);
    if (!mediaType) return false;
    if (!["text", "image", "audio", "video"].includes(mediaType)) return true;
    return !declared.has(mediaType);
  });
  if (!unsupported.length) return "";
  const names = unsupported.map(
    subject => cleanText(subject.displayName) || cleanText(subject.assetName) || cleanText(subject.assetId) || "所选素材",
  );
  const types = Array.from(
    new Set(
      unsupported
        .map(subject => mediaTypeLabel(cleanText(subject.mediaType) || cleanText(subject.assetMediaType)))
        .filter(Boolean),
    ),
  );
  return `所选模型不支持待分析素材的内容类型（${types.join("、")}：${names.join("、")}），请更换模型或继续手动整理；不会调用模型`;
}

// ------------------------------------------------------------------ 任务状态与状态机

export const ANALYSIS_PHASE_LABELS: Record<AnalysisPhase, string> = {
  idle: "选择模型",
  loading: "准备授权信息",
  preview: "待授权",
  authorizing: "分析中",
  rejecting: "取消授权中",
  completed: "已完成",
  failed: "失败",
  timeout: "超时",
  rejected: "已拒绝",
  expired: "已过期",
  error: "需核对状态",
};

export type AnalysisPhase =
  | "idle"
  | "loading"
  | "preview"
  | "authorizing"
  | "rejecting"
  | "completed"
  | "failed"
  | "timeout"
  | "rejected"
  | "expired"
  | "error";

const ANALYSIS_STATUS_LABELS: Record<string, string> = {
  pending_authorization: "待授权",
  running: "分析中",
  completed: "已完成",
  failed: "失败",
  timeout: "超时",
  rejected: "已拒绝",
  expired: "已过期",
};

export function analysisStatusLabel(status: string): string {
  return ANALYSIS_STATUS_LABELS[status] || cleanText(status) || "未知状态";
}

export type AnalysisTone = "neutral" | "progress" | "success" | "danger" | "muted";

export function analysisStatusTone(status: string): AnalysisTone {
  if (status === "completed") return "success";
  if (status === "running") return "progress";
  if (status === "failed" || status === "timeout") return "danger";
  if (status === "rejected" || status === "expired") return "muted";
  return "neutral";
}

export function phaseFromStatus(status: string): AnalysisPhase {
  if (status === "pending_authorization") return "preview";
  if (status === "running") return "authorizing";
  if (status === "completed") return "completed";
  if (status === "failed") return "failed";
  if (status === "timeout") return "timeout";
  if (status === "rejected") return "rejected";
  if (status === "expired") return "expired";
  return "error";
}

export function shouldPollAnalysis(status: string): boolean {
  return status === "running";
}

/** 任务反馈只使用固定文案，不回显上游错误正文。 */
export function describeAnalysisFeedback(analysis: CurationAnalysis | null | undefined): string {
  if (!analysis) return "";
  switch (analysis.status) {
    case "pending_authorization":
      return "尚未授权，不会调用模型。请核对处理对象、范围与费用后明确授权。";
    case "running":
      return "模型分析进行中，请稍候…素材仍可正常查看与手动整理。";
    case "completed": {
      const summary = analysis.resultSummary || {};
      const suggested = Number(summary.suggested ?? analysis.suggestions?.length ?? 0) || 0;
      const applied = Number(summary.applied ?? 0) || 0;
      return `分析完成：新增 ${suggested} 条候选建议（已应用 ${applied} 条）。模型建议仅进入待精选，不覆盖人工决定。`;
    }
    case "failed": {
      const code = cleanText(analysis.errorCode);
      return `模型分析失败${code ? `（${code}）` : ""}，未生成建议。素材仍可正常查看与手动整理，可稍后重试。`;
    }
    case "timeout": {
      const code = cleanText(analysis.errorCode);
      return `模型分析超时${code ? `（${code}）` : ""}，未生成建议。素材仍可正常查看与手动整理，可稍后重试。`;
    }
    case "rejected":
      return "已取消授权，未调用模型。素材不受影响，可随时手动整理。";
    case "expired":
      return "授权已过期，未调用模型。请重新发起分析，素材仍可正常查看与手动整理。";
    default:
      return "任务状态未知，请刷新后查看。";
  }
}

export interface AnalysisState {
  phase: AnalysisPhase;
  analysis: CurationAnalysis | null;
  message: string;
  busy: boolean;
  canClose: boolean;
}

export type AnalysisEvent =
  | { type: "preview_requested" }
  | { type: "preview_ready"; analysis: CurationAnalysis }
  | { type: "create_failed"; message: string }
  | { type: "authorize_started" }
  | { type: "authorize_settled"; analysis: CurationAnalysis }
  | { type: "authorize_failed"; message: string }
  | { type: "reject_started" }
  | { type: "reject_settled"; analysis: CurationAnalysis }
  | { type: "reject_failed"; message: string }
  | { type: "status_refreshed"; analysis: CurationAnalysis }
  | { type: "reset" };

export function initialAnalysisState(): AnalysisState {
  return { phase: "idle", analysis: null, message: "", busy: false, canClose: true };
}

export function isBusyPhase(phase: AnalysisPhase): boolean {
  return phase === "loading" || phase === "authorizing" || phase === "rejecting";
}

function settledState(analysis: CurationAnalysis): AnalysisState {
  return {
    phase: phaseFromStatus(analysis.status),
    analysis,
    message: describeAnalysisFeedback(analysis),
    busy: false,
    canClose: true,
  };
}

/**
 * 纯 reducer：只有处于“待授权预览”且服务端任务仍为 pending_authorization 时才允许进入授权/拒绝；
 * 加载、授权、拒绝进行中 busy=true、canClose=false，禁止重复提交、屏蔽重置与关闭。
 */
export function reduceAnalysisState(state: AnalysisState, event: AnalysisEvent): AnalysisState {
  switch (event.type) {
    case "preview_requested":
      if (state.busy) return state;
      return { phase: "loading", analysis: null, message: "正在准备授权范围与费用…", busy: true, canClose: false };
    case "preview_ready":
      if (state.phase !== "loading") return state;
      return settledState(event.analysis);
    case "create_failed":
      if (state.phase !== "loading") return state;
      return { phase: "idle", analysis: null, message: event.message, busy: false, canClose: true };
    case "authorize_started":
      if (state.busy || state.phase !== "preview" || state.analysis?.status !== "pending_authorization") return state;
      return {
        phase: "authorizing",
        analysis: state.analysis,
        message: "模型分析进行中，请稍候…素材仍可正常查看与手动整理。",
        busy: true,
        canClose: false,
      };
    case "authorize_settled":
      if (state.phase !== "authorizing") return state;
      return settledState(event.analysis);
    case "authorize_failed":
      if (state.phase !== "authorizing") return state;
      return { phase: "error", analysis: state.analysis, message: event.message, busy: false, canClose: true };
    case "reject_started":
      if (state.busy || state.phase !== "preview" || state.analysis?.status !== "pending_authorization") return state;
      return {
        phase: "rejecting",
        analysis: state.analysis,
        message: "正在取消授权…",
        busy: true,
        canClose: false,
      };
    case "reject_settled":
      if (state.phase !== "rejecting") return state;
      return settledState(event.analysis);
    case "reject_failed":
      if (state.phase !== "rejecting") return state;
      return { phase: "preview", analysis: state.analysis, message: event.message, busy: false, canClose: true };
    case "status_refreshed":
      if (state.busy) return state;
      return settledState(event.analysis);
    case "reset":
      if (state.busy) return state;
      return initialAnalysisState();
    default:
      return state;
  }
}

/** 把服务端错误码映射为固定中文提示，不回显服务端 message 或堆栈。 */
export function describeCurationError(error: unknown, fallback: string): string {
  const code = assetErrorCode(error);
  switch (code) {
    case "AUTHORIZATION_MISMATCH":
      return "授权信息与待授权任务不一致，请刷新后重试";
    case "ANALYSIS_EXPIRED":
      return "授权已过期，请重新发起分析";
    case "CONFIRMATION_REQUIRED":
      return "需要明确授权后才能调用模型分析";
    case "SCOPE_CHANGED":
      return "授权范围内的素材或模型配置已变化，请重新发起分析";
    case "MODEL_NOT_AVAILABLE":
      return "模型配置已失效或不再可用，请重新选择模型";
    case "ANALYSIS_NOT_AUTHORIZABLE":
      return "当前任务状态不可授权，请刷新状态";
    case "ANALYSIS_NOT_FOUND":
      return "分析任务不存在或无权访问";
    case "SCOPE_MISMATCH":
      return "所选素材不在同一空间内，请重新选择";
    case "VERSION_CONFLICT":
      return "素材已被其他操作更新，请刷新后重试";
    case "ANALYSIS_CONTENT_UNSUPPORTED":
      return "所选模型不支持待分析素材的内容类型，请更换模型或继续手动整理；未调用模型";
    case "ANALYSIS_CONTENT_TOO_LARGE":
      return "所选素材超出分析体积上限（文本 64 KB、图片/音频 4 MB、总计 8 MB），请分批分析或继续手动整理；未调用模型";
    case "ANALYSIS_CONTENT_UNAVAILABLE":
      return "素材内容不可读取，请稍后重试或继续手动整理；未调用模型";
    default:
      return fallback;
  }
}
