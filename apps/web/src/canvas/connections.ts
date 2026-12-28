import { isNodeOutput, type NodeMediaValue } from "@/nodes/nodeCore/values";
import type { MediaType } from "../mediaModels";
import type { CanvasDocument, CanvasNode } from "./files";
import { kind, label } from "./node";
import { canAddToSubject, completeSubject } from "./subject";

const portLabels: Record<string, string> = {
  text: "文本",
  image: "图片",
  video: "视频",
  audio: "音频",
  subject: "主体",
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
  if (output === "text") return true;
  if (output === "subject") return !!completeSubject(node);
  const values = node.data?.outputs;
  const value = values && typeof values === "object" && Reflect.get(values, output);
  return isNodeOutput(value) && value.dataType === output.toUpperCase();
}

export function getNodeOutputMedia(node: CanvasNode): NodeMediaValue | undefined {
  const output = kind(node)?.output;
  if (!output || output === "text" || output === "subject") return undefined;
  const values = node.data?.outputs;
  const result = values && typeof values === "object" && Reflect.get(values, output);
  if (isNodeOutput(result) && result.dataType === output.toUpperCase() && typeof result.value === "object") {
    return result.value;
  }
  return undefined;
}

export function isPendingUpstream(node: CanvasNode): boolean {
  return !!node.type?.endsWith("GenerationNode") && !hasNodeOutput(node);
}

export function isComposedVideo(node: CanvasNode): boolean {
  if (node.type !== "videoNode") return false;
  const data = node.data;
  if (!data) return false;
  return (
    data.origin === "composed" ||
    data.source === "composed" ||
    (typeof data.composedFromEditorId === "string" && data.composedFromEditorId.length > 0) ||
    (typeof data.compositionJobId === "string" && data.compositionJobId.length > 0) ||
    (typeof data.exportJobId === "string" && data.exportJobId.length > 0)
  );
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
  if (source.type === "subjectNode" && !completeSubject(source)) {
    return { valid: false, reason: "请先完善主体主图后再连出参考" };
  }
  if (!targetDef || !targetDef.inputs.includes(output)) {
    const port = portLabels[output] ?? output;
    if (target.type === "videoEditorNode") {
      return { valid: false, reason: `剪辑器仅支持接入视频或音频节点，不支持「${port}」类型` };
    }
    return { valid: false, reason: `「${label(target)}」不支持接入「${port}」类型输入` };
  }
  if (target.type === "subjectNode" && !canAddToSubject(source, target)) {
    return { valid: false, reason: "当前主体已包含同类素材或无法接入该类型输入" };
  }
  if (!source.type?.endsWith("GenerationNode") && output !== "text" && output !== "subject" && !hasNodeOutput(source, output)) {
    return { valid: false, reason: `上游「${label(source)}」尚未就绪` };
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
    if (!output || output === "text") continue;
    if (!hasNodeOutput(source, output)) {
      missing.push({ sourceId: source.id, label: label(source), output });
    }
  }
  if (!missing.length) return { waiting: false, missing: [], reason: "" };
  const names = missing.map(item => `「${item.label}」`).join("、");
  return {
    waiting: true,
    missing,
    reason: `等待输入：上游${names}尚未生成产物`,
  };
}

export type EditorInputItem = {
  edgeId: string;
  source: CanvasNode;
  output: "video" | "audio";
  label: string;
  ready: boolean;
  media?: NodeMediaValue;
  adoptedMismatch: boolean;
};

type ClipLike = {
  id?: unknown;
  sourceNodeId?: unknown;
  adoptedOutputUrl?: unknown;
  adoptedUrl?: unknown;
  linkedClipId?: unknown;
};

function readClips(value: unknown): ClipLike[] {
  return Array.isArray(value) ? value.filter((item): item is ClipLike => !!item && typeof item === "object") : [];
}

export function editorConnectedInputs(doc: CanvasDocument, editorId: string): EditorInputItem[] {
  const editor = doc.nodes.find(node => node.id === editorId && node.type === "videoEditorNode");
  if (!editor) return [];
  const byId = new Map(doc.nodes.map(node => [node.id, node]));
  const clips = [...readClips(editor.data?.videoClips), ...readClips(editor.data?.audioClips)];
  const items: EditorInputItem[] = [];
  for (const edge of doc.edges) {
    if (edge.target !== editorId) continue;
    const source = byId.get(edge.source);
    if (!source) continue;
    const output = kind(source)?.output;
    if (output !== "video" && output !== "audio") continue;
    const media = getNodeOutputMedia(source);
    const ready = !!media;
    const adoptedMismatch = ready && clips.some(clip => {
      if (clip.sourceNodeId !== source.id) return false;
      const adopted = typeof clip.adoptedOutputUrl === "string" ? clip.adoptedOutputUrl
        : typeof clip.adoptedUrl === "string" ? clip.adoptedUrl : undefined;
      return !!adopted && adopted !== media.url;
    });
    items.push({ edgeId: edge.id, source, output, label: label(source), ready, media, adoptedMismatch });
  }
  return items;
}

export function removeEditorSourceClips(doc: CanvasDocument, editorId: string, sourceId: string): CanvasDocument {
  return {
    ...doc,
    nodes: doc.nodes.map(node => {
      if (node.id !== editorId || node.type !== "videoEditorNode" || !node.data) return node;
      const hasVideo = Array.isArray(node.data.videoClips);
      const hasAudio = Array.isArray(node.data.audioClips);
      const hasSubtitles = Array.isArray(node.data.subtitles);
      if (!hasVideo && !hasAudio) return node;
      const nextData: Record<string, unknown> = { ...node.data };
      const removedVideoIds = new Set<string>();
      if (hasVideo) {
        const remainingVideos: ClipLike[] = [];
        for (const clip of node.data.videoClips as ClipLike[]) {
          if (clip?.sourceNodeId === sourceId) {
            if (typeof clip.id === "string") removedVideoIds.add(clip.id);
          } else {
            remainingVideos.push(clip);
          }
        }
        nextData.videoClips = remainingVideos;
      }
      if (hasAudio) {
        nextData.audioClips = (node.data.audioClips as ClipLike[])
          .filter(clip => clip?.sourceNodeId !== sourceId)
          .map(clip => typeof clip?.linkedClipId === "string" && removedVideoIds.has(clip.linkedClipId)
            ? { ...clip, linkedClipId: undefined, offsetFromLinkedSec: 0 }
            : clip);
      }
      if (hasSubtitles && removedVideoIds.size > 0) {
        nextData.subtitles = (node.data.subtitles as ClipLike[]).map(sub =>
          typeof sub?.linkedClipId === "string" && removedVideoIds.has(sub.linkedClipId)
            ? { ...sub, linkedClipId: undefined, offsetFromLinkedSec: 0 }
            : sub);
      }
      return { ...node, data: nextData };
    }),
    edges: doc.edges.filter(edge => !(edge.source === sourceId && edge.target === editorId)),
  };
}

function candidateList(node: CanvasNode, type: MediaType): NodeMediaValue[] {
  const values = node.data?.candidates;
  if (!Array.isArray(values)) return [];
  return values.filter((value): value is NodeMediaValue => isNodeOutput({ dataType: type.toUpperCase(), value }));
}

export function activeCandidateIndex(node: CanvasNode, type: MediaType): number {
  const candidates = candidateList(node, type);
  if (!candidates.length) return -1;
  const current = getNodeOutputMedia(node);
  if (current) {
    const byUrl = candidates.findIndex(item => item.url === current.url);
    if (byUrl >= 0) return byUrl;
  }
  const stored = node.data?.selectedCandidateIndex;
  if (typeof stored === "number" && Number.isInteger(stored) && stored >= 0 && stored < candidates.length) {
    return stored;
  }
  return 0;
}

export function selectCandidate(doc: CanvasDocument, nodeId: string, type: MediaType, indexOrUrl: number | string): CanvasDocument {
  const target = doc.nodes.find(node => node.id === nodeId);
  if (!target) return doc;
  const candidates = candidateList(target, type);
  if (!candidates.length) return doc;
  const index = typeof indexOrUrl === "number"
    ? indexOrUrl
    : candidates.findIndex(item => item.url === indexOrUrl);
  if (index < 0 || index >= candidates.length) return doc;
  const chosen = candidates[index];
  const outputs = target.data?.outputs;
  const nextOutputs = {
    ...(outputs && typeof outputs === "object" ? outputs : {}),
    [type]: { dataType: type.toUpperCase(), value: chosen },
  };
  return {
    ...doc,
    nodes: doc.nodes.map(node => node.id === nodeId
      ? { ...node, data: { ...node.data, selectedCandidateIndex: index, outputs: nextOutputs } }
      : node),
  };
}
