import { useQuery } from "@tanstack/react-query";
import { request, useUser } from "./session";

export type MediaType = "image" | "video" | "audio";
export type MediaMode = "text" | "singleImage" | "multiReference" | "startEndRequired" |
  "endFrameOptional" | "startFrameOptional" | string[];
export type ModelDefinition = {
  id: string;
  type: MediaType;
  label: string;
  mode?: MediaMode[];
  imageSizes?: string[];
  imageRatios?: string[];
  supportedRatios?: string[];
  durationResolutionMap?: { duration: number[]; resolution: string[] }[];
  voices?: { title: string; voice: string }[];
  supportedSampleRates?: number[];
  audio?: "optional" | boolean;
};

export type MediaModel = ModelDefinition & {
  providerId: string;
  providerLabel: string;
  modelId: string;
  mode: MediaMode[];
  batch?: boolean;
  protocol?: "comfyui";
  generationMode?: string;
  workflowVersionId?: string;
  referenceInputs?: Record<string, { enabled?: boolean; required?: boolean; maxCount?: number }>;
};

export const mediaModelsKey = (userId: number) => ["mediaModels", userId] as const;

// 只读当前账号可调用的模型目录。设置中的原始声明不能作为生成入口的依据。
export function useMediaModels() {
  const { id } = useUser();
  return useQuery({
    queryKey: mediaModelsKey(id),
    queryFn: async ({ signal }) => {
      const models = await request<MediaModel[]>({ url: "/api/ai/media/models", signal });
      return models.filter(model => ["image", "video", "audio"].includes(model.type))
        .map(model => {
          if (model.protocol !== "comfyui" || model.mode) return model;
          const requiresReference = Object.values(model.referenceInputs ?? {}).some(ref => ref.enabled && ref.required);
          return { ...model, mode: requiresReference ? [] : ["text"] as MediaMode[] };
        });
    },
  });
}
