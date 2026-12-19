import axios from "axios";
import {
  parseCanvasModelSelection,
  type ComfyUiCustomParameter,
  type ComfyUiReferenceInputsConfig,
  type ComfyUiValidationResult,
  type ComfyUiWorkflow,
  type ComfyUiWorkflowDefinition,
  type ComfyUiWorkflowMediaType,
} from "./comfyUiWorkflowApi";
import type { MediaProvider } from "./types";

export type ComfyUiBuiltinPreset = {
  presetId: string;
  familyId: string;
  familyLabel: string;
  modelId: string;
  name: string;
  mediaType: ComfyUiWorkflowMediaType;
  generationMode: string;
  description: string;
  legacyProviderId: string | null;
  legacyModelId: string | null;
  imageSizes?: string[];
  imageRatios?: string[];
  supportedRatios?: string[];
  supportedResolutions?: string[];
  supportedDurations?: number[];
  supportsAudio?: boolean | "optional";
  customParameters?: ComfyUiCustomParameter[];
  referenceInputs?: ComfyUiReferenceInputsConfig;
};

export type ComfyUiBuiltinPresetFamily = {
  familyId: string;
  familyLabel: string;
  description: string;
  legacyProviderId: string | null;
  defaultEndpointUrl: string;
  presets: ComfyUiBuiltinPreset[];
};

export type ComfyUiPresetCatalog = {
  families: ComfyUiBuiltinPresetFamily[];
  presets: ComfyUiBuiltinPreset[];
};

export type ComfyUiPresetInstallResult = {
  presetId: string;
  familyId: string;
  modelId: string;
  instanceId: string;
  alreadyExisted: boolean;
  published: boolean;
  publishError: string | null;
  validation: ComfyUiValidationResult | null;
  workflow: ComfyUiWorkflow;
};

export type ComfyUiFamilyInstallResult = {
  familyId: string;
  familyLabel: string;
  instanceId: string;
  totalCount: number;
  installedCount: number;
  publishedCount: number;
  items: ComfyUiPresetInstallResult[];
};

export type LegacyMigrationStatus =
  | "migrated"
  | "failed"
  | "manual_required"
  | "unadapted"
  | "preserved";

export type LegacyMigrationProviderKind =
  | "known_comfyui"
  | "custom_script"
  | "cloud"
  | "http_declarative";

export type LegacyModelAlias = {
  legacyProviderId: string;
  legacyModelId: string;
  targetInstanceId: string;
  targetWorkflowId: string;
  targetModelId: string;
};

export type LegacyProviderMigrationItem = {
  legacyProviderId: string;
  legacyFileName: string | null;
  legacyLabel: string;
  providerKind: LegacyMigrationProviderKind;
  status: LegacyMigrationStatus;
  targetInstanceId: string | null;
  targetServiceKey: string | null;
  targetMode: string | null;
  errorMessage: string | null;
  details: Record<string, unknown> | null;
  originalConfigSnapshot: {
    providerId?: string;
    fileName?: string;
    label?: string;
    enabled?: boolean;
    config?: Record<string, unknown>;
    modelIds?: string[];
  } | null;
  canRetry: boolean;
  canManualMigrate: boolean;
  aliases: LegacyModelAlias[];
  migratedAt: string | null;
  updatedAt: string | null;
};

export type LegacyMigrationSummary = {
  total: number;
  migrated: number;
  failed: number;
  manualRequired: number;
  unadapted: number;
  preserved: number;
};

export type LegacyMigrationResponse = {
  summary: LegacyMigrationSummary;
  items: LegacyProviderMigrationItem[];
};

export type CanvasModelMatchable = {
  providerId: string;
  modelId: string;
  legacyAliases?: { providerId: string; modelId: string }[];
};

const FORBIDDEN_SCRIPT_KEYS = new Set([
  "script",
  "code",
  "eval",
  "function",
  "handler",
  "execute",
  "js",
  "ts",
  "sourceCode",
]);

const noCacheHeaders = { "Cache-Control": "no-cache" };

/**
 * 在统一媒体模型目录中匹配画布节点保存的模型选择：
 * 1. 先按精确 [providerId, modelId] 匹配；
 * 2. 若未直接命中，则按后端返回的 legacyAliases 匹配旧画布引用（如 ["qwenImage21Local","qwenImage21Text"]）。
 */
export function findCanvasMediaModel<T extends CanvasModelMatchable>(
  models: readonly T[],
  rawModelValue: string | undefined,
): T | undefined {
  if (!rawModelValue) return undefined;
  const direct = models.find((item) => JSON.stringify([item.providerId, item.modelId]) === rawModelValue);
  if (direct) return direct;

  const parsed = parseCanvasModelSelection(rawModelValue);
  if (!parsed) return undefined;
  return models.find((item) =>
    item.legacyAliases?.some(
      (alias) => alias.providerId === parsed.providerId && alias.modelId === parsed.modelId,
    ),
  );
}

/**
 * 计算下拉框绑定值：当旧画布引用命中迁移别名时展示已迁移模型的标准选项值，
 * 避免下拉框显示原始 JSON 字符串或误报「暂不可用」；未命中时保留原值。
 */
export function resolveCanvasModelSelectValue<T extends CanvasModelMatchable>(
  models: readonly T[],
  rawModelValue: string | undefined,
): string {
  if (!rawModelValue) return "";
  const matched = findCanvasMediaModel(models, rawModelValue);
  if (!matched) return rawModelValue;
  return JSON.stringify([matched.providerId, matched.modelId]);
}

export function getLegacyMigrationStatusMeta(status: LegacyMigrationStatus | string): {
  label: string;
  type: "success" | "danger" | "warning" | "info";
} {
  switch (status) {
    case "migrated":
      return { label: "已迁移", type: "success" };
    case "failed":
      return { label: "迁移失败", type: "danger" };
    case "manual_required":
      return { label: "需手动迁移", type: "warning" };
    case "unadapted":
      return { label: "待后续适配", type: "info" };
    case "preserved":
      return { label: "已保留", type: "info" };
    default:
      return { label: status || "未知状态", type: "info" };
  }
}

export function getLegacyProviderKindLabel(kind: LegacyMigrationProviderKind | string): string {
  switch (kind) {
    case "known_comfyui":
      return "旧 ComfyUI 供应商";
    case "custom_script":
      return "自定义旧脚本";
    case "cloud":
      return "云供应商";
    default:
      return "HTTP 供应商";
  }
}

function containsForbiddenScriptKey(node: unknown): string | null {
  if (!node || typeof node !== "object") return null;
  if (Array.isArray(node)) {
    for (const item of node) {
      const hit = containsForbiddenScriptKey(item);
      if (hit) return hit;
    }
    return null;
  }
  for (const [key, value] of Object.entries(node as Record<string, unknown>)) {
    if (FORBIDDEN_SCRIPT_KEYS.has(key)) return key;
    const hit = containsForbiddenScriptKey(value);
    if (hit) return hit;
  }
  return null;
}

export function parseManualComfyUiDefinitionJson(rawText: string): {
  definition: ComfyUiWorkflowDefinition | null;
  error: string;
} {
  const trimmed = rawText.trim();
  if (!trimmed) {
    return { definition: null, error: "请粘贴声明式 ComfyUI 工作流定义 JSON" };
  }
  let parsed: unknown;
  try {
    parsed = JSON.parse(trimmed);
  } catch {
    return { definition: null, error: "内容不是合法的 JSON 格式（不支持导入脚本）" };
  }
  if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) {
    return { definition: null, error: "声明式工作流定义根节点必须是 JSON 对象" };
  }
  const scriptKey = containsForbiddenScriptKey(parsed);
  if (scriptKey) {
    return { definition: null, error: `检测到禁止的脚本字段「${scriptKey}」，不允许脚本执行` };
  }
  const obj = parsed as Record<string, unknown>;
  if (!obj.workflowJson || typeof obj.workflowJson !== "object" || Array.isArray(obj.workflowJson)) {
    return {
      definition: null,
      error: "声明式工作流定义必须包含 workflowJson（ComfyUI API 格式节点图）",
    };
  }
  if (Array.isArray((obj.workflowJson as Record<string, unknown>).nodes)) {
    return {
      definition: null,
      error: "workflowJson 不能是 ComfyUI 画布 UI 格式（含 nodes 数组），请使用 Save (API Format) JSON",
    };
  }
  if (typeof obj.modelId !== "string" || !obj.modelId.trim()) {
    return { definition: null, error: "声明式工作流定义缺少 modelId" };
  }
  if (typeof obj.name !== "string" || !obj.name.trim()) {
    return { definition: null, error: "声明式工作流定义缺少 name" };
  }
  if (!Array.isArray(obj.outputs) || obj.outputs.length === 0) {
    return { definition: null, error: "声明式工作流定义至少需要声明一个 outputs 输出节点" };
  }
  return { definition: obj as unknown as ComfyUiWorkflowDefinition, error: "" };
}

export function validateManualHttpTemplateJson(rawText: string, expectedProviderId: string): string {
  const trimmed = rawText.trim();
  if (!trimmed) {
    return "请粘贴或导入声明式 HTTP JSON 模板";
  }
  let parsed: unknown;
  try {
    parsed = JSON.parse(trimmed);
  } catch {
    return "声明式 HTTP 模板必须是合法 JSON 格式（不支持 .ts 脚本）";
  }
  if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) {
    return "模板根节点必须为 JSON 对象";
  }
  const obj = parsed as Record<string, unknown>;
  if (typeof obj.protocol === "string" && obj.protocol.trim().toLowerCase() === "comfyui") {
    return "ComfyUI 协议模板请切换到「迁移为 ComfyUI 工作流」标签页导入";
  }
  const id = typeof obj.id === "string" ? obj.id.trim() : "";
  if (id !== expectedProviderId) {
    return `模板 id（${id || "<空>"}）必须与原旧供应商 ID（${expectedProviderId}）保持一致`;
  }
  if (typeof obj.baseUrl !== "string" || !obj.baseUrl.trim()) {
    return "模板缺少有效的 baseUrl";
  }
  if (!obj.endpoints || typeof obj.endpoints !== "object" || Array.isArray(obj.endpoints) || Object.keys(obj.endpoints).length === 0) {
    return "模板至少需要配置一个 endpoints（image/video/audio）";
  }
  return "";
}

export async function listComfyUiPresets(): Promise<ComfyUiPresetCatalog> {
  const { data } = await axios.get<{ code: number; data: ComfyUiPresetCatalog; message?: string }>(
    "/api/comfyui/presets",
    { headers: noCacheHeaders },
  );
  if (data.code !== 200 || !data.data) {
    throw new Error(data.message || "读取内置工作流预设失败");
  }
  return data.data;
}

export async function installComfyUiPreset(
  instanceId: string,
  presetId: string,
  options?: { scope?: "personal" | "public"; autoPublish?: boolean },
): Promise<ComfyUiPresetInstallResult> {
  const { data } = await axios.post<{ code: number; data: ComfyUiPresetInstallResult; message?: string }>(
    `/api/comfyui/instances/${encodeURIComponent(instanceId)}/presets/${encodeURIComponent(presetId)}/install`,
    options ?? {},
    { timeout: 30000 },
  );
  if (data.code !== 200 || !data.data) {
    throw new Error(data.message || "安装内置工作流预设失败");
  }
  return data.data;
}

export async function installComfyUiPresetFamily(
  instanceId: string,
  familyId: string,
  options?: { scope?: "personal" | "public"; autoPublish?: boolean },
): Promise<ComfyUiFamilyInstallResult> {
  const { data } = await axios.post<{ code: number; data: ComfyUiFamilyInstallResult; message?: string }>(
    `/api/comfyui/instances/${encodeURIComponent(instanceId)}/preset-families/${encodeURIComponent(familyId)}/install`,
    options ?? {},
    { timeout: 45000 },
  );
  if (data.code !== 200 || !data.data) {
    throw new Error(data.message || "安装内置工作流预设包失败");
  }
  return data.data;
}

export async function listLegacyMigrations(autoRun = true): Promise<LegacyMigrationResponse> {
  const { data } = await axios.get<{ code: number; data: LegacyMigrationResponse; message?: string }>(
    `/api/comfyui/migrations?autoRun=${autoRun ? "true" : "false"}`,
    { headers: noCacheHeaders, timeout: 35000 },
  );
  if (data.code !== 200 || !data.data) {
    throw new Error(data.message || "读取旧供应商迁移状态失败");
  }
  return data.data;
}

export async function runAutoLegacyMigration(options?: {
  legacyProviderIds?: string[];
  endpointOverrides?: Record<string, string>;
  targetInstanceId?: string;
}): Promise<LegacyMigrationResponse> {
  const { data } = await axios.post<{ code: number; data: LegacyMigrationResponse; message?: string }>(
    "/api/comfyui/migrations/auto",
    options ?? {},
    { timeout: 45000 },
  );
  if (data.code !== 200 || !data.data) {
    throw new Error(data.message || "执行旧供应商自动迁移失败");
  }
  return data.data;
}

export async function retryLegacyMigration(
  legacyProviderId: string,
  options?: { endpointUrl?: string; targetInstanceId?: string },
): Promise<LegacyProviderMigrationItem> {
  const { data } = await axios.post<{ code: number; data: LegacyProviderMigrationItem; message?: string }>(
    `/api/comfyui/migrations/${encodeURIComponent(legacyProviderId)}/retry`,
    options ?? {},
    { timeout: 45000 },
  );
  if (data.code !== 200 || !data.data) {
    throw new Error(data.message || "重试旧供应商迁移失败");
  }
  return data.data;
}

export async function manualMigrateLegacyProvider(
  legacyProviderId: string,
  payload:
    | {
        mode: "comfyui";
        instanceId: string;
        definition: ComfyUiWorkflowDefinition;
        legacyModelId?: string;
        legacyModelIds?: string[];
        publish?: boolean;
      }
    | {
        mode: "http";
        source: string;
      },
): Promise<{
  migration: LegacyProviderMigrationItem;
  workflow?: ComfyUiWorkflow;
  provider?: MediaProvider | null;
}> {
  const { data } = await axios.post<{
    code: number;
    data: {
      migration: LegacyProviderMigrationItem;
      workflow?: ComfyUiWorkflow;
      provider?: MediaProvider | null;
    };
    message?: string;
  }>(`/api/comfyui/migrations/${encodeURIComponent(legacyProviderId)}/manual`, payload, { timeout: 35000 });
  if (data.code !== 200 || !data.data) {
    throw new Error(data.message || "手动迁移旧供应商失败");
  }
  return data.data;
}
