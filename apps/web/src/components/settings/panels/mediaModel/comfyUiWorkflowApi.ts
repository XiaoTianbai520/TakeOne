import axios from "axios";

export type ComfyUiWorkflowScope = "public" | "personal";
export type ComfyUiWorkflowMediaType = "image" | "video" | "audio";
export type ComfyUiWorkflowStatus = "draft" | "published";
export type ComfyUiCustomParamType = "string" | "integer" | "number" | "boolean" | "select";
export type ComfyUiBindingKind = "fixed" | "input" | "derived" | "conditional" | "repeat";
export type ComfyUiReferenceSlotKey = "images" | "firstFrame" | "lastFrame" | "videos" | "audios";

export type ComfyUiCustomParameter = {
  name: string;
  label?: string;
  type: ComfyUiCustomParamType;
  required?: boolean;
  default?: unknown;
  defaultValue?: unknown;
  min?: number;
  max?: number;
  step?: number;
  options?: string[];
  description?: string;
};

export type ComfyUiReferenceSlotConfig = {
  enabled?: boolean;
  required?: boolean;
  minCount?: number;
  maxCount?: number;
  acceptsTranscript?: boolean;
  fallbackFromImages?: boolean;
  minDurationSec?: number;
  maxDurationSec?: number;
  maxTotalDurationSec?: number;
  acceptMimeTypes?: string[];
};

export type ComfyUiReferenceInputsConfig = {
  images?: ComfyUiReferenceSlotConfig;
  firstFrame?: ComfyUiReferenceSlotConfig;
  lastFrame?: ComfyUiReferenceSlotConfig;
  videos?: ComfyUiReferenceSlotConfig;
  audios?: ComfyUiReferenceSlotConfig;
  maxTotalCount?: number;
  requireAtLeastOneOf?: readonly ComfyUiReferenceSlotKey[];
};

export type ComfyUiWorkflowBinding = {
  nodeId?: string;
  inputName?: string;
  as?: string;
  kind: ComfyUiBindingKind;
  source?: string;
  value?: unknown;
  fallback?: unknown;
  // derived
  operator?: string;
  params?: Record<string, unknown>;
  // conditional
  when?: Record<string, unknown>;
  then?: Record<string, unknown>;
  else?: Record<string, unknown>;
  thenValue?: unknown;
  elseValue?: unknown;
  omitNodesWhenTrue?: string[];
  omitNodesWhenFalse?: string[];
  // repeat
  maxRepeat?: number;
  baseNodeId?: number;
  removeTemplateNodes?: string[];
  removeTargetInputs?: { nodeId: string; inputName: string }[];
  nodeTemplate?: { class_type: string; inputs?: Record<string, unknown> };
  itemBindings?: { inputName: string; source: string }[];
  targetNodeId?: string;
  targetInputPattern?: string;
  outputSlot?: number;
  extraTargets?: {
    targetNodeId: string;
    targetInputPattern: string;
    outputSlot?: number;
    when?: Record<string, unknown>;
  }[];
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
    prompt?: { enabled?: boolean; required?: boolean; maxLength?: number };
    negativePrompt?: { enabled?: boolean; required?: boolean; default?: string };
    imageSizes?: string[];
    imageRatios?: string[];
    supportedRatios?: string[];
    supportedResolutions?: string[];
    supportedDurations?: number[];
    supportsAudio?: boolean | "optional";
    voices?: { title: string; voice: string }[];
    allowCustomVoice?: boolean;
    supportedFormats?: string[];
    supportedSampleRates?: number[];
    supportedLanguages?: string[];
    customParameters?: ComfyUiCustomParameter[];
    referenceInputs?: ComfyUiReferenceInputsConfig;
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
  step?: number;
  optionsText?: string;
  description?: string;
};

export type ComfyUiBindingFormItem = {
  nodeId: string;
  inputName: string;
  asVar?: string;
  kind: ComfyUiBindingKind;
  source: string;
  valueText: string;
  // derived
  operator?: string;
  paramsJson?: string;
  // conditional
  whenSource?: string;
  whenOp?: string;
  whenValueText?: string;
  thenJson?: string;
  elseJson?: string;
  // repeat
  repeatSource?: string;
  maxRepeat?: number;
  baseNodeId?: number;
  templateClassType?: string;
  templateInputsJson?: string;
  targetNodeId?: string;
  targetInputPattern?: string;
  outputSlot?: number;
  extraConfigJson?: string;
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
  supportedResolutions?: string[];
  supportedDurations?: number[];
  supportsAudio?: boolean | "optional";
  supportedFormats?: string[];
  voicesJson?: string;
  referenceInputs?: ComfyUiReferenceInputsConfig;
  customParameters: ComfyUiCustomParamFormItem[];
  bindings: ComfyUiBindingFormItem[];
  outputNodeId: string;
  outputField: string;
};

export const COMMON_BINDING_SOURCES: { value: string; label: string }[] = [
  { value: "prompt", label: "提示词 (prompt)" },
  { value: "text", label: "文本内容 (text)" },
  { value: "negativePrompt", label: "反向提示词 (negativePrompt)" },
  { value: "width", label: "计算宽度 (width)" },
  { value: "height", label: "计算高度 (height)" },
  { value: "ratio", label: "画幅比例 (ratio)" },
  { value: "size", label: "图片分辨率档位 (size)" },
  { value: "seed", label: "随机种子 (seed)" },
  { value: "resolution", label: "视频分辨率 (resolution)" },
  { value: "duration", label: "视频时长 (duration)" },
  { value: "generateAudio", label: "生成音轨 (generateAudio)" },
  { value: "voice", label: "音色/表演指令 (voice)" },
  { value: "language", label: "语种 (language)" },
  { value: "format", label: "音频格式 (format)" },
  { value: "sampleRate", label: "采样率 (sampleRate)" },
  { value: "ref.firstFrame", label: "参考首帧文件名 (ref.firstFrame)" },
  { value: "ref.lastFrame", label: "参考尾帧文件名 (ref.lastFrame)" },
  { value: "ref.images[0]", label: "第 1 张参考图 (ref.images[0])" },
  { value: "ref.videos[0]", label: "第 1 个参考视频 (ref.videos[0])" },
  { value: "ref.audios[0]", label: "第 1 个参考音频 (ref.audios[0])" },
  { value: "ref.audios[0].transcript", label: "参考音频转写 (ref.audios[0].transcript)" },
];

export const DERIVED_OPERATOR_OPTIONS: { value: string; label: string; defaultParams: Record<string, unknown> }[] = [
  {
    value: "dimensionAlign",
    label: "32对齐尺寸计算 (dimensionAlign)",
    defaultParams: { sizeSource: "size", ratioSource: "ratio", axis: "width", align: 32, sizeMap: { "0.5MP": 736, "1K": 1024, "2K": 2048 } },
  },
  {
    value: "dimensionLookup",
    label: "分辨率/比例查表 (dimensionLookup)",
    defaultParams: { resolutionSource: "resolution", ratioSource: "ratio", axis: "width", align: 32, resolutionMap: { "352p": [608, 352], "480p": [864, 480], "544p": [960, 544] } },
  },
  {
    value: "durationToFrames",
    label: "时长转帧数 (durationToFrames)",
    defaultParams: { source: "duration", mode: "grid", fps: 24, step: 17, offset: 5 },
  },
  {
    value: "textFrameBudget",
    label: "文本长度帧预算 (textFrameBudget)",
    defaultParams: { source: "prompt", multiplier: 3, min: 400, max: 3000 },
  },
  {
    value: "mapLookup",
    label: "枚举映射查表 (mapLookup)",
    defaultParams: { source: "format", map: { wav: "flac", mp3: "mp3", ogg_opus: "opus" }, fallback: "flac" },
  },
  {
    value: "resolveSeed",
    label: "随机种子归一化 (resolveSeed)",
    defaultParams: { source: "seed", max: 2147483647 },
  },
  {
    value: "template",
    label: "安全文本模板 (template)",
    defaultParams: { template: "TakeOne/{{ratio}}" },
  },
  {
    value: "joinParts",
    label: "多段文本拼接 (joinParts)",
    defaultParams: { separator: "\n", parts: [{ source: "prompt" }] },
  },
  {
    value: "math",
    label: "受限数值计算 (math)",
    defaultParams: { op: "mul", source: "duration", operand: 24, integer: true, min: 1, max: 2000 },
  },
  {
    value: "h3FormatPrompt",
    label: "H3 结构化提示词封装 (h3FormatPrompt)",
    defaultParams: { mode: "t2v", promptSource: "prompt", framesSource: "derived.frameLength", fps: 24 },
  },
];

export const PREDICATE_OPERATOR_OPTIONS: { value: string; label: string }[] = [
  { value: "isNotBlank", label: "非空文本 (isNotBlank)" },
  { value: "isBlank", label: "为空文本 (isBlank)" },
  { value: "exists", label: "已提供 (exists)" },
  { value: "notExists", label: "未提供 (notExists)" },
  { value: "equals", label: "等于 (equals)" },
  { value: "notEquals", label: "不等于 (notEquals)" },
  { value: "in", label: "在列表中 (in)" },
  { value: "gt", label: "大于 (gt)" },
  { value: "gte", label: "大于等于 (gte)" },
  { value: "lt", label: "小于 (lt)" },
  { value: "lte", label: "小于等于 (lte)" },
  { value: "countGt", label: "数量大于 (countGt)" },
  { value: "countEq", label: "数量等于 (countEq)" },
];

const OUTPUT_CLASS_HINTS = [
  "SaveImage",
  "PreviewImage",
  "VHS_VideoCombine",
  "SaveVideo",
  "SaveAudioAdvanced",
  "SaveAudio",
  "SaveAudioFLAC",
  "SaveAudioMP3",
];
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

export function createEmptyReferenceInputs(): ComfyUiReferenceInputsConfig {
  return {
    images: { enabled: false, required: false, minCount: 0, maxCount: 9 },
    firstFrame: { enabled: false, required: false },
    lastFrame: { enabled: false, required: false },
    videos: { enabled: false, required: false, minCount: 0, maxCount: 3 },
    audios: { enabled: false, required: false, minCount: 0, maxCount: 3, acceptsTranscript: false },
    maxTotalCount: undefined,
    requireAtLeastOneOf: [],
  };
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
    supportedResolutions: ["352p", "480p", "544p"],
    supportedDurations: [5, 8, 10],
    supportsAudio: false,
    supportedFormats: ["wav", "mp3", "ogg_opus"],
    voicesJson: "",
    referenceInputs: createEmptyReferenceInputs(),
    customParameters: [],
    bindings: [],
    outputNodeId: "",
    outputField: "images",
  };
}

export function workflowToDraftForm(workflow: ComfyUiWorkflow): ComfyUiWorkflowDraftForm {
  const def = workflow.draftDefinition ?? workflow.publishedDefinition;
  const inputs = def?.inputs ?? {};
  const customParameters: ComfyUiCustomParamFormItem[] = (inputs.customParameters ?? []).map((p) => {
    const rawDef = p.default !== undefined ? p.default : p.defaultValue;
    return {
      name: p.name ?? "",
      label: p.label ?? "",
      type: p.type ?? "string",
      required: Boolean(p.required),
      default: rawDef === undefined || rawDef === null ? "" : String(rawDef),
      min: typeof p.min === "number" ? p.min : undefined,
      max: typeof p.max === "number" ? p.max : undefined,
      step: typeof p.step === "number" ? p.step : undefined,
      optionsText: Array.isArray(p.options) ? p.options.join(", ") : "",
      description: p.description ?? "",
    };
  });

  const bindings: ComfyUiBindingFormItem[] = (def?.bindings ?? []).map((b) => {
    const kind: ComfyUiBindingKind = (["fixed", "input", "derived", "conditional", "repeat"] as const).includes(b.kind)
      ? b.kind
      : "input";
    const item: ComfyUiBindingFormItem = {
      nodeId: b.nodeId ?? "",
      inputName: b.inputName ?? "",
      asVar: b.as ?? "",
      kind,
      source: b.source ?? "",
      valueText: b.value === undefined || b.value === null
        ? ""
        : (typeof b.value === "object" ? JSON.stringify(b.value) : String(b.value)),
    };
    if (kind === "derived") {
      item.operator = b.operator ?? "dimensionAlign";
      item.paramsJson = b.params ? JSON.stringify(b.params, null, 2) : "{}";
    } else if (kind === "conditional") {
      const when = b.when ?? {};
      item.whenSource = typeof when.source === "string" ? when.source : "prompt";
      item.whenOp = typeof when.op === "string" ? when.op : "isNotBlank";
      item.whenValueText = when.value === undefined || when.value === null
        ? ""
        : (typeof when.value === "object" ? JSON.stringify(when.value) : String(when.value));
      item.thenJson = b.then ? JSON.stringify(b.then, null, 2) : "{}";
      item.elseJson = b.else ? JSON.stringify(b.else, null, 2) : "";
    } else if (kind === "repeat") {
      item.repeatSource = b.source ?? "ref.images";
      item.maxRepeat = typeof b.maxRepeat === "number" ? b.maxRepeat : 9;
      item.baseNodeId = typeof b.baseNodeId === "number" ? b.baseNodeId : 100;
      item.templateClassType = b.nodeTemplate?.class_type ?? "LoadImage";
      item.templateInputsJson = b.nodeTemplate?.inputs ? JSON.stringify(b.nodeTemplate.inputs, null, 2) : '{"image":"{{item.filename}}"}';
      item.targetNodeId = b.targetNodeId ?? "";
      item.targetInputPattern = b.targetInputPattern ?? "ref_images.ref_image_${index}";
      item.outputSlot = typeof b.outputSlot === "number" ? b.outputSlot : 0;
      const extras: Record<string, unknown> = {};
      if (b.removeTemplateNodes?.length) extras.removeTemplateNodes = b.removeTemplateNodes;
      if (b.removeTargetInputs?.length) extras.removeTargetInputs = b.removeTargetInputs;
      if (b.itemBindings?.length) extras.itemBindings = b.itemBindings;
      if (b.extraTargets?.length) extras.extraTargets = b.extraTargets;
      item.extraConfigJson = Object.keys(extras).length > 0 ? JSON.stringify(extras, null, 2) : "";
    }
    return item;
  });

  const baseRef = createEmptyReferenceInputs();
  const srcRef = inputs.referenceInputs;
  const referenceInputs: ComfyUiReferenceInputsConfig = {
    images: { ...baseRef.images, ...(srcRef?.images ?? {}) },
    firstFrame: { ...baseRef.firstFrame, ...(srcRef?.firstFrame ?? {}) },
    lastFrame: { ...baseRef.lastFrame, ...(srcRef?.lastFrame ?? {}) },
    videos: { ...baseRef.videos, ...(srcRef?.videos ?? {}) },
    audios: { ...baseRef.audios, ...(srcRef?.audios ?? {}) },
    maxTotalCount: srcRef?.maxTotalCount,
    requireAtLeastOneOf: srcRef?.requireAtLeastOneOf ? [...srcRef.requireAtLeastOneOf] : [],
  };

  const primaryOut = def?.outputs?.[0];
  const ratios = inputs.supportedRatios?.length
    ? [...inputs.supportedRatios]
    : (inputs.imageRatios?.length ? [...inputs.imageRatios] : ["1:1", "16:9", "9:16", "4:3", "3:4"]);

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
    imageRatios: ratios,
    supportedResolutions: inputs.supportedResolutions?.length ? [...inputs.supportedResolutions] : ["352p", "480p", "544p"],
    supportedDurations: inputs.supportedDurations?.length ? [...inputs.supportedDurations] : [5, 8, 10],
    supportsAudio: inputs.supportsAudio ?? false,
    supportedFormats: inputs.supportedFormats?.length ? [...inputs.supportedFormats] : ["wav", "mp3", "ogg_opus"],
    voicesJson: inputs.voices?.length ? JSON.stringify(inputs.voices, null, 2) : "",
    referenceInputs,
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

function parseScalarOrJsonValue(raw: string): unknown {
  const trimmed = raw.trim();
  if (trimmed === "true") return true;
  if (trimmed === "false") return false;
  if (trimmed !== "" && /^-?\d+(\.\d+)?$/.test(trimmed)) {
    const num = Number(trimmed);
    if (Number.isFinite(num)) return num;
  }
  if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
    try {
      return JSON.parse(trimmed);
    } catch {
      return raw;
    }
  }
  return raw;
}

function parseOptionalJsonObject(raw: string | undefined, fieldLabel: string): Record<string, unknown> | undefined {
  const trimmed = (raw ?? "").trim();
  if (!trimmed) return undefined;
  let parsed: unknown;
  try {
    parsed = JSON.parse(trimmed);
  } catch {
    throw new Error(`${fieldLabel} 不是合法的 JSON 对象`);
  }
  if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) {
    throw new Error(`${fieldLabel} 必须是 JSON 对象`);
  }
  return parsed as Record<string, unknown>;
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

function compactReferenceInputs(raw: ComfyUiReferenceInputsConfig | undefined): ComfyUiReferenceInputsConfig | undefined {
  if (!raw) return undefined;
  const slots: ComfyUiReferenceSlotKey[] = ["images", "firstFrame", "lastFrame", "videos", "audios"];
  const hasAnyEnabled = slots.some((slot) => raw[slot]?.enabled);
  const hasAnyConstraint = Boolean(raw.maxTotalCount) || Boolean(raw.requireAtLeastOneOf?.length);
  if (!hasAnyEnabled && !hasAnyConstraint) {
    return undefined;
  }
  const cleaned: ComfyUiReferenceInputsConfig = {};
  for (const slot of slots) {
    const cfg = raw[slot];
    if (!cfg) continue;
    const isSingle = slot === "firstFrame" || slot === "lastFrame";
    if (cfg.enabled) {
      cleaned[slot] = isSingle
        ? { enabled: true, required: Boolean(cfg.required), ...(cfg.fallbackFromImages ? { fallbackFromImages: true } : {}) }
        : {
            enabled: true,
            required: Boolean(cfg.required),
            minCount: typeof cfg.minCount === "number" ? cfg.minCount : (cfg.required ? 1 : 0),
            maxCount: typeof cfg.maxCount === "number" ? cfg.maxCount : 9,
            ...(slot === "audios" && cfg.acceptsTranscript ? { acceptsTranscript: true } : {}),
            ...(typeof cfg.minDurationSec === "number" ? { minDurationSec: cfg.minDurationSec } : {}),
            ...(typeof cfg.maxDurationSec === "number" ? { maxDurationSec: cfg.maxDurationSec } : {}),
            ...(typeof cfg.maxTotalDurationSec === "number" ? { maxTotalDurationSec: cfg.maxTotalDurationSec } : {}),
          };
    } else {
      cleaned[slot] = { enabled: false, required: false };
    }
  }
  if (typeof raw.maxTotalCount === "number" && raw.maxTotalCount > 0) {
    cleaned.maxTotalCount = raw.maxTotalCount;
  }
  if (raw.requireAtLeastOneOf && raw.requireAtLeastOneOf.length > 0) {
    cleaned.requireAtLeastOneOf = [...raw.requireAtLeastOneOf];
  }
  return cleaned;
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
      if ((p.type === "integer" || p.type === "number") && typeof p.step === "number" && Number.isFinite(p.step)) {
        item.step = p.step;
      }
      if (p.type === "select") {
        item.options = (p.optionsText ?? "")
          .split(/[,，\n]/)
          .map((s) => s.trim())
          .filter(Boolean);
      }
      if (p.description?.trim()) {
        item.description = p.description.trim();
      }
      return item;
    });

  const bindings: ComfyUiWorkflowBinding[] = [];
  for (let i = 0; i < form.bindings.length; i++) {
    const b = form.bindings[i]!;
    if (b.kind === "fixed") {
      if (!b.nodeId.trim() || !b.inputName.trim()) continue;
      bindings.push({
        nodeId: b.nodeId.trim(),
        inputName: b.inputName.trim(),
        kind: "fixed",
        value: parseScalarOrJsonValue(b.valueText),
      });
    } else if (b.kind === "input") {
      if (!b.nodeId.trim() || !b.inputName.trim()) continue;
      bindings.push({
        nodeId: b.nodeId.trim(),
        inputName: b.inputName.trim(),
        kind: "input",
        source: b.source.trim(),
      });
    } else if (b.kind === "derived") {
      if (!b.nodeId.trim() && !b.asVar?.trim()) continue;
      const paramsObj = parseOptionalJsonObject(b.paramsJson, `第 ${i + 1} 条派生绑定参数`) ?? {};
      const entry: ComfyUiWorkflowBinding = {
        kind: "derived",
        operator: (b.operator ?? "").trim(),
        params: paramsObj,
      };
      if (b.nodeId.trim()) entry.nodeId = b.nodeId.trim();
      if (b.inputName.trim()) entry.inputName = b.inputName.trim();
      if (b.asVar?.trim()) entry.as = b.asVar.trim();
      bindings.push(entry);
    } else if (b.kind === "conditional") {
      const when: Record<string, unknown> = {
        source: (b.whenSource ?? "").trim(),
        op: (b.whenOp ?? "isNotBlank").trim(),
      };
      if ((b.whenValueText ?? "").trim() !== "") {
        when.value = parseScalarOrJsonValue(b.whenValueText!);
      }
      const thenBranch = parseOptionalJsonObject(b.thenJson, `第 ${i + 1} 条条件绑定 then 分支`);
      const elseBranch = parseOptionalJsonObject(b.elseJson, `第 ${i + 1} 条条件绑定 else 分支`);
      const entry: ComfyUiWorkflowBinding = {
        kind: "conditional",
        when,
      };
      if (thenBranch) entry.then = thenBranch;
      if (elseBranch) entry.else = elseBranch;
      bindings.push(entry);
    } else if (b.kind === "repeat") {
      const templateInputs = parseOptionalJsonObject(b.templateInputsJson, `第 ${i + 1} 条重复子图节点输入`) ?? {};
      const extraCfg = parseOptionalJsonObject(b.extraConfigJson, `第 ${i + 1} 条重复子图高级配置`) ?? {};
      bindings.push({
        kind: "repeat",
        source: (b.repeatSource ?? "ref.images").trim(),
        maxRepeat: typeof b.maxRepeat === "number" ? b.maxRepeat : 9,
        baseNodeId: typeof b.baseNodeId === "number" ? b.baseNodeId : 100,
        nodeTemplate: {
          class_type: (b.templateClassType ?? "").trim(),
          inputs: templateInputs,
        },
        targetNodeId: (b.targetNodeId ?? "").trim(),
        targetInputPattern: (b.targetInputPattern ?? "").trim(),
        outputSlot: typeof b.outputSlot === "number" ? b.outputSlot : 0,
        ...(extraCfg as Partial<ComfyUiWorkflowBinding>),
      });
    }
  }

  const outputs: ComfyUiWorkflowOutput[] = form.outputNodeId.trim()
    ? [{
        nodeId: form.outputNodeId.trim(),
        mediaType: form.mediaType,
        field: form.outputField.trim() || defaultOutputFieldForType(form.mediaType),
      }]
    : [];

  const inputsBlock: NonNullable<ComfyUiWorkflowDefinition["inputs"]> = {
    prompt: { enabled: true, required: form.promptRequired },
    negativePrompt: {
      enabled: form.negativePromptEnabled,
      required: false,
      default: form.negativePromptDefault,
    },
    imageSizes: form.imageSizes.length ? form.imageSizes : ["1K", "2K"],
    imageRatios: form.imageRatios.length ? form.imageRatios : ["1:1", "16:9"],
    supportedRatios: form.imageRatios.length ? form.imageRatios : ["1:1", "16:9"],
    customParameters,
  };
  if (form.mediaType === "video") {
    inputsBlock.supportedResolutions = form.supportedResolutions?.length ? form.supportedResolutions : ["480p"];
    inputsBlock.supportedDurations = form.supportedDurations?.length ? form.supportedDurations : [5];
    inputsBlock.supportsAudio = form.supportsAudio ?? false;
  }
  if (form.mediaType === "audio") {
    inputsBlock.supportedFormats = form.supportedFormats?.length ? form.supportedFormats : ["wav", "mp3", "ogg_opus"];
    inputsBlock.allowCustomVoice = true;
    if (form.voicesJson?.trim()) {
      let parsedVoices: unknown;
      try {
        parsedVoices = JSON.parse(form.voicesJson);
      } catch {
        throw new Error("预设音色列表必须是合法的 JSON 数组");
      }
      if (!Array.isArray(parsedVoices)) {
        throw new Error("预设音色列表必须是 JSON 数组");
      }
      inputsBlock.voices = parsedVoices as { title: string; voice: string }[];
    }
  }
  const compactedRefs = compactReferenceInputs(form.referenceInputs);
  if (compactedRefs) {
    inputsBlock.referenceInputs = compactedRefs;
  }

  const definition: ComfyUiWorkflowDefinition = {
    name: form.name.trim(),
    modelId: form.modelId.trim(),
    mediaType: form.mediaType,
    generationMode: form.generationMode.trim() || "text2image",
    description: form.description.trim() || undefined,
    workflowJson: parsed.graph,
    inputs: inputsBlock,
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

const REF_SLOT_LABELS: Record<ComfyUiReferenceSlotKey, string> = {
  images: "参考图",
  firstFrame: "首帧图片",
  lastFrame: "尾帧图片",
  videos: "参考视频",
  audios: "参考音频",
};

/**
 * 画布提交前的客户端参考素材预校验（与后端 ComfyUiWorkflowCompiler 语义保持一致）。
 * 返回中文错误原因字符串；通过则返回 null。
 */
export function validateModelReferencesForCanvas(
  refInputs: ComfyUiReferenceInputsConfig | undefined,
  counts: Partial<Record<ComfyUiReferenceSlotKey, number>>,
): string | null {
  if (!refInputs) return null;
  const c: Record<ComfyUiReferenceSlotKey, number> = {
    images: counts.images ?? 0,
    firstFrame: counts.firstFrame ?? 0,
    lastFrame: counts.lastFrame ?? 0,
    videos: counts.videos ?? 0,
    audios: counts.audios ?? 0,
  };
  // 兼容 i2v fallbackFromImages
  if (c.firstFrame === 0 && c.images === 1 && refInputs.firstFrame?.enabled && refInputs.firstFrame.fallbackFromImages && !refInputs.images?.enabled) {
    c.firstFrame = 1;
    c.images = 0;
  }

  for (const slot of ["firstFrame", "lastFrame"] as const) {
    const spec = refInputs[slot];
    const actual = c[slot];
    if (!spec?.enabled) {
      if (actual > 0) return `当前工作流不支持传入${REF_SLOT_LABELS[slot]}`;
      continue;
    }
    if (spec.required && actual === 0) {
      return `缺少必填参考素材：${REF_SLOT_LABELS[slot]}`;
    }
  }

  for (const slot of ["images", "videos", "audios"] as const) {
    const spec = refInputs[slot];
    const actual = c[slot];
    if (!spec?.enabled) {
      if (actual > 0) return `当前工作流不支持传入${REF_SLOT_LABELS[slot]}`;
      continue;
    }
    const min = Math.max(spec.required ? 1 : 0, spec.minCount ?? 0);
    const max = spec.maxCount ?? 16;
    if (actual < min) {
      return `缺少必填参考素材：${REF_SLOT_LABELS[slot]}（至少需要 ${min} 个，当前 ${actual} 个）`;
    }
    if (actual > max) {
      return `${REF_SLOT_LABELS[slot]}数量超出限制（最多 ${max} 个，当前 ${actual} 个）`;
    }
  }

  const total = c.images + c.firstFrame + c.lastFrame + c.videos + c.audios;
  if (typeof refInputs.maxTotalCount === "number" && total > refInputs.maxTotalCount) {
    return `参考素材总数量超出限制（最多 ${refInputs.maxTotalCount} 个，当前 ${total} 个）`;
  }

  if (refInputs.requireAtLeastOneOf?.length) {
    const satisfied = refInputs.requireAtLeastOneOf.some((slot) => c[slot] > 0);
    if (!satisfied) {
      const names = refInputs.requireAtLeastOneOf.map((slot) => REF_SLOT_LABELS[slot] ?? slot);
      return `至少需要提供以下参考素材之一：${names.join("、")}`;
    }
  }
  return null;
}

export function resolveCanvasCustomParamValues(
  params: ComfyUiCustomParameter[] | undefined,
  existing: Record<string, unknown> | undefined,
): Record<string, unknown> {
  if (!Array.isArray(params) || params.length === 0) {
    return {};
  }
  const source = existing ?? {};
  const result: Record<string, unknown> = {};
  for (const param of params) {
    if (!param?.name) continue;
    const defVal = param.default !== undefined ? param.default : param.defaultValue;
    const prev = source[param.name];
    let validPrev = prev !== undefined;
    if (validPrev && param.type === "select" && Array.isArray(param.options) && param.options.length > 0) {
      validPrev = param.options.includes(String(prev));
    }
    if (validPrev) {
      result[param.name] = prev;
    } else if (defVal !== undefined) {
      result[param.name] = defVal;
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
