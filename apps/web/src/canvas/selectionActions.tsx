import type { CanvasNode } from "./files";

export function SelectionActions({ nodes, children }: { nodes: CanvasNode[]; children?: React.ReactNode }) {
  if (nodes.length < 2 || !children) return null;
  return <div className="canvasIsland nc nc-splice" role="toolbar" aria-label="多选操作">{children}</div>;
}
