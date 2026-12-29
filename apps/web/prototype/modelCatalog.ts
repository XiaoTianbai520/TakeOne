import { createContext } from "react";
import { languageProviders, mediaProviders } from "@toonflow/providers";

export type Model = {
  id: string;
  label: string;
  type?: string;
  mode?: (string | string[])[];
  contextWindow?: number;
  maxOutputTokens?: number;
};

export type Provider = {
  id: string;
  label: string;
  enabled: boolean;
  models: Model[];
  protocol?: string;
  apiUrl?: string;
  supportsBalance?: boolean;
  region?: string;
  originals?: Model[];
};

export const Catalog = createContext<{
  text: Provider[];
  media: Provider[];
  save: (kind: "media" | "text", providers: Provider[]) => void;
} | null>(null);

export function textPreset(custom = false): Provider {
  const { id, label, apiUrl, protocol } = languageProviders.find((p) => p.id === "deepSeek")!;
  return custom
    ? { id: "", label: "", apiUrl: "", protocol, enabled: true, models: [{ id: "", label: "" }] }
    : { id, label, apiUrl, protocol, enabled: true, models: [{ id: "deepseek-chat", label: "DeepSeek Chat" }] };
}

export const mediaPresets: Provider[] = mediaProviders.map(({ id, label, models, rules }) => {
  const originals = models.map(({ id, label, type, mode }) => ({ id, label, type, mode }));
  return {
    id,
    label,
    enabled: true,
    models: originals,
    originals,
    apiUrl: rules.find((rule) => rule.field === "baseUrl")?.value,
    region: rules.find((rule) => rule.field === "isOverseas")?.value,
  };
});

export function mediaTypes(provider: Provider) {
  const labels: Record<string, string> = { image: "图片", video: "视频", audio: "音频" };
  return Object.keys(labels)
    .filter((type) => provider.models.some((m) => m.type === type))
    .map((type) => labels[type])
    .join("、");
}

export function describeModel(model: Model) {
  const types: Record<string, string> = { image: "图片", video: "视频", audio: "音频" };
  const modes: Record<string, string> = {
    text: "文字生成",
    multiReference: "多图参考",
    singleImage: "单图参考",
    startFrameOptional: "可选首帧",
    endFrameOptional: "可选尾帧",
    startEndRequired: "首尾帧",
  };
  const features = model.mode?.map((m) => (typeof m === "string" ? modes[m] : "多媒体参考")).filter(Boolean) ?? [];
  return [types[model.type ?? ""], ...features].join(" · ");
}

// 仅检查能否预览模型清单，不执行模板，也不保存连接规则或密钥。
export function previewTemplate(source: string): Provider {
  if (new Blob([source]).size > 2 * 1024 * 1024) throw Error("模板不能超过 2 MB。");
  let value;
  try {
    value = JSON.parse(source);
  } catch {
    throw Error("无法解析 JSON，请检查模板格式。");
  }
  const valid = (s: unknown) => typeof s === "string" && s.trim().length > 0;
  if (!valid(value?.id) || !valid(value.label) || !Array.isArray(value.models) || !value.models.length)
    throw Error("模板需要供应商 ID、名称和模型列表。");
  const originals = value.models.map((m: Model) => {
    if (!valid(m?.id) || !valid(m.label) || !["image", "video", "audio"].includes(m.type ?? "")) throw Error("请检查模型 ID、名称和媒体类型。");
    return { id: m.id.trim(), label: m.label.trim(), type: m.type };
  });
  if (new Set(originals.map((m: Model) => m.id)).size !== originals.length) throw Error("模型 ID 不能重复。");
  return { id: value.id.trim(), label: value.label.trim(), enabled: true, models: originals, originals };
}

export function validate(item: Provider, others: Provider[]) {
  if (!item.id.trim() || !item.label.trim())
    return { field: item.label.trim() ? "provider-id" : "provider-label", message: "请填写供应商 ID 和名称。" };
  if (others.some((p) => p.id === item.id.trim())) return { field: "provider-id", message: "供应商 ID 已存在，请修改或返回编辑已有供应商。" };
  if (item.protocol || item.apiUrl !== undefined) {
    const address = URL.parse(item.apiUrl ?? "");
    if (!address || !["https:", "http:"].includes(address.protocol) || address.username || address.password || address.search || address.hash)
      return { field: "api-url", message: "请填写有效的服务地址，不含账号、密码或查询参数。" };
  }
  const ids = item.models.map((m) => m.id.trim());
  if (!ids.length || ids.includes("")) return { field: "model-" + Math.max(ids.indexOf(""), 0) + "-id", message: "请填写模型 ID。" };
  const seen = new Set<string>();
  for (const [i, id] of ids.entries()) {
    if (seen.has(id)) return { field: "model-" + i + "-id", message: "模型 ID 不能重复。" };
    seen.add(id);
    for (const key of ["contextWindow", "maxOutputTokens"] as const) {
      const value = item.models[i][key];
      if (value !== undefined && (!Number.isSafeInteger(value) || value <= 0))
        return { field: "model-" + i + "-" + key, message: "用量限制应为正整数或留空。" };
    }
  }
}
