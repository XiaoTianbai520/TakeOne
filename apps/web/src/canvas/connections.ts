import { isNodeOutput, type NodeMediaValue } from "@/nodes/nodeCore/values";
import type { CanvasDocument, CanvasNode } from "./files";
import { kind, label } from "./nodeTypes";

const portLabels: Record<string, string> = {
  text: "文本",
  image: "图片",
  video: "视频",
  audio: "音频",
};

export type ConnectionAttempt = {
  source?: string | null;
  target?: string | null;
  sourceHandle?: string | null;
  targetHandle?: string | null;
};

export type ConnectionCheck = { valid: true } | { valid: false; reason: string };

export function hasNodeOutput(node: CanvasNode, output = kind(node)?.output): boolean {
  if (!output) return false;
  if (output === "text") return !!node.data?.textPath;
  const values = node.data?.outputs;
  const value = values && typeof values === "object" && Reflect.get(values, output);
  return isNodeOutput(value) && value.dataType === output.toUpperCase();
}

export function getNodeOutputMedia(node: CanvasNode): NodeMediaValue | undefined {
  const output = kind(node)?.output;
  if (!output || output === "text") return undefined;
  const values = node.data?.outputs;
  const result = values && typeof values === "object" && Reflect.get(values, output);
  if (isNodeOutput(result) && result.dataType === output.toUpperCase() && typeof result.value === "object") {
    return result.value;
  }
  return undefined;
}

export function isPendingUpstream(node: CanvasNode): boolean {
  return !hasNodeOutput(node);
}

export function isComposedVideo(node: CanvasNode): boolean {
  return node.type === "videoNode" && node.data?.origin === "composed";
}

export function validateConnection(doc: CanvasDocument, connection: ConnectionAttempt): ConnectionCheck {
  const { source: sourceId, target: targetId, sourceHandle, targetHandle } = connection;
  if (!sourceId || !targetId) return { valid: false, reason: "请连接有效的画布节点" };
  if (sourceId === targetId) return { valid: false, reason: "不能将节点连接到自身" };
  const source = doc.nodes.find(node => node.id === sourceId);
  const target = doc.nodes.find(node => node.id === targetId);
  if (!source || !target) return { valid: false, reason: "请连接当前画布中存在的节点" };
  if (doc.edges.some(edge => edge.source === sourceId && edge.target === targetId)) {
    return { valid: false, reason: "这两个节点之间已存在连线，不可重复连线" };
  }
  const sourceDef = kind(source);
  const targetDef = kind(target);
  const output = sourceDef?.output;
  if (!output) return { valid: false, reason: `「${label(source)}」没有可连出的输出端口` };
  if (sourceHandle && sourceHandle !== output) {
    return { valid: false, reason: "输出端口与节点类型不匹配，请重新连接" };
  }
  if (targetHandle && targetHandle !== "in") {
    return { valid: false, reason: "请连接到目标节点的输入端口" };
  }
  if (!targetDef?.inputs.includes(output)) {
    return { valid: false, reason: "「" + label(target) + "」不支持接入「" + (portLabels[output] ?? output) + "」类型输入" };
  }
  return { valid: true };
}

export type WaitingInput = { sourceId: string; label: string; output: string };

export function waitingInputs(doc: CanvasDocument, nodeId: string): {
  waiting: boolean;
  missing: WaitingInput[];
  reason: string;
} {
  const target = doc.nodes.find(node => node.id === nodeId);
  if (!target) return { waiting: false, missing: [], reason: "" };
  const byId = new Map(doc.nodes.map(node => [node.id, node]));
  const seen = new Set<string>();
  const missing: WaitingInput[] = [];
  for (const edge of doc.edges) {
    if (edge.target !== nodeId || seen.has(edge.source)) continue;
    seen.add(edge.source);
    const source = byId.get(edge.source);
    if (!source) continue;
    const output = kind(source)?.output;
    if (!output) continue;
    if (!hasNodeOutput(source, output)) {
      missing.push({ sourceId: source.id, label: label(source), output });
    }
  }
  if (!missing.length) return { waiting: false, missing: [], reason: "" };
  const names = missing.map(item => `「${item.label}」`).join("、");
  return {
    waiting: true,
    missing,
    reason: `等待输入：上游${names}尚无内容`,
  };
}
