import { kind } from "./node";
import type { CanvasDocument, CanvasEdge, CanvasNode } from "./files";

export function connectUploadedMedia(current: CanvasDocument, ids: string[], targetId: string): CanvasDocument {
  const target = current.nodes.find(node => node.id === targetId);
  if (!target) return current;
  const edges: CanvasEdge[] = [];
  for (const id of ids) {
    const source = current.nodes.find(node => node.id === id);
    const output = source && kind(source)?.output;
    if (!output || !kind(target)?.inputs.includes(output)) continue;
    edges.push({ id: crypto.randomUUID(), source: id, sourceHandle: output, target: targetId, targetHandle: "in" });
  }
  return { ...current, edges: [...current.edges, ...edges] };
}

export function positionUploadedMedia(current: CanvasDocument, ids: string[], point: CanvasNode["position"]) {
  const nodes = current.nodes.map(node => {
    const index = ids.indexOf(node.id);
    if (index < 0) return node;
    const position = { x: point.x + index * 336 - 144, y: point.y - 88 };
    return { ...node, position };
  });
  return { ...current, nodes };
}
