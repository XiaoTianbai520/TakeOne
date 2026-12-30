import { hashKey } from "@tanstack/react-query";
import { z } from "zod";
import { saveSettings, type Settings } from "./store";

export const protocols = ["openai-completions", "openai-responses", "anthropic-messages"] as const;
export const writingInputs = ["image", "video"] as const;
export type WritingInput = typeof writingInputs[number];

export function supportsWritingInput(protocol: string, input: WritingInput) {
  return protocol === "openai-completions" ||
    (input === "image" && (protocol === "openai-responses" || protocol === "anthropic-messages"));
}

export const connection = z.object({
  protocol: z.enum(protocols),
  apiUrl: z.string().trim().refine(value => {
    try {
      const url = new URL(value);
      return /^https?:\/\//i.test(value) && !/[?#\s\\]/.test(value) && !url.username && !url.password;
    } catch {
      return false;
    }
  }, "请填写有效的 HTTP 或 HTTPS 基础地址，不能包含账号、密码或查询参数"),
  apiKey: z.string().trim(),
});

const limit = z.number("请填写正整数或留空").int("请填写安全整数").positive("请填写正整数").optional();
const model = z.looseObject({
  id: z.string().trim().min(1, "请输入模型 ID"),
  label: z.string().trim().optional(),
  contextWindow: limit,
  maxOutputTokens: limit,
  writingInputs: z.array(z.enum(writingInputs)).refine(
    items => new Set(items).size === items.length, "写作参考类型不能重复").optional(),
});
export const providerSchema = connection.extend({
  id: z.string().trim().max(64, "供应商 ID 最多 64 个字符")
    .regex(/^[a-zA-Z0-9][a-zA-Z0-9._-]*$/, "供应商 ID 需以字母或数字开头，可包含点、下划线和短横线"),
  label: z.string().trim().min(1, "请输入供应商名称").max(128, "供应商名称最多 128 个字符"),
  enabled: z.boolean(),
  models: z.array(model).min(1, "请至少添加一个模型").refine(
    models => new Set(models.map(row => row.id)).size === models.length, "模型 ID 不能重复"),
}).refine(provider => provider.models.every(item =>
  item.writingInputs?.every(input => supportsWritingInput(provider.protocol, input)) ?? true),
  "写作参考类型与当前协议不匹配，请核对模型设置");

export type Provider = z.infer<typeof providerSchema>;
export type Model = z.infer<typeof model>;

export function providers(settings: Settings): Provider[] {
  if (settings.providers === undefined) return [];
  if (!Array.isArray(settings.providers)) throw new Error("无法读取已保存的文本供应商");
  return settings.providers;
}

export function saveProvider(original: Provider | undefined, updated: Provider | null, onboarding = false) {
  return saveSettings(current => {
    const list = providers(current);
    const saved = original && list.find(item => item.id === original.id);
    if (original && hashKey([saved]) !== hashKey([original])) {
      throw new Error("该供应商已在其他窗口修改，请刷新页面后再试");
    }
    if (updated && list.some(item => item !== saved && item.id.toLowerCase() === updated.id.toLowerCase())) {
      throw new Error("供应商 ID 已存在");
    }
    const next = list.filter(item => item !== saved);
    if (updated) next.push(updated);
    return { providers: next, ...(onboarding ? { helloCompleted: true } : {}) };
  });
}
