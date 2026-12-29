import { connectReference } from "./mentions";
import type { CanvasDocument, CanvasNode } from "./files";

// 最宽的剪辑卡片为 380px，连续放置时留出间隔。
const columnStep = 400;

export function adjacentPosition(
  nodes: CanvasNode[], source: CanvasNode, measure?: (id: string) => { height?: number; width?: number } | undefined,
) {
  const index = new Map(nodes.map(node => [node.id, node]));
  function absolute(node: CanvasNode) {
    let { x, y } = node.position;
    const seen = new Set([node.id]);
    let parent = node.parentNode && index.get(node.parentNode);
    while (parent && !seen.has(parent.id)) {
      seen.add(parent.id);
      x += parent.position.x;
      y += parent.position.y;
      parent = parent.parentNode && index.get(parent.parentNode);
    }
    return { x, y };
  }
  // 分组本身是容器，避让所有层级的实际卡片，再换回原父组坐标。
  const origin = absolute(source);
  const column = origin.x + columnStep;
  const height = Math.max(320, (measure?.(source.id)?.height ?? 0) + 48);
  const obstacles = nodes.filter(item => item.type !== "canvasGroup")
    .map(item => ({ id: item.id, ...absolute(item) }))
    .filter(item => Math.abs(item.x - column) < columnStep)
    .sort((a, b) => a.y - b.y);
  let row = origin.y;
  for (const item of obstacles) {
    const bottom = item.y + Math.max(320, (measure?.(item.id)?.height ?? 0) + 48);
    if (row < bottom && row + height > item.y) row = bottom;
  }
  const x = source.position.x + columnStep;
  const y = source.position.y + (row - origin.y);
  return { parentNode: source.parentNode, position: { x, y } };
}

export function connectUploadedMedia(current: CanvasDocument, ids: string[], targetId: string): CanvasDocument {
  return ids.reduce((document, id) => connectReference(document, id, targetId), current);
}

export function positionUploadedMedia(current: CanvasDocument, ids: string[], point: CanvasNode["position"]) {
  const nodes = current.nodes.map(node => {
    const index = ids.indexOf(node.id);
    if (index < 0) return node;
    const position = { x: point.x + index * columnStep - 144, y: point.y - 88 };
    return { ...node, position };
  });
  return { ...current, nodes };
}
