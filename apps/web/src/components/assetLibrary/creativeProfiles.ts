import type {
  CreativeFieldDefinition,
  CreativeFieldType,
  CreativeProfilePayload,
  CreativeProfileValues,
  CreativeProfileView,
  CreativeTypePayload,
} from "./types";

/** 与服务端 CreativeProfileValidator 对齐的本地校验，避免无效字段定义或档案值发往网络。 */
export const FIELD_TYPE_OPTIONS: Array<{ value: CreativeFieldType; label: string }> = [
  { value: "text", label: "单行文本" },
  { value: "textarea", label: "多行文本" },
  { value: "number", label: "数字" },
  { value: "select", label: "单选" },
];

export const MAX_TYPE_NAME_LENGTH = 60;
export const MAX_PROFILE_NAME_LENGTH = 120;
export const MAX_FIELDS = 20;
export const MAX_FIELD_LABEL_LENGTH = 60;
export const MAX_SELECT_OPTIONS = 30;
const FIELD_KEY_PATTERN = /^[A-Za-z][A-Za-z0-9_]{0,39}$/;

export interface FieldDraft {
  key: string;
  label: string;
  type: CreativeFieldType;
  required: boolean;
  optionsText: string;
}

export type ValidationResult<T> = { ok: true; payload: T } | { ok: false; errors: string[] };

export function createEmptyFieldDraft(): FieldDraft {
  return { key: "", label: "", type: "text", required: false, optionsText: "" };
}

export function fieldsToDrafts(fields: CreativeFieldDefinition[]): FieldDraft[] {
  return fields.map(field => ({
    key: field.key,
    label: field.label,
    type: field.type,
    required: field.required,
    optionsText: (field.options ?? []).join("\n"),
  }));
}

export function parseOptions(text: string): string[] {
  return text
    .split(/\r?\n|,/)
    .map(option => option.trim())
    .filter(option => option.length > 0);
}

export function validateTypeDraft(
  name: string,
  drafts: FieldDraft[],
): ValidationResult<Omit<CreativeTypePayload, "scope" | "projectId">> {
  const errors: string[] = [];
  const trimmedName = name.trim();
  if (!trimmedName) errors.push("请输入类型名称");
  if (trimmedName.length > MAX_TYPE_NAME_LENGTH) errors.push(`类型名称最多 ${MAX_TYPE_NAME_LENGTH} 个字符`);
  if (drafts.length === 0) errors.push("至少定义一个描述字段");
  if (drafts.length > MAX_FIELDS) errors.push(`最多定义 ${MAX_FIELDS} 个字段`);
  const seenKeys = new Set<string>();
  const fields: CreativeFieldDefinition[] = [];
  drafts.forEach((draft, index) => {
    const at = `第 ${index + 1} 个字段`;
    const key = draft.key.trim();
    const label = draft.label.trim();
    if (!FIELD_KEY_PATTERN.test(key)) errors.push(`${at}：标识须以字母开头，仅含字母、数字、下划线，最多 40 字符`);
    else if (seenKeys.has(key)) errors.push(`${at}：字段标识 ${key} 重复`);
    seenKeys.add(key);
    if (!label) errors.push(`${at}：请输入字段名称`);
    if (label.length > MAX_FIELD_LABEL_LENGTH) errors.push(`${at}：字段名称最多 ${MAX_FIELD_LABEL_LENGTH} 个字符`);
    let options: string[] | null = null;
    if (draft.type === "select") {
      options = Array.from(new Set(parseOptions(draft.optionsText)));
      if (options.length === 0) errors.push(`${at}：单选字段至少需要一个选项`);
      if (options.length > MAX_SELECT_OPTIONS) errors.push(`${at}：最多 ${MAX_SELECT_OPTIONS} 个选项`);
      if (options.some(option => option.length > 60)) errors.push(`${at}：选项最多 60 个字符`);
    }
    fields.push({ key, label, type: draft.type, required: draft.required, options });
  });
  if (errors.length) return { ok: false, errors };
  return { ok: true, payload: { name: trimmedName, fields } };
}

export type ProfileValueDraft = Record<string, string>;

export function profileToDraft(profile: Pick<CreativeProfileView, "fields" | "values"> | null): ProfileValueDraft {
  const draft: ProfileValueDraft = {};
  for (const field of profile?.fields ?? []) {
    const value = profile?.values?.[field.key];
    draft[field.key] = value === null || value === undefined ? "" : String(value);
  }
  return draft;
}

export function validateProfileDraft(
  name: string,
  fields: CreativeFieldDefinition[],
  draft: ProfileValueDraft,
): ValidationResult<Omit<CreativeProfilePayload, "scope" | "projectId" | "typeId">> {
  const errors: string[] = [];
  const trimmedName = name.trim();
  if (!trimmedName) errors.push("请输入创作资产名称");
  if (trimmedName.length > MAX_PROFILE_NAME_LENGTH) errors.push(`创作资产名称最多 ${MAX_PROFILE_NAME_LENGTH} 个字符`);
  const values: CreativeProfileValues = {};
  for (const field of fields) {
    const raw = (draft[field.key] ?? "").trim();
    if (!raw) {
      if (field.required) errors.push(`请填写必填字段：${field.label}`);
      continue;
    }
    if (field.type === "number") {
      const number = Number(raw);
      if (!Number.isFinite(number)) {
        errors.push(`${field.label} 必须是有效数字`);
        continue;
      }
      values[field.key] = number;
    } else if (field.type === "select") {
      if (!(field.options ?? []).includes(raw)) {
        errors.push(`${field.label} 不在可选选项中`);
        continue;
      }
      values[field.key] = raw;
    } else {
      if (raw.length > 20000) errors.push(`${field.label} 文本过长`);
      values[field.key] = raw;
    }
  }
  if (errors.length) return { ok: false, errors };
  return { ok: true, payload: { name: trimmedName, values } };
}

/** 分组条在再次点击当前档案时取消分组。 */
export function toggleProfileFilter(current: string, id: string): string {
  return current === id ? "" : id;
}

/** 档案被删除、或作用域切换/刷新后档案已不可见时，清掉失效分组选择。 */
export function reconcileProfileFilter(profiles: CreativeProfileView[], current: string): string {
  if (!current) return "";
  return profiles.some(profile => profile.id === current) ? current : "";
}

/** 仅用于展示：组内计数可重叠，不能相加作为总体；总体去重数由 linkedAssetCount 提供。 */
export function profileGroupSummary(profiles: CreativeProfileView[]): {
  profileCount: number;
  assignedLinks: number;
} {
  return {
    profileCount: profiles.length,
    assignedLinks: profiles.reduce((sum, profile) => sum + Math.max(0, profile.assetCount || 0), 0),
  };
}

export function formatProfileValue(field: CreativeFieldDefinition, value: unknown): string {
  if (value === null || value === undefined || value === "") return "—";
  if (field.type === "number" && typeof value === "number") return Number.isFinite(value) ? String(value) : "—";
  return String(value);
}
