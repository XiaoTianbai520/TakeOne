/**
 * 素材详情「上游工作流」纯逻辑：
 * - 把服务端检查结果收敛成只含脱敏字段的展示模型（不把原始快照带进视图）；
 * - 对展示层再次兜底剔除凭据、令牌、临时地址与本地绝对路径，并显式记录剔除项；
 * - 权限不足/快照损坏时只给明确结论，不展示任何节点、连接、参数或可用复用入口；
 * - 统一复用结果与错误码提示。
 */

import { assetErrorCode, assetErrorStatus } from "./assetErrors";
import type {
  AssetView,
  WorkflowInspection,
  WorkflowReuseResult,
} from "./types";

export type WorkflowState = "available" | "input-unavailable" | "access-denied" | "unavailable";
export type WorkflowTone = "ok" | "warn" | "error";

export interface WorkflowParamRow {
  key: string;
  value: string;
}

export interface WorkflowNodeRow {
  id: string;
  title: string;
  classType: string;
  inputs: WorkflowParamRow[];
}

export interface WorkflowLinkRow {
  key: string;
  fromNode: string;
  fromOutput: number;
  toNode: string;
  toInput: string;
  fromLabel: string;
  toLabel: string;
  label: string;
}

export interface WorkflowReferenceRow {
  key: string;
  kind: string;
  kindLabel: string;
  targetLabel: string;
  statusLabel: string;
  available: boolean;
}

export interface WorkflowRedactionRow {
  path: string;
  reason: string;
  source: "server" | "display";
}

export interface WorkflowView {
  state: WorkflowState;
  tone: WorkflowTone;
  title: string;
  statusLabel: string;
  saveLabel: string;
  message: string;
  canReuse: boolean;
  workflowLabel: string;
  nodes: WorkflowNodeRow[];
  links: WorkflowLinkRow[];
  params: WorkflowParamRow[];
  references: WorkflowReferenceRow[];
  redactions: WorkflowRedactionRow[];
  hiddenDisplayCount: number;
  notices: string[];
}

export interface WorkflowReuseSuccessView {
  sequence: "created" | "reused";
  title: string;
  message: string;
  workflowId: string;
}

export interface WorkflowReuseErrorView {
  code: string | null;
  status: number | null;
  title: string;
  message: string;
}

type UnknownRecord = Record<string, unknown>;

interface ScrubState {
  hidden: number;
  redactions: WorkflowRedactionRow[];
}

function isRecord(value: unknown): value is UnknownRecord {
  return typeof value === "object" && value !== null && !Array.isArray(value);
}

function textOf(value: unknown): string {
  if (typeof value === "string") return value.trim();
  if (typeof value === "number" && Number.isFinite(value)) return String(value);
  return "";
}

function clip(value: string, max = 180): string {
  if (value.length <= max) return value;
  return `${value.slice(0, Math.max(1, max - 1))}…`;
}

const SENSITIVE_KEY_FRAGMENTS = [
  "secret",
  "password",
  "passwd",
  "token",
  "apikey",
  "credential",
  "signature",
  "authorization",
  "cookie",
  "sessionid",
  "presigned",
];
const SENSITIVE_EXACT_KEYS = new Set([
  "session",
  "accesskey",
  "secretkey",
  "accesskeyid",
  "cookie",
  "cookies",
  "authorization",
]);

function isSensitiveKey(rawKey: string): boolean {
  const lower = rawKey.trim().toLowerCase();
  if (!lower) return true;
  if (lower.startsWith("x-")) return true;
  const key = lower.replace(/[_\-]/g, "");
  if (!key) return true;
  if (SENSITIVE_EXACT_KEYS.has(key)) return true;
  return SENSITIVE_KEY_FRAGMENTS.some(fragment => key.includes(fragment));
}

const WINDOWS_ABSOLUTE = /^[A-Za-z]:[\\/]/;
const UNIX_ABSOLUTE = /^\/(?:Users|home|var|tmp|opt|mnt|etc)\//;

function isSensitiveValue(rawValue: string): boolean {
  const trimmed = rawValue.trim();
  const lower = trimmed.toLowerCase();
  if (
    lower.startsWith("http://") ||
    lower.startsWith("https://") ||
    lower.startsWith("data:") ||
    lower.startsWith("blob:") ||
    lower.startsWith("s3:") ||
    lower.startsWith("oss:") ||
    lower.startsWith("file:")
  ) {
    return true;
  }
  if (lower.includes("x-amz-signature") || lower.includes("awsaccesskeyid")) return true;
  return WINDOWS_ABSOLUTE.test(trimmed) || UNIX_ABSOLUTE.test(trimmed);
}

function markHidden(scrub: ScrubState, path: string, reason: string): void {
  scrub.hidden += 1;
  scrub.redactions.push({ path, reason, source: "display" });
}

function summarizeScalar(value: string | number | boolean, path: string, scrub: ScrubState): string | null {
  if (typeof value === "string") {
    if (isSensitiveValue(value)) {
      markHidden(scrub, path, "临时地址或本地路径已隐藏");
      return null;
    }
    return clip(value, 160);
  }
  return String(value);
}

function summarizeArray(value: unknown[], path: string, scrub: ScrubState): string | null {
  const parts: string[] = [];
  value.forEach((item, index) => {
    const rendered = summarizeNested(item, `${path}[${index}]`, scrub);
    if (rendered !== null && rendered.length > 0) parts.push(rendered);
  });
  if (!parts.length) return null;
  const shown = parts.slice(0, 5).join("、");
  return `${parts.length} 项：${shown}${parts.length > 5 ? " 等" : ""}`;
}

function summarizeNested(value: unknown, path: string, scrub: ScrubState): string | null {
  if (typeof value === "string" || typeof value === "number" || typeof value === "boolean") {
    return summarizeScalar(value, path, scrub);
  }
  if (Array.isArray(value)) return summarizeArray(value, path, scrub);
  if (isRecord(value)) {
    const pathKey = ["path", "filePath", "workspacePath"].find(key => typeof value[key] === "string");
    if (pathKey) {
      return summarizeScalar(value[pathKey] as string, `${path}.${pathKey}`, scrub);
    }
    const parts: string[] = [];
    for (const [key, child] of Object.entries(value)) {
      if (isSensitiveKey(key)) {
        markHidden(scrub, `${path}.${key}`, "敏感字段已隐藏");
        continue;
      }
      const rendered = summarizeNested(child, `${path}.${key}`, scrub);
      if (rendered !== null && rendered.length > 0) parts.push(`${key}=${rendered}`);
    }
    return parts.length ? parts.join("，") : null;
  }
  return null;
}

function flattenRows(value: UnknownRecord, prefix: string, displayPrefix: string, scrub: ScrubState): WorkflowParamRow[] {
  const rows: WorkflowParamRow[] = [];
  for (const [key, raw] of Object.entries(value)) {
    if (key === "preserveWorkflow") continue;
    const rowKey = prefix ? `${prefix}.${key}` : key;
    const path = `${displayPrefix}.${key}`;
    if (isSensitiveKey(key)) {
      markHidden(scrub, path, "敏感字段已隐藏");
      continue;
    }
    if (typeof raw === "string" || typeof raw === "number" || typeof raw === "boolean") {
      const rendered = summarizeScalar(raw, path, scrub);
      if (rendered !== null) rows.push({ key: rowKey, value: rendered });
      continue;
    }
    if (Array.isArray(raw)) {
      const rendered = summarizeArray(raw, path, scrub);
      if (rendered !== null) rows.push({ key: rowKey, value: rendered });
      continue;
    }
    if (isRecord(raw)) {
      rows.push(...flattenRows(raw, rowKey, path, scrub));
    }
  }
  return rows;
}

function safeLabel(raw: unknown, path: string, scrub: ScrubState, max = 80): string {
  const value = textOf(raw);
  if (!value) return "";
  if (isSensitiveValue(value) || isSensitiveKey(value)) {
    markHidden(scrub, path, "敏感或临时内容已隐藏");
    return "";
  }
  return clip(value, max);
}

function buildNodes(rawNodes: unknown, scrub: ScrubState): WorkflowNodeRow[] {
  if (!Array.isArray(rawNodes)) return [];
  const nodes: WorkflowNodeRow[] = [];
  rawNodes.forEach((raw, index) => {
    if (!isRecord(raw)) return;
    const id = clip(textOf(raw.id), 80) || `node-${index + 1}`;
    const classType = safeLabel(raw.classType, `nodes.${id}.classType`, scrub);
    const title = safeLabel(raw.title, `nodes.${id}.title`, scrub) || classType || id;
    const inputs = isRecord(raw.inputs)
      ? flattenRows(raw.inputs, "", `nodes.${id}.inputs`, scrub)
      : [];
    nodes.push({ id, title, classType, inputs });
  });
  return nodes;
}

function buildLinks(rawLinks: unknown, nodes: WorkflowNodeRow[], scrub: ScrubState): WorkflowLinkRow[] {
  if (!Array.isArray(rawLinks)) return [];
  const labels = new Map<string, string>();
  for (const node of nodes) labels.set(node.id, node.title);
  const links: WorkflowLinkRow[] = [];
  rawLinks.forEach((raw, index) => {
    if (!isRecord(raw)) return;
    const fromNode = textOf(raw.fromNode);
    const toNode = textOf(raw.toNode);
    const toInput = textOf(raw.toInput);
    if (!fromNode || !toNode || !toInput) return;
    if (isSensitiveValue(toInput) || isSensitiveKey(toInput)) {
      markHidden(scrub, `links[${index}].toInput`, "敏感连接参数已隐藏");
      return;
    }
    const fromOutput = typeof raw.fromOutput === "number" && Number.isFinite(raw.fromOutput)
      ? raw.fromOutput
      : 0;
    const fromLabel = labels.get(fromNode) || fromNode;
    const toLabel = labels.get(toNode) || toNode;
    links.push({
      key: `${fromNode}:${fromOutput}->${toNode}:${toInput}:${index}`,
      fromNode,
      fromOutput,
      toNode,
      toInput,
      fromLabel,
      toLabel,
      label: `${fromLabel} → ${toLabel} · ${toInput}（输出 ${fromOutput}）`,
    });
  });
  return links;
}

function kindLabel(kind: string, mediaKind: string): string {
  if (kind === "workflow_version") return "工作流版本";
  if (kind === "input") {
    if (mediaKind === "image") return "图片输入";
    if (mediaKind === "video") return "视频输入";
    if (mediaKind === "audio") return "音频输入";
    if (mediaKind === "file") return "文件输入";
    return "输入素材";
  }
  return "引用";
}

function referenceStatusLabel(
  state: WorkflowState,
  code: string,
  status: string,
  available: boolean,
): string {
  if (state === "access-denied") return "无权访问";
  if (state === "unavailable") return "版本不可用";
  if (code === "INPUT_MISSING" || code === "INPUT_UNAVAILABLE") return "已失效或无权访问";
  if (code === "WORKFLOW_ACCESS_DENIED") return "无权访问";
  if (code === "WORKFLOW_UNAVAILABLE") return "版本不可用";
  if (available) return "可用";
  if (status === "UNAVAILABLE") return "不可用";
  return code || status || "状态未知";
}

function buildReferences(rawReferences: unknown, state: WorkflowState, scrub: ScrubState): WorkflowReferenceRow[] {
  if (!Array.isArray(rawReferences)) return [];
  const rows: WorkflowReferenceRow[] = [];
  rawReferences.forEach((raw, index) => {
    if (!isRecord(raw)) return;
    const kind = textOf(raw.kind) || "reference";
    if (state === "access-denied" && kind !== "workflow_version") return;
    if (state === "unavailable" && kind !== "workflow_version") return;
    const mediaKind = textOf(raw.mediaKind).toLowerCase();
    const code = textOf(raw.code).toUpperCase();
    const status = textOf(raw.status).toUpperCase();
    let available = status === "AVAILABLE" && !code;
    if (state === "access-denied" || state === "unavailable") available = false;
    let targetLabel = "引用";
    if (state === "access-denied") {
      targetLabel = "受限工作流版本";
    } else if (state === "unavailable") {
      targetLabel = "上游工作流版本";
    } else if (kind === "workflow_version") {
      const workflowId = safeLabel(raw.workflowId, `references[${index}].workflowId`, scrub, 100);
      const versionId = safeLabel(raw.versionId ?? raw.id, `references[${index}].versionId`, scrub, 100);
      const modelId = safeLabel(raw.modelId, `references[${index}].modelId`, scrub, 100);
      const versionNumber = typeof raw.versionNumber === "number" && Number.isFinite(raw.versionNumber)
        ? `v${raw.versionNumber}`
        : "";
      targetLabel = [workflowId, versionNumber || versionId, modelId ? `模型 ${modelId}` : ""]
        .filter(Boolean)
        .join(" · ") || "工作流版本";
    } else if (kind === "input") {
      const path = textOf(raw.path);
      if (!path || isSensitiveValue(path) || isSensitiveKey(path)) {
        markHidden(scrub, `references[${index}].path`, "临时地址或本地路径已隐藏");
        targetLabel = "[已隐藏]";
        available = false;
      } else {
        targetLabel = clip(path, 160);
      }
    } else {
      targetLabel = safeLabel(raw.id ?? raw.path, `references[${index}].target`, scrub, 120) || "引用";
    }
    rows.push({
      key: `${kind}-${index}`,
      kind,
      kindLabel: kindLabel(kind, mediaKind),
      targetLabel,
      statusLabel: available
        ? "可用"
        : referenceStatusLabel(state, code, status, available),
      available,
    });
  });
  return rows;
}

function serverRedactions(raw: unknown): WorkflowRedactionRow[] {
  if (!Array.isArray(raw)) return [];
  const rows: WorkflowRedactionRow[] = [];
  raw.forEach((item, index) => {
    if (!isRecord(item)) return;
    const path = clip(textOf(item.path) || `redactions[${index}]`, 160);
    const reason = clip(textOf(item.reason) || "不可保存的敏感内容", 160);
    rows.push({ path, reason, source: "server" });
  });
  return rows;
}

function buildWorkflowLabel(rawMeta: unknown, scrub: ScrubState): string {
  if (!isRecord(rawMeta)) return "上游工作流";
  const workflowId = safeLabel(rawMeta.workflowId, "workflow.workflowId", scrub, 100);
  const versionId = safeLabel(rawMeta.versionId, "workflow.versionId", scrub, 100);
  const modelId = safeLabel(rawMeta.modelId, "workflow.modelId", scrub, 100);
  const versionNumber = typeof rawMeta.versionNumber === "number" && Number.isFinite(rawMeta.versionNumber)
    ? `v${rawMeta.versionNumber}`
    : "";
  return [workflowId || "上游工作流", versionNumber || versionId, modelId ? `模型 ${modelId}` : ""]
    .filter(Boolean)
    .join(" · ");
}

function saveLabel(raw: UnknownRecord): string {
  const saveStatus = textOf(raw.saveStatus).toUpperCase();
  if (saveStatus === "COMPLETE") return "保存完整";
  if (!saveStatus) return "保存状态未知";
  return "保存不完整";
}

function blockedView(state: "access-denied" | "unavailable", title: string, message: string): WorkflowView {
  return {
    state,
    tone: "error",
    title,
    statusLabel: state === "access-denied" ? "无权访问" : "不可用",
    saveLabel: "保存状态未知",
    message,
    canReuse: false,
    workflowLabel: state === "access-denied" ? "受限的上游工作流" : "上游工作流",
    nodes: [],
    links: [],
    params: [],
    references: [],
    redactions: [],
    hiddenDisplayCount: 0,
    notices: [message],
  };
}

function deniedView(raw: UnknownRecord): WorkflowView {
  const scrub: ScrubState = { hidden: 0, redactions: [] };
  const references = buildReferences(raw.references, "access-denied", scrub);
  return {
    ...blockedView(
      "access-denied",
      "无权访问上游工作流",
      "当前用户无权访问该上游工作流或其引用内容，未展示受限内容。",
    ),
    saveLabel: saveLabel(raw),
    references,
  };
}

function unavailableView(raw: UnknownRecord, message: string): WorkflowView {
  const scrub: ScrubState = { hidden: 0, redactions: [] };
  const references = buildReferences(raw.references, "unavailable", scrub);
  return {
    ...blockedView("unavailable", "上游工作流不可用", message),
    saveLabel: saveLabel(raw),
    references,
  };
}

/** 根据详情接口返回的 hasWorkflow/workflow 得到脱敏展示模型；未保存快照时返回 null。 */
export function describeWorkflowInspection(
  asset: Pick<AssetView, "hasWorkflow" | "workflow"> | null | undefined,
): WorkflowView | null {
  if (!asset || asset.hasWorkflow !== true) return null;
  const raw = asset.workflow;
  if (!raw || !isRecord(raw)) {
    return blockedView("unavailable", "上游工作流不可用", "上游工作流快照缺失或已损坏，无法读取。");
  }
  const status = textOf(raw.status).toUpperCase();
  const code = textOf(raw.code).toUpperCase();
  if (status === "WORKFLOW_ACCESS_DENIED" || code === "WORKFLOW_ACCESS_DENIED") {
    return deniedView(raw);
  }
  if (status === "WORKFLOW_UNAVAILABLE" || code === "WORKFLOW_UNAVAILABLE") {
    return unavailableView(raw, "上游工作流或版本已过期或不可用，无法读取。");
  }
  if (status !== "AVAILABLE" && status !== "INPUT_UNAVAILABLE") {
    return unavailableView(raw, "上游工作流快照不可用，无法读取。");
  }
  const rawSave = textOf(raw.saveStatus).toUpperCase();
  if (rawSave && rawSave !== "COMPLETE") {
    return unavailableView(raw, "上游工作流快照不完整，无法读取。");
  }

  const inputUnavailable = status === "INPUT_UNAVAILABLE" || code === "INPUT_UNAVAILABLE";
  const state: WorkflowState = inputUnavailable ? "input-unavailable" : "available";
  const scrub: ScrubState = { hidden: 0, redactions: [] };
  const serverRows = serverRedactions(raw.redactions);
  const nodes = buildNodes(raw.nodes, scrub);
  const links = buildLinks(raw.links, nodes, scrub);
  const params = isRecord(raw.params) ? flattenRows(raw.params, "", "params", scrub) : [];
  const references = buildReferences(raw.references, state, scrub);
  const workflowLabel = buildWorkflowLabel(raw.workflow, scrub);
  const canReuse = !inputUnavailable && raw.canReuse === true;

  const notices: string[] = [];
  let message = "";
  if (inputUnavailable) {
    message = textOf(raw.message) || "部分上游输入素材已失效或无权访问，无法复用该工作流。";
    notices.push(clip(message, 300));
    if (Array.isArray(raw.issues)) {
      for (const issue of raw.issues) {
        const line = textOf(issue);
        if (line) notices.push(clip(line, 240));
      }
    }
  } else {
    message = textOf(raw.message) || "上游工作流快照可用，可按快照复用为可编辑工作流。";
    if (Array.isArray(raw.issues)) {
      for (const issue of raw.issues) {
        const line = textOf(issue);
        if (line) notices.push(clip(line, 240));
      }
    }
  }
  if (serverRows.length > 0) {
    notices.push(`已剔除 ${serverRows.length} 项不可保存的敏感或临时内容，仅展示脱敏后的快照。`);
  }
  if (scrub.hidden > 0) {
    notices.push(`展示时已隐藏 ${scrub.hidden} 项敏感字段、临时地址或本地路径。`);
  }

  return {
    state,
    tone: inputUnavailable ? "warn" : "ok",
    title: inputUnavailable ? "上游输入已失效或无权访问" : "上游工作流可用",
    statusLabel: inputUnavailable ? "输入已失效" : "可用",
    saveLabel: saveLabel(raw),
    message: clip(message, 300),
    canReuse,
    workflowLabel,
    nodes: inputUnavailable || state === "available" ? nodes : [],
    links,
    params,
    references,
    redactions: [...serverRows, ...scrub.redactions],
    hiddenDisplayCount: scrub.hidden,
    notices,
  };
}

/** 只有服务端判定可用且前端状态为 available 时才允许发起复用。 */
export function isWorkflowReusable(view: WorkflowView | null | undefined): boolean {
  return view !== null && view !== undefined && view.state === "available" && view.canReuse === true;
}

/** 幂等复用编号；每次点击「复用」生成一次，重试同一次请求才复用同一编号。 */
export function newWorkflowReuseKey(): string {
  const cryptoApi = globalThis.crypto;
  if (cryptoApi && typeof cryptoApi.randomUUID === "function") {
    return `wf-${cryptoApi.randomUUID()}`;
  }
  return `wf-${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 12)}`;
}

export function describeWorkflowReuseSuccess(result: WorkflowReuseResult): WorkflowReuseSuccessView {
  const meta = isRecord(result.workflow) ? result.workflow : {};
  const workflowId = textOf(meta.id) || "新工作流";
  const name = textOf(meta.name);
  const label = name || workflowId;
  if (result.created) {
    return {
      sequence: "created",
      title: "已创建可编辑工作流",
      message: `已按快照创建可编辑工作流「${clip(label, 100)}」，可在工作流列表中继续编辑。`,
      workflowId: textOf(meta.id),
    };
  }
  return {
    sequence: "reused",
    title: "已复用已有工作流",
    message: `未重复创建：本次复用了之前按该快照创建的工作流「${clip(label, 100)}」（${clip(workflowId, 100)}）。`,
    workflowId: textOf(meta.id),
  };
}

function reuseServerMessage(error: unknown): string {
  if (!isRecord(error)) return "";
  const response = error.response;
  if (!isRecord(response)) return "";
  const data = response.data;
  if (!isRecord(data)) return "";
  if (typeof data.message === "string" && data.message.trim()) return data.message.trim();
  if (isRecord(data.data) && typeof data.data.message === "string") return data.data.message.trim();
  return "";
}

export function describeWorkflowReuseError(
  error: unknown,
  fallback = "复用上游工作流失败，请稍后重试。",
): WorkflowReuseErrorView {
  const code = assetErrorCode(error);
  const status = assetErrorStatus(error);
  const base = { code, status, title: "复用上游工作流失败" };
  if (code === "WORKFLOW_ACCESS_DENIED") {
    return { ...base, message: "当前账号无权访问该上游工作流或其引用内容，无法复用。" };
  }
  if (code === "ASSET_NOT_FOUND" || status === 404) {
    return { ...base, title: "素材不可用", message: "素材不存在或当前账号无权查看，无法复用。" };
  }
  if (code === "INPUT_UNAVAILABLE") {
    return { ...base, title: "上游输入不可用", message: "上游输入素材已失效或无权访问，无法复用该工作流。" };
  }
  if (code === "WORKFLOW_NOT_SAVED") {
    return { ...base, title: "未保存上游工作流", message: "该素材未保存上游工作流快照，无法复用。" };
  }
  if (code === "WORKFLOW_UNAVAILABLE") {
    return { ...base, title: "上游工作流不可用", message: "上游工作流或版本已过期或不可用，无法复用。" };
  }
  if (code === "IDEMPOTENCY_CONFLICT") {
    return { ...base, title: "复用请求冲突", message: "复用请求与已有记录冲突，请重新发起。" };
  }
  if (code === "IDEMPOTENCY_KEY_REQUIRED" || code === "INVALID_IDEMPOTENCY_KEY") {
    return { ...base, title: "缺少复用请求编号", message: "缺少复用请求编号，请重试。" };
  }
  if (status === 403) {
    return { ...base, message: "当前账号无权复用该上游工作流或其引用内容。" };
  }
  const serverMessage = reuseServerMessage(error);
  if (serverMessage) return { ...base, message: serverMessage };
  if (isRecord(error) && error.isAxiosError === true && !isRecord(error.response)) {
    return { ...base, title: "网络异常", message: "网络异常，请检查网络连接后重试。" };
  }
  if (error instanceof Error && error.message.trim()) {
    return { ...base, message: error.message.trim() };
  }
  return { ...base, message: fallback };
}

/** 生成后补充保存上游工作流失败时的明确提示（不展示原始内部拒绝理由）。 */
export function describeWorkflowSaveError(error: unknown): WorkflowReuseErrorView {
  const code = assetErrorCode(error);
  const status = assetErrorStatus(error);
  const base = { code, status, title: "保存上游工作流失败" };
  if (code === "WORKFLOW_NOT_AVAILABLE") {
    return { ...base, title: "无法保存上游工作流", message: "该产物没有可保存的上游工作流。" };
  }
  if (code === "UNAUTHORIZED_UPSTREAM_REFERENCE") {
    return { ...base, message: "上游输入引用了不可保存的路径或临时地址，无法保存上游工作流。" };
  }
  if (code === "WORKFLOW_ACCESS_DENIED" || status === 403) {
    return { ...base, message: "当前账号无权保存该上游工作流或其引用内容。" };
  }
  if (code === "WORKFLOW_UNAVAILABLE" || status === 409) {
    return { ...base, message: "上游工作流或版本已过期或不可用，无法保存。" };
  }
  const serverMessage = reuseServerMessage(error);
  if (serverMessage) return { ...base, message: serverMessage };
  if (isRecord(error) && error.isAxiosError === true && !isRecord(error.response)) {
    return { ...base, title: "网络异常", message: "网络异常，请检查网络连接后重试。" };
  }
  if (error instanceof Error && error.message.trim()) {
    return { ...base, message: error.message.trim() };
  }
  return { ...base, message: "保存上游工作流失败，请稍后重试。" };
}
