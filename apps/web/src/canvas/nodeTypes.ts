import { AudioLines, Image, Type, Video } from "lucide-react";
import { nodeLabels, type NodeType } from "@/nodes/catalog";
import type { CanvasNode } from "./files";

export { nodeLabels };
export const kinds = {
  textNode: { icon: Type, output: "text", inputs: ["text", "image", "video"], width: 304, height: 172 },
  imageNode: { icon: Image, output: "image", inputs: ["text", "image"], width: 304, height: 178 },
  videoNode: { icon: Video, output: "video", inputs: ["text", "image", "video", "audio"], width: 358, height: 178 },
  audioNode: { icon: AudioLines, output: "audio", inputs: ["text", "image", "audio"], width: 304, height: 178 },
};

export function kind(node: CanvasNode) {
  const type = node.type as NodeType;
  return Object.hasOwn(kinds, type) ? kinds[type] : undefined;
}

export function label(node: CanvasNode) {
  const name = node.data?.label;
  return typeof name === "string" && name ? name : nodeLabels[node.type as NodeType] ?? node.id;
}

export function newContentNode(type: NodeType, position: CanvasNode["position"], label: string, id = String(crypto.randomUUID())) {
  const { width, height } = kinds[type];
  return { id, type, position, width, height, data: { label, prompt: "", mentions: [], parameters: {} } };
}

export function assetNames(nodes: CanvasNode[], except?: string) {
  return new Set(nodes.filter(n => n.type !== "canvasGroup" && n.id !== except).map(n => label(n).trim()));
}

export function nextAssetName(nodes: CanvasNode[], base: string) {
  const names = assetNames(nodes);
  let name = base.trim();
  for (let i = 1; names.has(name); i++) name = base.trim() + " " + i;
  return name;
}
