import type { ComfyUiReferenceInputsConfig } from "@/components/settings/panels/mediaModel/comfyUiWorkflowApi";

export interface NodeToolInfo {
  nodeId: string;
  name: `node:${string}`;
  nodeLabel?: string;
  description: string;
  parameters: Record<string, unknown>;
}

export interface NodeToolCall {
  nodeId: string;
  name: `node:${string}`;
  args: Record<string, unknown>;
}

export interface NodeToolsContext {
  readonly tools: NodeToolInfo[];
  readonly version: number;
  list(nodeIds: string[], names?: string[]): IterableIterator<NodeToolInfo>;
  call(request: NodeToolCall, signal?: AbortSignal): Promise<unknown>;
}

export interface MediaCustomParameter {
  name: string;
  label?: string;
  type: "string" | "integer" | "number" | "boolean" | "select";
  required?: boolean;
  default?: unknown;
  defaultValue?: unknown;
  min?: number;
  max?: number;
  step?: number;
  options?: string[];
  description?: string;
}

export interface MediaModel {
  supportsPrice?: boolean;
  providerId: string;
  providerLabel: string;
  modelId: string;
  label: string;
  type: "image" | "video" | "audio";
  protocol?: string;
  generationMode?: string;
  workflowId?: string;
  workflowVersionId?: string;
  workflowVersionNumber?: number;
  legacyAliases?: { providerId: string; modelId: string }[];
  instanceStatus?: string | null;
  instanceStatusMessage?: string | null;
  promptRequired?: boolean;
  negativePromptEnabled?: boolean;
  customParameters?: MediaCustomParameter[];
  referenceInputs?: ComfyUiReferenceInputsConfig;
  mode?: unknown;
  imageSizes?: string[];
  imageRatios?: string[];
  supportedRatios?: string[];
  durationResolutionMap?: { duration: number[]; resolution: string[] }[];
  audio?: boolean | "optional";
  voices?: { title: string; voice: string }[];
  allowCustomVoice?: boolean;
  supportedFormats?: string[];
  supportedSampleRates?: number[];
  supportedLanguages?: string[];
  acceptsAudioTranscript?: boolean;
}

export interface MediaReference {
  path: string;
  mimeType: string;
  text?: string;
}

export interface MediaGenerationRequest {
  providerId: string;
  modelId: string;
  prompt: string;
  outputDirectory?: string;
  images?: MediaReference[];
  videos?: MediaReference[];
  audios?: MediaReference[];
  firstFrame?: MediaReference;
  lastFrame?: MediaReference;
  ratio?: string;
  size?: string;
  resolution?: string;
  duration?: number;
  generateAudio?: boolean;
  voice?: string;
  speed?: number;
  volume?: number;
  pitch?: number;
  language?: string;
  format?: string;
  sampleRate?: number;
  mode?: "singleImage" | "startEndRequired" | "endFrameOptional" | "startFrameOptional" | "text"
    | (`${"image" | "video" | "audio"}Reference:${number}`)[];
  negativePrompt?: string;
  other?: Record<string, unknown>;
}
