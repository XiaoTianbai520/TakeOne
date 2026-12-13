import { ElMessage } from "element-plus";
import { assetsApi, type AssetItemVO, type VideoFrameSource } from "@/lib/assetsApi";
import { assetValue } from "@/lib/canvasMedia";
import { guardedFetch, workspaceHeaders } from "@/lib/http";
import { useAssetLibraryStore } from "@/stores/assetLibrary";
import type { NodeMediaValue } from "./values";

export type GenerationReference = { assetId: string };
type MediaInput = {
  providerId: string;
  modelId: string;
  prompt: string;
  images?: GenerationReference[];
  videos?: GenerationReference[];
  audios?: GenerationReference[];
  firstFrame?: GenerationReference;
  lastFrame?: GenerationReference;
};

export function generationReference(value: NodeMediaValue): GenerationReference {
  return { assetId: value.assetId };
}

export function useProjectMedia() {
  const store = useAssetLibraryStore();

  function admitted(projectId: number, message: string) {
    store.invalidate({ scope: "project", projectId });
    ElMessage.success(message);
  }

  async function upload(projectId: number, file: File, options?: { signal?: AbortSignal; source?: VideoFrameSource }) {
    const item = await assetsApi.upload({ scope: "project", projectId }, file, options);
    admitted(projectId, "已加入项目资产库");
    return assetValue(item);
  }

  async function generate<T extends MediaInput>(
    binding: { projectId: number; canvasId: string }, nodeId: string, mediaType: AssetItemVO["mediaType"], input: T, signal: AbortSignal,
  ) {
    const response = await guardedFetch("/api/ai/media/generate", {
      method: "POST", headers: { "Content-Type": "application/json", ...workspaceHeaders }, signal,
      body: JSON.stringify({
        ...input, projectId: binding.projectId, sourceCanvasId: binding.canvasId, sourceNodeId: nodeId, mediaType,
      }),
    });
    const result = await response.json() as { code: number; data?: { assets?: AssetItemVO[] } | AssetItemVO[] };
    const assets = Array.isArray(result.data) ? result.data : result.data?.assets;
    if (!response.ok || result.code !== 200 || !assets?.length || assets.some(item => !item.id || item.mediaType !== mediaType)) {
      throw new Error("生成失败，服务端未返回有效的入库资产");
    }
    admitted(binding.projectId, "生成结果已加入项目资产库");
    return assets;
  }

  return { upload, generate, admitted };
}
