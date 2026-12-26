import { z } from "zod";
import { defaultOutputFieldForType, parseComfyUiApiGraph, type ComfyUiWorkflow as Workflow,
  type ComfyUiWorkflowBinding as Binding, type ComfyUiCustomParameter as Param,
  type ComfyUiReferenceSlotConfig, type ComfyUiReferenceSlotKey, type ComfyUiWorkflowMediaType,
} from "../../../web/src/components/settings/panels/mediaModel/comfyUiWorkflowApi";

export const slots = { images: "参考图片", firstFrame: "首帧", lastFrame: "尾帧", videos: "参考视频", audios: "参考音频" };
export const keys = Object.keys(slots) as ComfyUiReferenceSlotKey[];
export const modes = { image: "text2image", video: "text2video", audio: "tts" };
export const json = (value: unknown) => JSON.stringify(value, null, 2);

// 草稿允许先保存、后验证。拒绝无法由表单安全表示的内容，避免把它们转为空值重新保存。
const editable = z.object({
  workflowJson: z.record(z.string(), z.unknown()),
  inputs: z.object({
    customParameters: z.array(z.object({
      name: z.string(), type: z.enum(["string", "integer", "number", "boolean", "select"]), required: z.boolean().optional(),
    })).optional(),
    referenceInputs: z.record(z.string(), z.unknown()).optional(),
  }).optional(),
  bindings: z.array(z.object({ kind: z.enum(["fixed", "input", "conditional", "derived", "repeat"]) })),
  outputs: z.array(z.record(z.string(), z.unknown())),
});

export function canOpenDraft(workflow: Workflow) {
  return editable.safeParse(workflow.draftDefinition).success;
}

function object(text: string, label: string) {
  const result = z.string().transform((s, ctx) => {
    try { return JSON.parse(s); } catch {
      ctx.addIssue({ code: "custom", message: "JSON 格式有误" });
      return z.NEVER;
    }
  }).pipe(z.record(z.string(), z.unknown())).safeParse(text);
  if (!result.success) throw new Error(label + "须为 JSON 对象");
  return result.data;
}

export function parameter(p: Param = { name: "", type: "string" }) {
  const { name, type, label, required, default: original, defaultValue, options, min, max, step, ...rest } = p;
  const value = original ?? defaultValue;
  return {
    name, type, label: label ?? "", required: !!required, value: value == null ? "" : String(value),
    defaultKey: original === undefined && defaultValue !== undefined ? "defaultValue" as const : "default" as const,
    min: min ?? "", max: max ?? "", step: step ?? "", optionsText: JSON.stringify(options ?? []), rest,
  };
}

function readParam(p: ReturnType<typeof parameter>) {
  const { name, type, label, required, value, optionsText, rest } = p;
  if (!name.trim()) throw new Error("请输入参数名");
  const param: Param = { ...rest, name: name.trim(), type, label, required };
  if (type === "select") {
    try { param.options = JSON.parse(optionsText); } catch { throw new Error(name + " 的下拉选项须为 JSON 数组"); }
    if (!Array.isArray(param.options) || !param.options.length) throw new Error(name + " 至少需要一个选项");
  }
  if (type === "integer" || type === "number") {
    for (const key of ["min", "max", "step"] as const) {
      if (p[key] !== "") param[key] = Number(p[key]);
    }
    if (value !== "") {
      const schema = type === "integer" ? z.int() : z.number();
      if (!value.trim() || !schema.safeParse(Number(value)).success) throw new Error(name + " 的默认值须为" + (type === "integer" ? "整数" : "数字"));
      param[p.defaultKey] = Number(value);
    }
  } else if (type === "boolean" && value !== "") {
    if (!["true", "false"].includes(value)) throw new Error(name + " 的默认值须为 true 或 false");
    param[p.defaultKey] = value === "true";
  } else if (value !== "") param[p.defaultKey] = value;
  return param;
}

export function binding(b: Binding = { kind: "input", source: "prompt" }) {
  const { nodeId, inputName, kind, source, ...rest } = b;
  return { kind, nodeId: nodeId ?? "", inputName: inputName ?? "", source: source ?? "",
    extra: json(kind === "input" ? rest : kind === "conditional" || kind === "repeat" ? b : { ...rest, source }) };
}

function readBinding(b: ReturnType<typeof binding>, i: number) {
  const details = object(b.extra, "绑定 " + (i + 1));
  if (b.kind === "conditional" || b.kind === "repeat") return { ...details, kind: b.kind };
  return { ...details, kind: b.kind, nodeId: b.nodeId || undefined, inputName: b.inputName || undefined,
    ...(b.kind === "input" ? { source: b.source } : {}) };
}

export function draftValues(workflow?: Workflow) {
  const def = workflow?.draftDefinition;
  const { customParameters = [], referenceInputs = {}, ...general } = def?.inputs ?? { prompt: { enabled: true, required: true } };
  const { images, firstFrame, lastFrame, videos, audios, ...limits } = referenceInputs;
  const refs: Record<ComfyUiReferenceSlotKey, ComfyUiReferenceSlotConfig> = {
    images: images ?? {}, firstFrame: firstFrame ?? {}, lastFrame: lastFrame ?? {}, videos: videos ?? {}, audios: audios ?? {},
  };
  return {
    name: def?.name ?? "", modelId: def?.modelId ?? "", scope: workflow?.scope ?? "personal",
    mediaType: (def?.mediaType ?? "image") as ComfyUiWorkflowMediaType, mode: def?.generationMode ?? modes.image,
    description: def?.description ?? "", graph: def ? json(def.workflowJson) : "",
    params: customParameters.map(parameter), refs, limits: json(limits), inputs: json(general),
    bindings: (def?.bindings ?? []).map(binding),
    output: def?.outputs[0]?.nodeId ?? "", field: def?.outputs[0]?.field ?? defaultOutputFieldForType(def?.mediaType ?? "image"),
  };
}

export type Draft = ReturnType<typeof draftValues>;

export function draftPayload(form: Draft, workflow?: Workflow) {
  const def = workflow?.draftDefinition;
  const graph = parseComfyUiApiGraph(form.graph);
  if (!graph.graph) throw new Error(graph.error);
  const inputs = object(form.inputs, "通用参数");
  if ("customParameters" in inputs || "referenceInputs" in inputs) throw new Error("请在动态参数与参考素材栏编辑对应字段");
  const referenceInputs = object(form.limits, "组合限制");
  for (const key of keys) {
    if (key in referenceInputs) throw new Error("请在参考素材栏编辑" + slots[key]);
    const ref = form.refs[key];
    if (ref.enabled) referenceInputs[key] = ref;
    else if (def?.inputs?.referenceInputs?.[key]) referenceInputs[key] = { ...ref, enabled: false, required: false };
  }
  const output = form.output || graph.suggestedOutputNodeId;
  if (!graph.nodes.some(node => node.nodeId === output)) throw new Error("请选择可用的输出节点");
  return {
    scope: form.scope, revision: workflow?.revision,
    definition: {
      ...def, name: form.name, modelId: form.modelId, description: form.description,
      mediaType: form.mediaType, generationMode: form.mode, workflowJson: JSON.parse(form.graph),
      inputs: { ...inputs, customParameters: form.params.map(readParam), referenceInputs },
      bindings: form.bindings.map(readBinding),
      outputs: [{ ...def?.outputs[0], nodeId: output, mediaType: form.mediaType, field: form.field }, ...(def?.outputs.slice(1) ?? [])],
    },
  };
}
