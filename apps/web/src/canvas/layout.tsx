import { Graph, layout, type GraphLabel, type NodeLabel } from "@dagrejs/dagre";
import { Button } from "@heroui/react";
import { getViewportForBounds, useReactFlow, useStore } from "@xyflow/react";
import { Network } from "lucide-react";
import { useState } from "react";
import { useEditor } from "./editor";
import type { CanvasDocument, CanvasNode } from "./files";

function arrange(document: CanvasDocument, measure: (id: string) => { width?: number; height?: number } | undefined) {
  const graph = new Graph<GraphLabel, NodeLabel>({ compound: true });
  graph.setGraph({ rankdir: "LR", ranksep: 100, nodesep: 112 });
  graph.setDefaultEdgeLabel(() => ({}));
  // 使用独立图编号，避免文档中的任意 ID 与布局算法的临时节点重名。
  const keys = new Map(document.nodes.map((node, index) => [node.id, "card" + index]));
  for (const node of document.nodes) {
    const size = measure(node.id);
    if (!size?.width || !size.height) throw new Error("节点尺寸尚未就绪");
    graph.setNode(keys.get(node.id)!, { width: size.width, height: size.height });
  }
  for (const node of document.nodes) {
    if (node.parentNode) graph.setParent(keys.get(node.id)!, keys.get(node.parentNode)!);
  }
  for (const edge of document.edges) graph.setEdge(keys.get(edge.source)!, keys.get(edge.target)!);
  layout(graph);

  // Dagre 使用画布绝对中心坐标，文件中则保存相对父组左上角的位置。
  function box(id: string) {
    const { x, y, width, height } = graph.node(keys.get(id)!);
    if (!Number.isFinite(x) || !Number.isFinite(y)) throw new Error("节点坐标无效");
    return { x: x! - width / 2, y: y! - height / 2, width, height };
  }
  const nodes = document.nodes.map(node => {
    const { x, y, width, height } = box(node.id);
    const parent = node.parentNode ? box(node.parentNode) : { x: 0, y: 0 };
    const position = { x: x - parent.x, y: y - parent.y };
    if (node.type !== "canvasGroup") return { ...node, position };
    const { style } = node as CanvasNode & { style?: Record<string, unknown> };
    return { ...node, position, style: { ...style, width: width + "px", height: height + "px" } };
  });
  return { nodes, bounds: { x: 0, y: 0, width: graph.graph().width!, height: graph.graph().height! } };
}

export function AutoLayout() {
  const { edit, store } = useEditor();
  const flow = useReactFlow();
  const ready = useStore(state => state.nodeLookup.size > 0);
  const width = useStore(state => state.width);
  const height = useStore(state => state.height);
  const [error, report] = useState("");
  function run() {
    try {
      const { nodes, bounds } = arrange(store.getState().document, id => flow.getInternalNode(id)?.measured);
      const viewport = getViewportForBounds(bounds, width, height, 0.05, 1, "80px");
      edit(current => ({ ...current, nodes, viewport }), true);
      void flow.setViewport(viewport);
      report("");
    } catch {
      report("无法自动布局，请检查编组和连线后重试");
    }
  }
  return <>
    <span title="自动布局"><Button isIconOnly variant="ghost" aria-label="自动布局" isDisabled={!ready} onPress={run}>
      <Network size={16} className="-rotate-90" />
    </Button></span>
    {error && <p className="canvasIsland bottom-14 w-max text-sm" role="alert">{error}
      <Button variant="ghost" size="sm" onPress={() => report("")}>关闭</Button></p>}
  </>;
}
