import axios from "axios";
import {
  type ComfyUiCustomParameter,
  type ComfyUiReferenceInputsConfig,
  type ComfyUiValidationResult,
  type ComfyUiWorkflow,
  type ComfyUiWorkflowMediaType,
} from "./comfyUiWorkflowApi";

export type ComfyUiBuiltinPreset = {
  presetId: string;
  familyId: string;
  familyLabel: string;
  modelId: string;
  name: string;
  mediaType: ComfyUiWorkflowMediaType;
  generationMode: string;
  description: string;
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

export type CanvasModelMatchable = {
  providerId: string;
  modelId: string;
};

const noCacheHeaders = { "Cache-Control": "no-cache" };

export function findCanvasMediaModel<T extends CanvasModelMatchable>(
  models: readonly T[],
  rawModelValue: string | undefined,
): T | undefined {
  if (!rawModelValue) return undefined;
  return models.find((item) => JSON.stringify([item.providerId, item.modelId]) === rawModelValue);
}

export function resolveCanvasModelSelectValue<T extends CanvasModelMatchable>(
  models: readonly T[],
  rawModelValue: string | undefined,
): string {
  if (!rawModelValue) return "";
  const matched = findCanvasMediaModel(models, rawModelValue);
  if (!matched) return "";
  return JSON.stringify([matched.providerId, matched.modelId]);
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
