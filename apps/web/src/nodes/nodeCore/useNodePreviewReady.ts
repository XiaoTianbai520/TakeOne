import { ref, watch, type Ref } from "vue";
import { useNode, useNodeId } from "@vue-flow/core";

type PreviewObserver = { observer: IntersectionObserver; targets: Map<Element, Set<Ref<boolean>>> };
let previewObserver: PreviewObserver | undefined;

export function useNodePreviewReady() {
  const nodeId = useNodeId();
  const ready = ref(!nodeId || typeof IntersectionObserver === "undefined");
  if (ready.value) return ready;
  const { nodeEl } = useNode();
  if (!previewObserver) {
    const targets: PreviewObserver["targets"] = new Map();
    const observer = new IntersectionObserver(entries => {
      for (const entry of entries) {
        if (!entry.isIntersecting) continue;
        targets.get(entry.target)?.forEach(value => { value.value = true; });
        targets.delete(entry.target);
        observer.unobserve(entry.target);
      }
    }, { rootMargin: "240px" });
    previewObserver = { observer, targets };
  }
  const { observer, targets } = previewObserver;
  // ACT: 首次靠近视口才挂载预览，之后保留尺寸、播放器及节点 UI 状态；不卸载节点运行时。
  watch(nodeEl, (element, _previous, onCleanup) => {
    if (!element || ready.value) return;
    const subscribers = targets.get(element) ?? new Set<Ref<boolean>>();
    subscribers.add(ready);
    targets.set(element, subscribers);
    observer.observe(element);
    onCleanup(() => {
      subscribers.delete(ready);
      if (targets.get(element) === subscribers && !subscribers.size) {
        targets.delete(element);
        observer.unobserve(element);
      }
    });
  }, { immediate: true, flush: "post" });
  return ready;
}
