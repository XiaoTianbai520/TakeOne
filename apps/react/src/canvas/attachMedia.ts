import { connectReference } from "./mentions";
import type { CanvasDocument, CanvasNode } from "./files";

export function connectUploadedMedia(current: CanvasDocument, ids: string[], targetId: string): CanvasDocument {
  return ids.reduce((document, id) => connectReference(document, id, targetId), current);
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
