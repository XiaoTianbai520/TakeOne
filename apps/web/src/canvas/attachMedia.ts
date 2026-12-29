import type { CanvasDocument, CanvasNode } from "./files";

// 连续放置时留出间隔。
const columnStep = 400;

export function adjacentPosition(
  nodes: CanvasNode[], source: CanvasNode, measure?: (id: string) => { height?: number; width?: number } | undefined,
) {
  const column = source.position.x + Math.max(columnStep, (measure?.(source.id)?.width ?? source.width ?? 0) + 70);
  const height = Math.max(320, (measure?.(source.id)?.height ?? source.height ?? 0) + 48);
  const obstacles = nodes.filter(item => item.position.x < column + columnStep &&
    item.position.x + (measure?.(item.id)?.width ?? item.width ?? 0) + 48 > column)
    .sort((a, b) => a.position.y - b.position.y);
  let row = source.position.y;
  for (const item of obstacles) {
    const bottom = item.position.y + Math.max(320, (measure?.(item.id)?.height ?? item.height ?? 0) + 48);
    if (row < bottom && row + height > item.position.y) row = bottom;
  }
  return { position: { x: column, y: row } };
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
