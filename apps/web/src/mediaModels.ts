import { useQuery } from "@tanstack/react-query";
import type { ComfyUiCustomParameter, ComfyUiReferenceInputsConfig } from "@/components/settings/panels/mediaModel/comfyUiWorkflowApi";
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
  supportedLanguages?: string[];
  supportedFormats?: string[];
  allowCustomVoice?: boolean;
  acceptsAudioTranscript?: boolean;
  audio?: "optional" | boolean;
};

export type MediaModel = ModelDefinition & {
  providerId: string;
  providerLabel: string;
  modelId: string;
  mode: MediaMode[];
  batch?: boolean;
  negativePromptEnabled?: boolean;
  audioControls?: string[];
  numericControls?: string[];
  protocol?: "comfyui";
  generationMode?: string;
  workflowScope?: "personal" | "public";
  workflowId?: string;
  workflowVersionId?: string;
  workflowVersionNumber?: number;
  customParameters?: ComfyUiCustomParameter[];
  referenceInputs?: ComfyUiReferenceInputsConfig;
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
          const refs = model.referenceInputs;
          const requiresReference = refs && (refs.requireAtLeastOneOf?.length ||
            [refs.images, refs.audios, refs.videos, refs.firstFrame, refs.lastFrame]
              .some(ref => ref?.enabled && (ref.required || (ref.minCount ?? 0) > 0)));
          return { ...model, mode: requiresReference ? [] : ["text"] as MediaMode[] };
        });
    },
  });
}
