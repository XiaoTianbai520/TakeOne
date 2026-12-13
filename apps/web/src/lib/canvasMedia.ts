import { inject, ref, toValue, watch, type InjectionKey, type MaybeRefOrGetter } from "vue";
import { assetsApi, type AssetItemVO } from "./assetsApi";
import { guardedFetch } from "./http";
import { useAssetLibraryStore } from "@/stores/assetLibrary";

export const assetDragType = "application/x-takeone-asset";
export const canvasMediaKey: InjectionKey<{ projectId: number; canvasId: string; openTrash: () => void }> = Symbol("canvasMedia");

export function assetValue(item: Pick<AssetItemVO, "id" | "mimeType">) {
  return { assetId: item.id, mimeType: item.mimeType };
}

export function useCanvasMedia() {
  return inject(canvasMediaKey, undefined);
}

export function useAssetStatus(reference: MaybeRefOrGetter<string | undefined>, projectId?: number) {
  const status = ref<"checking" | "available" | "deleted" | "unavailable">("checking");
  const store = useAssetLibraryStore();
  const state = projectId ? store.libraryFor({ scope: "project", projectId }) : undefined;
  watch([
    () => toValue(reference),
    () => state?.mediaRevision,
    () => state?.mediaRevisions[toValue(reference) ?? ""],
  ], async ([assetId], _previous, onCleanup) => {
    status.value = "checking";
    if (!assetId) return;
    const controller = new AbortController();
    onCleanup(() => controller.abort());
    try {
      const response = await guardedFetch(assetsApi.contentUrl(assetId), {
        headers: { Range: "bytes=0-0" }, cache: "no-store", signal: controller.signal,
      });
      void response.body?.cancel().catch(() => undefined);
      if (controller.signal.aborted) return;
      status.value = response.status === 404 || response.headers.get("X-TakeOne-Asset-Deleted") === "true"
        ? "deleted" : response.ok ? "available" : "unavailable";
    } catch {
      if (!controller.signal.aborted) status.value = "unavailable";
    }
  }, { immediate: true });
  return status;
}
