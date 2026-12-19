import axios from "axios";

export type ComfyUiWorkflowScope = "public" | "personal";
export type ComfyUiWorkflowMediaType = "image" | "video" | "audio";
export type ComfyUiWorkflowStatus = "draft" | "published";
export type ComfyUiCustomParamType = "string" | "integer" | "number" | "boolean" | "select";
export type ComfyUiBindingKind = "fixed" | "input";

export type ComfyUiCustomParameter = {
  name: string;
  label?: string;
  type: ComfyUiCustomParamType;
  required?: boolean;
  default?: unknown;
  min?: number;
  max?: number;
  options?: string[];
  description?: string;
};

export type ComfyUiWorkflowBinding = {
  nodeId: string;
  inputName: string;
  kind: ComfyUiBindingKind;
  source?: string;
  value?: unknown;
};

export type ComfyUiWorkflowOutput = {
  nodeId: string;
  mediaType: ComfyUiWorkflowMediaType;
  field?: string;
};

export type ComfyUiWorkflowDefinition = {
  name: string;
  modelId: string;
  mediaType: ComfyUiWorkflowMediaType;
  generationMode: string;
  description?: string;
  workflowJson: Record<string, { class_type: string; inputs?: Record<string, unknown> }>;
  inputs?: {
    prompt?: { enabled?: boolean; required?: boolean };
    negativePrompt?: { enabled?: boolean; required?: boolean; default?: string };
    imageSizes?: string[];
    imageRatios?: string[];
    customParameters?: ComfyUiCustomParameter[];
  };
  bindings: ComfyUiWorkflowBinding[];
  outputs: ComfyUiWorkflowOutput[];
};

export type ComfyUiValidationIssue = {
  code: string;
  path: string;
  message: string;
};

export type ComfyUiValidationResult = {
  valid: boolean;
  checkedAt?: string;
  instanceReachable?: boolean;
  errors: ComfyUiValidationIssue[];
  warnings?: ComfyUiValidationIssue[];
  summary?: {
    nodeCount?: number;
    bindingCount?: number;
    checkedModels?: string[];
  };
};

export type ComfyUiWorkflowVersion = {
  id: string;
  workflowId: string;
  versionNumber: number;
  modelId: string;
  mediaType: ComfyUiWorkflowMediaType;
  generationMode: string;
  publishedBy: number | null;
  createdAt: string | null;
};

export type ComfyUiWorkflow = {
  id: string;
  instanceId: string;
  scope: ComfyUiWorkflowScope;
  ownerUserId: number | null;
  modelId: string;
  name: string;
  mediaType: ComfyUiWorkflowMediaType;
  generationMode: string;
  status: ComfyUiWorkflowStatus;
  publishedVersionId: string | null;
  publishedVersionNumber: number;
  enabled: boolean;
  hasUnpublishedChanges: boolean;
  lastValidation: ComfyUiValidationResult | null;
  copiedFromWorkflowId: string | null;
  revision: string;
  canEdit: boolean;
  canDelete: boolean;
  canPublish: boolean;
  canCopy: boolean;
  canToggleEnabled: boolean;
  draftDefinition: ComfyUiWorkflowDefinition | null;
  publishedDefinition: ComfyUiWorkflowDefinition | null;
  versions?: ComfyUiWorkflowVersion[];
  createdAt: string | null;
  updatedAt: string | null;
};

export type ComfyUiDryRunResult = {
  workflowId: string;
  instanceId: string;
  modelId: string;
  mediaType: ComfyUiWorkflowMediaType;
  usedDraft: boolean;
  versionNumber: number;
  promptId?: string;
  mimeType?: string;
  fileName?: string;
  dataUrl?: string;
  byteSize?: number;
  files?: { path: string; mimeType: string; mediaType: ComfyUiWorkflowMediaType }[];
};

export type ParsedComfyUiNode = {
  nodeId: string;
  classType: string;
  inputKeys: string[];
};

export type ParsedComfyUiGraphResult = {
  graph: Record<string, { class_type: string; inputs?: Record<string, unknown> }> | null;
  nodes: ParsedComfyUiNode[];
  suggestedOutputNodeId: string;
  error: string;
};

export type ComfyUiCustomParamFormItem = {
  name: string;
  label: string;
  type: ComfyUiCustomParamType;
  required: boolean;
  default: string | number;
  min?: number;
  max?: number;
  optionsText?: string;
};

export type ComfyUiBindingFormItem = {
  nodeId: string;
  inputName: string;
  kind: ComfyUiBindingKind;
  source: string;
  valueText: string;
};

export type ComfyUiWorkflowDraftForm = {
  scope: ComfyUiWorkflowScope;
  name: string;
  modelId: string;
  mediaType: ComfyUiWorkflowMediaType;
  generationMode: string;
  description: string;
  workflowJsonText: string;
  promptRequired: boolean;
  negativePromptEnabled: boolean;
  negativePromptDefault: string;
  imageSizes: string[];
  imageRatios: string[];
  customParameters: ComfyUiCustomParamFormItem[];
  bindings: ComfyUiBindingFormItem[];
  outputNodeId: string;
  outputField: string;
};

export const COMMON_BINDING_SOURCES: { value: string; label: string }[] = [
  { value: "prompt", label: "提示词 (prompt)" },
  { value: "negativePrompt", label: "反向提示词 (negativePrompt)" },
  { value: "width", label: "计算宽度 (width)" },
  { value: "height", label: "计算高度 (height)" },
  { value: "ratio", label: "画幅比例 (ratio)" },
  { value: "size", label: "图片分辨率档位 (size)" },
  { value: "seed", label: "随机种子 (seed)" },
  { value: "resolution", label: "视频分辨率 (resolution)" },
  { value: "duration", label: "视频时长 (duration)" },
  { value: "voice", label: "音色 (voice)" },
  { value: "language", label: "语种 (language)" },
  { value: "format", label: "音频格式 (format)" },
  { value: "sampleRate", label: "采样率 (sampleRate)" },
];

const OUTPUT_CLASS_HINTS = ["SaveImage", "PreviewImage", "VHS_VideoCombine", "SaveVideo", "SaveAudio", "SaveAudioFLAC", "SaveAudioMP3"];
const noCacheHeaders = { "Cache-Control": "no-cache" };

export function parseComfyUiApiGraph(rawText: string): ParsedComfyUiGraphResult {
  const trimmed = rawText.trim();
  if (!trimmed) {
    return { graph: null, nodes: [], suggestedOutputNodeId: "", error: "请粘贴或导入 ComfyUI API 格式 JSON" };
  }
  let parsed: unknown;
  try {
    parsed = JSON.parse(trimmed);
  } catch {
    return { graph: null, nodes: [], suggestedOutputNodeId: "", error: "输入内容不是合法的 JSON 格式（不支持导入脚本）" };
  }
  if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) {
    return { graph: null, nodes: [], suggestedOutputNodeId: "", error: "ComfyUI 工作流根节点必须为 JSON 对象" };
  }
  const obj = parsed as Record<string, unknown>;
  if (Array.isArray(obj.nodes)) {
    return {
      graph: null,
      nodes: [],
      suggestedOutputNodeId: "",
      error: "检测到 ComfyUI 画布 UI 导出格式（包含 nodes 数组），请使用 ComfyUI「Save (API Format)」导出的 API 格式 JSON",
    };
  }
  const nodes: ParsedComfyUiNode[] = [];
  const graph: Record<string, { class_type: string; inputs?: Record<string, unknown> }> = {};
  for (const [nodeId, value] of Object.entries(obj)) {
    if (!value || typeof value !== "object" || Array.isArray(value)) {
      return { graph: null, nodes: [], suggestedOutputNodeId: "", error: `节点 ${nodeId} 格式无效` };
    }
    const rec = value as Record<string, unknown>;
    const classType = typeof rec.class_type === "string" ? rec.class_type.trim() : "";
    if (!classType) {
      return { graph: null, nodes: [], suggestedOutputNodeId: "", error: `节点 ${nodeId} 缺少 class_type 字段，请确认导入的是 API 格式 JSON` };
    }
    const inputsObj = rec.inputs && typeof rec.inputs === "object" && !Array.isArray(rec.inputs)
      ? (rec.inputs as Record<string, unknown>)
      : {};
    graph[nodeId] = { class_type: classType, inputs: inputsObj };
    nodes.push({ nodeId, classType, inputKeys: Object.keys(inputsObj) });
  }
  if (nodes.length === 0) {
    return { graph: null, nodes: [], suggestedOutputNodeId: "", error: "工作流 JSON 中未包含任何节点" };
  }
  nodes.sort((a, b) => a.nodeId.localeCompare(b.nodeId, undefined, { numeric: true }));
  const suggestedOutput = nodes.find((n) => OUTPUT_CLASS_HINTS.some((hint) => n.classType.includes(hint)))?.nodeId
    ?? nodes[nodes.length - 1]?.nodeId
    ?? "";
  return { graph, nodes, suggestedOutputNodeId: suggestedOutput, error: "" };
}

export function createEmptyWorkflowDraftForm(scope: ComfyUiWorkflowScope): ComfyUiWorkflowDraftForm {
  return {
    scope,
    name: "",
    modelId: "",
    mediaType: "image",
    generationMode: "text2image",
    description: "",
    workflowJsonText: "",
    promptRequired: true,
    negativePromptEnabled: false,
    negativePromptDefault: "",
    imageSizes: ["1K", "2K"],
    imageRatios: ["1:1", "16:9", "9:16", "4:3", "3:4"],
    customParameters: [],
    bindings: [],
    outputNodeId: "",
    outputField: "images",
  };
}

export function workflowToDraftForm(workflow: ComfyUiWorkflow): ComfyUiWorkflowDraftForm {
  const def = workflow.draftDefinition ?? workflow.publishedDefinition;
  const inputs = def?.inputs ?? {};
  const customParameters: ComfyUiCustomParamFormItem[] = (inputs.customParameters ?? []).map((p) => ({
    name: p.name ?? "",
    label: p.label ?? "",
    type: p.type ?? "string",
    required: Boolean(p.required),
    default: p.default === undefined || p.default === null ? "" : String(p.default),
    min: typeof p.min === "number" ? p.min : undefined,
    max: typeof p.max === "number" ? p.max : undefined,
    optionsText: Array.isArray(p.options) ? p.options.join(", ") : "",
  }));
  const bindings: ComfyUiBindingFormItem[] = (def?.bindings ?? []).map((b) => ({
    nodeId: b.nodeId ?? "",
    inputName: b.inputName ?? "",
    kind: b.kind === "fixed" ? "fixed" : "input",
    source: b.source ?? "",
    valueText: b.value === undefined || b.value === null ? "" : String(b.value),
  }));
  const primaryOut = def?.outputs?.[0];
  return {
    scope: workflow.scope,
    name: def?.name || workflow.name,
    modelId: def?.modelId || workflow.modelId,
    mediaType: def?.mediaType || workflow.mediaType,
    generationMode: def?.generationMode || workflow.generationMode || "text2image",
    description: def?.description ?? "",
    workflowJsonText: def?.workflowJson ? JSON.stringify(def.workflowJson, null, 2) : "",
    promptRequired: inputs.prompt?.required !== false,
    negativePromptEnabled: Boolean(inputs.negativePrompt?.enabled),
    negativePromptDefault: inputs.negativePrompt?.default ?? "",
    imageSizes: inputs.imageSizes?.length ? [...inputs.imageSizes] : ["1K", "2K"],
    imageRatios: inputs.imageRatios?.length ? [...inputs.imageRatios] : ["1:1", "16:9", "9:16", "4:3", "3:4"],
    customParameters,
    bindings,
    outputNodeId: primaryOut?.nodeId ?? "",
    outputField: primaryOut?.field ?? defaultOutputFieldForType(workflow.mediaType),
  };
}

export function defaultOutputFieldForType(mediaType: ComfyUiWorkflowMediaType): string {
  if (mediaType === "video") return "videos";
  if (mediaType === "audio") return "audio";
  return "images";
}

function parseFixedScalarValue(raw: string): string | number | boolean {
  const trimmed = raw.trim();
  if (trimmed === "true") return true;
  if (trimmed === "false") return false;
  if (trimmed !== "" && /^-?\d+(\.\d+)?$/.test(trimmed)) {
    const num = Number(trimmed);
    if (Number.isFinite(num)) return num;
  }
  return raw;
}

function normalizeCustomParamDefault(param: ComfyUiCustomParamFormItem): unknown {
  if (param.default === "" || param.default === undefined || param.default === null) {
    return undefined;
  }
  if (param.type === "boolean") {
    return String(param.default).trim().toLowerCase() === "true";
  }
  if (param.type === "integer") {
    const n = Number(param.default);
    return Number.isInteger(n) ? n : undefined;
  }
  if (param.type === "number") {
    const n = Number(param.default);
    return Number.isFinite(n) ? n : undefined;
  }
  return String(param.default);
}

export function buildComfyUiWorkflowPayload(
  form: ComfyUiWorkflowDraftForm,
  revision?: string,
): Record<string, unknown> {
  const parsed = parseComfyUiApiGraph(form.workflowJsonText);
  if (!parsed.graph) {
    throw new Error(parsed.error || "ComfyUI API 工作流 JSON 无效");
  }
  const customParameters: ComfyUiCustomParameter[] = form.customParameters
    .filter((p) => p.name.trim())
    .map((p) => {
      const item: ComfyUiCustomParameter = {
        name: p.name.trim(),
        label: p.label.trim() || p.name.trim(),
        type: p.type,
        required: Boolean(p.required),
      };
      const defVal = normalizeCustomParamDefault(p);
      if (defVal !== undefined) item.default = defVal;
      if ((p.type === "integer" || p.type === "number") && typeof p.min === "number" && Number.isFinite(p.min)) {
        item.min = p.min;
      }
      if ((p.type === "integer" || p.type === "number") && typeof p.max === "number" && Number.isFinite(p.max)) {
        item.max = p.max;
      }
      if (p.type === "select") {
        item.options = (p.optionsText ?? "")
          .split(/[,，\n]/)
          .map((s) => s.trim())
          .filter(Boolean);
      }
      return item;
    });

  const bindings: ComfyUiWorkflowBinding[] = form.bindings
    .filter((b) => b.nodeId.trim() && b.inputName.trim())
    .map((b) => (b.kind === "fixed"
      ? {
          nodeId: b.nodeId.trim(),
          inputName: b.inputName.trim(),
          kind: "fixed",
          value: parseFixedScalarValue(b.valueText),
        }
      : {
          nodeId: b.nodeId.trim(),
          inputName: b.inputName.trim(),
          kind: "input",
          source: b.source.trim(),
        }));

  const outputs: ComfyUiWorkflowOutput[] = form.outputNodeId.trim()
    ? [{
        nodeId: form.outputNodeId.trim(),
        mediaType: form.mediaType,
        field: form.outputField.trim() || defaultOutputFieldForType(form.mediaType),
      }]
    : [];

  const definition: ComfyUiWorkflowDefinition = {
    name: form.name.trim(),
    modelId: form.modelId.trim(),
    mediaType: form.mediaType,
    generationMode: form.generationMode.trim() || "text2image",
    description: form.description.trim() || undefined,
    workflowJson: parsed.graph,
    inputs: {
      prompt: { enabled: true, required: form.promptRequired },
      negativePrompt: {
        enabled: form.negativePromptEnabled,
        required: false,
        default: form.negativePromptDefault,
      },
      imageSizes: form.imageSizes.length ? form.imageSizes : ["1K", "2K"],
      imageRatios: form.imageRatios.length ? form.imageRatios : ["1:1", "16:9"],
      customParameters,
    },
    bindings,
    outputs,
  };

  const payload: Record<string, unknown> = {
    scope: form.scope,
    definition,
  };
  if (revision) {
    payload.revision = revision;
  }
  return payload;
}

export function resolveCanvasCustomParamValues(
  params: ComfyUiCustomParameter[] | undefined,
  existing: Record<string, unknown> | undefined,
): Record<string, unknown> {
  const result: Record<string, unknown> = { ...(existing ?? {}) };
  if (!Array.isArray(params)) return result;
  for (const param of params) {
    if (!param?.name) continue;
    if (result[param.name] === undefined && param.default !== undefined) {
      result[param.name] = param.default;
    }
  }
  return result;
}

export function parseCanvasModelSelection(rawModelValue: string | undefined): {
  providerId: string;
  modelId: string;
} | null {
  if (!rawModelValue) return null;
  try {
    const parsed = JSON.parse(rawModelValue);
    if (Array.isArray(parsed) && parsed.length === 2
      && typeof parsed[0] === "string" && parsed[0].trim()
      && typeof parsed[1] === "string" && parsed[1].trim()) {
      return { providerId: parsed[0], modelId: parsed[1] };
    }
  } catch {
    // ignore malformed values
  }
  return null;
}

export function getMediaTypeLabel(mediaType: ComfyUiWorkflowMediaType | string): string {
  switch (mediaType) {
    case "video":
      return "视频";
    case "audio":
      return "音频";
    default:
      return "图片";
  }
}

export async function listComfyUiWorkflows(instanceId: string): Promise<ComfyUiWorkflow[]> {
  const { data } = await axios.get<{ code: number; data: ComfyUiWorkflow[]; message?: string }>(
    `/api/comfyui/instances/${encodeURIComponent(instanceId)}/workflows`,
    { headers: noCacheHeaders },
  );
  if (data.code !== 200 || !Array.isArray(data.data)) {
    throw new Error(data.message || "读取工作流列表失败");
  }
  return data.data;
}

export async function createComfyUiWorkflow(
  instanceId: string,
  payload: Record<string, unknown>,
): Promise<ComfyUiWorkflow> {
  const { data } = await axios.post<{ code: number; data: ComfyUiWorkflow; message?: string }>(
    `/api/comfyui/instances/${encodeURIComponent(instanceId)}/workflows`,
    payload,
  );
  if (data.code !== 200 || !data.data) {
    throw new Error(data.message || "创建工作流草稿失败");
  }
  return data.data;
}

export async function updateComfyUiWorkflowDraft(
  workflowId: string,
  payload: Record<string, unknown>,
): Promise<ComfyUiWorkflow> {
  const { data } = await axios.put<{ code: number; data: ComfyUiWorkflow; message?: string }>(
    `/api/comfyui/workflows/${encodeURIComponent(workflowId)}`,
    payload,
  );
  if (data.code !== 200 || !data.data) {
    throw new Error(data.message || "保存工作流草稿失败");
  }
  return data.data;
}

export async function deleteComfyUiWorkflow(workflowId: string): Promise<void> {
  const { data } = await axios.delete<{ code: number; message?: string }>(
    `/api/comfyui/workflows/${encodeURIComponent(workflowId)}`,
  );
  if (data.code !== 200) {
    throw new Error(data.message || "删除工作流失败");
  }
}

export async function validateComfyUiWorkflow(
  workflowId: string,
): Promise<{ validation: ComfyUiValidationResult; workflow: ComfyUiWorkflow }> {
  const { data } = await axios.post<{
    code: number;
    data: { validation: ComfyUiValidationResult; workflow: ComfyUiWorkflow };
    message?: string;
  }>(`/api/comfyui/workflows/${encodeURIComponent(workflowId)}/validate`, {}, { timeout: 25000 });
  if (data.code !== 200 || !data.data) {
    throw new Error(data.message || "验证工作流失败");
  }
  return data.data;
}

export async function publishComfyUiWorkflow(
  workflowId: string,
): Promise<{ workflow: ComfyUiWorkflow; version: ComfyUiWorkflowVersion; validation: ComfyUiValidationResult }> {
  const { data } = await axios.post<{
    code: number;
    data: { workflow: ComfyUiWorkflow; version: ComfyUiWorkflowVersion; validation: ComfyUiValidationResult };
    message?: string;
  }>(`/api/comfyui/workflows/${encodeURIComponent(workflowId)}/publish`, {}, { timeout: 25000 });
  if (data.code !== 200 || !data.data) {
    throw new Error(data.message || "发布工作流失败");
  }
  return data.data;
}

export async function setComfyUiWorkflowEnabled(
  workflowId: string,
  enabled: boolean,
): Promise<ComfyUiWorkflow> {
  const { data } = await axios.put<{ code: number; data: ComfyUiWorkflow; message?: string }>(
    `/api/comfyui/workflows/${encodeURIComponent(workflowId)}/enabled`,
    { enabled },
  );
  if (data.code !== 200 || !data.data) {
    throw new Error(data.message || "切换工作流启用状态失败");
  }
  return data.data;
}

export async function copyComfyUiWorkflowToPersonal(
  workflowId: string,
  payload?: { name?: string; modelId?: string; targetInstanceId?: string },
): Promise<ComfyUiWorkflow> {
  const { data } = await axios.post<{ code: number; data: ComfyUiWorkflow; message?: string }>(
    `/api/comfyui/workflows/${encodeURIComponent(workflowId)}/copy`,
    payload ?? {},
  );
  if (data.code !== 200 || !data.data) {
    throw new Error(data.message || "复制为个人工作流失败");
  }
  return data.data;
}

export async function dryRunComfyUiWorkflow(
  workflowId: string,
  payload: Record<string, unknown>,
): Promise<ComfyUiDryRunResult> {
  const { data } = await axios.post<{ code: number; data: ComfyUiDryRunResult; message?: string }>(
    `/api/comfyui/workflows/${encodeURIComponent(workflowId)}/dry-run`,
    payload,
    { timeout: 120000 },
  );
  if (data.code !== 200 || !data.data) {
    throw new Error(data.message || "工作流试运行失败");
  }
  return data.data;
}
