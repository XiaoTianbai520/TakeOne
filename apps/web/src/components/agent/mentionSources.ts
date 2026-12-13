import { v4 } from "uuid";
import { inject } from "vue";
import { requestData } from "@/lib/http";
import { assetsApi, type AssetItemVO } from "@/lib/assetsApi";
import type { CanvasDetail, CanvasSummary } from "@/lib/canvasApi";
import { displayName } from "@/pages/assets/assetDisplay";
import { isNodeOutput, type NodeOutput } from "@/nodes/nodeCore/values";
import type { CanvasContext } from "@/pages/workspace/panels/canvas/canvasSchemas";
import type { AgentMention } from "./types";

type Thumbnail = { assetId: string; mimeType: string };
export type MentionAsset = AssetItemVO;
export type MentionOutput = { id: string; name: string; available: boolean; dataType: string; preview: string; thumbnail?: Thumbnail };
export type MentionNode = { id: string; name: string; outputCount: number; available: boolean; dataType?: string; thumbnail?: Thumbnail };
type CanvasNode = { id: string; type?: string; data?: { label?: string; outputs?: Record<string, unknown>; handles?: { id: string; label?: string }[] } };

function mediaThumbnail(output: NodeOutput): Thumbnail | undefined {
  if ((output.dataType === "IMAGE" || output.dataType === "VIDEO" || output.dataType === "MASK") && output.value.assetId) return output.value;
}

function nodeOutputs(node: CanvasNode) {
  return Object.entries(node.data?.outputs ?? {}).flatMap(([id, output]) => {
    if (!isNodeOutput(output)) return [];
    const name = node.data?.handles?.find(handle => handle.id === id)?.label ?? ({ image: "图片", video: "视频", audio: "音频", text: "文本" } as Record<string, string>)[id] ?? "节点输出";
    return [{ id, name, output, dataType: output.dataType, available: true,
      preview: typeof output.value === "object" ? "" : String(output.value).slice(0, 160), thumbnail: mediaThumbnail(output) }];
  });
}

function nodeName(node: CanvasNode) {
  return node.data?.label || "画布节点";
}

export function useMentionSources(projectId: number) {
  const getCanvas = inject<() => CanvasContext | undefined>("canvas");
  const inspectCanvas = inject<(id: string) => CanvasNode[] | undefined>("inspectCanvas");
  const canvasLabel = inject<(id: string) => string>("canvasLabel");
  function query<T>(operation: string, signal: AbortSignal, canvasId?: string) {
    return requestData<T>({ url: "/api/agent/mentionSource", params: { projectId, operation, canvasId }, signal });
  }

  async function getCanvasData(id: string, signal: AbortSignal) {
    const live = inspectCanvas?.(id);
    if (live) return { name: canvasLabel?.(id) || "画布", nodes: live };
    const result = await query<CanvasDetail>("getCanvas", signal, id);
    return { name: result.name, nodes: (result.content.nodes ?? []) as CanvasNode[] };
  }

  async function getNode(canvasId: string, nodeId: string, signal: AbortSignal) {
    const canvas = await getCanvasData(canvasId, signal);
    const node = canvas.nodes.find(item => item.id === nodeId);
    if (!node) throw new Error("该画布节点已不存在");
    return { node, canvasName: canvas.name };
  }

  return {
    currentCanvasId: () => getCanvas?.()?.id,
    canvases: (signal: AbortSignal) => query<CanvasSummary[]>("listCanvases", signal),
    async assets({ scope, query, cursor, signal }: { scope: "project" | "personal"; query: string; cursor?: string; signal: AbortSignal }) {
      const library = scope === "project" ? { scope, projectId } as const : { scope } as const;
      const page = Number(cursor) || 1;
      const result = await assetsApi.list(library, { query }, page, 30, signal);
      return { items: result.items, nextCursor: page * result.pageSize < result.total ? String(page + 1) : undefined };
    },
    async nodes({ canvasId, query, signal }: { canvasId: string; query: string; signal: AbortSignal }) {
      const canvas = await getCanvasData(canvasId, signal);
      const keyword = query.trim().toLocaleLowerCase();
      return canvas.nodes.filter(item => item.type !== "canvasGroup" && `${nodeName(item)} ${item.id}`.toLocaleLowerCase().includes(keyword)).map(item => {
        const outputs = nodeOutputs(item);
        return { id: item.id, name: nodeName(item), outputCount: outputs.length, available: !!outputs.length,
          dataType: outputs[0]?.dataType, thumbnail: outputs[0]?.thumbnail };
      });
    },
    async outputs({ canvasId, nodeId, signal }: { canvasId: string; nodeId: string; signal: AbortSignal }) {
      const { node } = await getNode(canvasId, nodeId, signal);
      return nodeOutputs(node);
    },
    selectAsset(item: AssetItemVO): AgentMention {
      return { id: v4(), label: displayName(item.name), source: { kind: "asset", assetId: item.id, scope: item.scope },
        dataType: item.mediaType.toUpperCase(), value: { assetId: item.id, mimeType: item.mimeType } };
    },
    async selectCanvas({ canvasId, nodeId, outputId, signal }: { canvasId: string; nodeId: string; outputId: string; signal: AbortSignal }): Promise<AgentMention> {
      const { node, canvasName } = await getNode(canvasId, nodeId, signal);
      const entry = nodeOutputs(node).find(item => item.id === outputId);
      if (!entry) throw new Error("该节点输出已不可用，请重新选择");
      const { value } = entry.output;
      return { id: v4(), label: `${nodeName(node)} · ${entry.name}`,
        source: { kind: "canvas", canvasId, canvasName, nodeId, nodeName: nodeName(node), outputId, outputName: entry.name },
        dataType: entry.dataType, value: typeof value === "object" ? { assetId: value.assetId, mimeType: value.mimeType } : value };
    },
  };
}
