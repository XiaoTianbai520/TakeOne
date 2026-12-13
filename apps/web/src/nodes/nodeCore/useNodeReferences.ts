import { computed, ref } from "vue";
import { useNode, useVueFlow } from "@vue-flow/core";
import type { NodeData } from "@/nodes/nodeCore/connection";
import { useNodeEvent } from "@/nodes/nodeCore/nodeEvent";
import { assetValue } from "@/lib/canvasMedia";
import type { AssetItemVO } from "@/lib/assetsApi";
import type { NodeInputValue } from "@/nodes/nodeCore/values";

export function useNodeReferences(handleId = "in") {
  const { id, node } = useNode<NodeData & { referenceOrder?: Record<string, string[]>; assetReferences?: (Pick<AssetItemVO, "mediaType" | "mimeType"> & { assetId: string })[] }>();
  const { removeEdges } = useVueFlow();
  const inputValues = ref<NodeInputValue[]>([]);
  const previews = ref(new Map<string, string>());
  const refList = computed({
    get() {
      const order = new Map(node.data.referenceOrder?.[handleId]?.map((key, index) => [key, index]));
      const picked = (node.data.assetReferences ?? []).map(item => ({
        source: "asset", sourceHandle: item.assetId,
        dataType: { image: "IMAGE", video: "VIDEO", audio: "AUDIO" }[item.mediaType],
        value: { assetId: item.assetId, mimeType: item.mimeType },
      } as NodeInputValue));
      return [...inputValues.value, ...picked].sort((a, b) => (order.get(referenceKey(a)) ?? order.size) - (order.get(referenceKey(b)) ?? order.size));
    },
    set(values: NodeInputValue[]) {
      node.data.referenceOrder = { ...node.data.referenceOrder, [handleId]: values.map(referenceKey) };
    },
  });
  const referenceMentions = computed(() => refList.value.flatMap((item, index) =>
    typeof item.dataType === "string" && ["IMAGE", "VIDEO", "AUDIO", "STRING", "FILE"].includes(item.dataType)
      ? [{
          id: referenceKey(item),
          name: `参考 ${index + 1}`,
          value: `{{ref ${index + 1}}}`,
          avatar: previews.value.get(referenceKey(item)) || undefined,
        }]
      : []
  ));

  useNodeEvent().on(`input:${handleId}`, (values) => {
    inputValues.value = values;
    const ids = new Set(values.filter(item => item.dataType === "IMAGE" || item.dataType === "VIDEO").map(referenceKey));
    for (const key of previews.value.keys()) {
      if (!ids.has(key)) previews.value.delete(key);
    }
  });

  function setReferencePreview(item: NodeInputValue, url: string) {
    previews.value.set(referenceKey(item), url);
  }

  function removeReference(item: NodeInputValue) {
    if (item.source === "asset") {
      node.data.assetReferences = node.data.assetReferences?.filter(asset => asset.assetId !== item.sourceHandle);
      return;
    }
    removeEdges(edges => edges.filter(edge =>
      edge.target === id && edge.targetHandle === handleId && edge.source === item.source && edge.sourceHandle === item.sourceHandle
    ));
  }

  function addAsset(asset: AssetItemVO) {
    if (node.data.assetReferences?.some(item => item.assetId === asset.id)) return;
    node.data.assetReferences = [...(node.data.assetReferences ?? []), { ...assetValue(asset), mediaType: asset.mediaType }];
  }

  return { addAsset, refList, referenceMentions, setReferencePreview, removeReference };
}

function referenceKey(item: NodeInputValue) {
  return encodeURIComponent(JSON.stringify([item.source, item.sourceHandle]));
}
