/**
 * #57 画布节点保存到素材库的纯逻辑：
 * - 解析节点输出是否带有自动收录的稳定 assetId（媒体输出值、显式字段或旧输出回落）；
 * - 已在素材库中的生成产物保存时走原地精选/跨空间复制（/save），普通输出沿用上传流程；
 * - 是否允许保存到当前项目、保存弹窗默认范围，以及默认不保留上游工作流的严格布尔规则。
 */

import type { NodeOutput } from "@/nodes/nodeCore/values";
import type { AssetScope } from "./types";

export type NodeSaveOutput = {
  label: string;
  output: NodeOutput;
  assetId?: string | null;
};

export type SaveGeneratedPayload = {
  scope: AssetScope;
  projectId: number | null;
  name: string;
  folderId: string | null;
  preserveWorkflow: boolean;
};

export type NodeSaveRequest =
  | { kind: "save-generated"; assetId: string; payload: SaveGeneratedPayload }
  | { kind: "upload" };

export const SAVE_WORKFLOW_HINT =
  "默认不保存上游工作流；勾选后按当前账号的授权校验上游工作流与输入引用，并保存脱敏后的工作流快照（不含凭据、令牌、临时地址与本地路径）。";

const PROJECT_WRITE_ROLES = new Set(["owner", "manager", "editor"]);

function cleanText(value: unknown): string {
  return typeof value === "string" ? value.trim() : "";
}

/** 项目保存范围仅对当前项目的可写成员开放；无项目或只读成员只能保存到个人。 */
export function canSaveToProject(
  projectId: number | null | undefined,
  role: string | null | undefined,
): boolean {
  if (projectId == null || !Number.isSafeInteger(projectId) || projectId <= 0) return false;
  const normalized = cleanText(role).toLowerCase();
  return normalized === "" || PROJECT_WRITE_ROLES.has(normalized);
}

export function defaultNodeSaveScope(
  activeScope: AssetScope | string | null | undefined,
  projectId: number | null | undefined,
  role: string | null | undefined,
): AssetScope {
  return activeScope === "project" && canSaveToProject(projectId, role) ? "project" : "personal";
}

/**
 * 从节点输出提取自动收录的稳定 assetId：优先显式字段，其次媒体输出值上的 assetId，
 * 最后回落到调用方提供的节点级 assetId（例如文本节点生成结果）；空值一律视为无。
 */
export function resolveNodeOutputAssetId(
  item: { label?: string; output?: NodeOutput | null; assetId?: string | null },
  fallback?: string | null,
): string | undefined {
  const explicit = cleanText(item?.assetId);
  if (explicit) return explicit;
  const output = item?.output;
  if (output && typeof output.value === "object" && output.value !== null) {
    const valueId = cleanText((output.value as { assetId?: unknown }).assetId);
    if (valueId) return valueId;
  }
  const fallbackId = cleanText(fallback);
  return fallbackId || undefined;
}

export function buildNodeSaveRequest(input: {
  assetId?: string | null;
  targetScope: AssetScope;
  targetProjectId?: number | null;
  activeProjectId?: number | null;
  name: string;
  folderId?: string | null;
  preserveWorkflow?: unknown;
}): NodeSaveRequest {
  const assetId = cleanText(input.assetId);
  if (!assetId) return { kind: "upload" };
  const scope: AssetScope = input.targetScope === "project" ? "project" : "personal";
  const projectId = scope === "project" ? input.targetProjectId ?? input.activeProjectId ?? null : null;
  const folder = cleanText(input.folderId);
  return {
    kind: "save-generated",
    assetId,
    payload: {
      scope,
      projectId,
      name: cleanText(input.name),
      folderId: folder || null,
      preserveWorkflow: input.preserveWorkflow === true,
    },
  };
}
