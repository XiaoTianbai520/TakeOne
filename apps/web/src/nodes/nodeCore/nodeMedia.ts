import { computed, toValue, type MaybeRefOrGetter } from "vue";
import type { NodeMediaValue } from "./values";
import { assetsApi } from "@/lib/assetsApi";
import { useAssetStatus, useCanvasMedia } from "@/lib/canvasMedia";

export function useNodeMedia() {
  const binding = useCanvasMedia()!;

  function useAssetUrl(asset: MaybeRefOrGetter<NodeMediaValue | undefined>) {
    const assetId = computed(() => toValue(asset)?.assetId);
    const assetStatus = useAssetStatus(assetId, binding?.projectId);
    const url = computed(() => assetId.value && assetStatus.value === "available"
      ? new URL(assetsApi.contentUrl(assetId.value), window.location.origin).href : "");
    return Object.assign(url, { assetStatus });
  }

  return { binding, useAssetUrl };
}
