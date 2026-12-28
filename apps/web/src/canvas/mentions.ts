import { z } from "zod";
import type { CanvasDocument, CanvasNode } from "./files";
import { label, kind } from "./node";
import { hasNodeOutput, removeEditorSourceClips } from "./connections";
import { completeSubject, removeSubjectInput } from "./subject";

// 坐标同 textarea.selectionStart、Java String，UTF-16 左闭右开，包括 @。
const schema = z.array(z.strictObject({ sourceId: z.string().min(1), start: z.int().nonnegative(), end: z.int().positive() }));
export type Mention = z.infer<typeof schema>[number];
export type Prompt = { prompt: string; mentions: Mention[] };

export function promptOf(node: CanvasNode): Prompt {
  const prompt = typeof node.data?.prompt === "string" ? node.data.prompt : "";
  return { prompt, mentions: schema.safeParse(node.data?.mentions).data ?? [] };
}

export function fileInputs(node: CanvasNode) {
  return z.array(z.object({sourceId:z.string(),role:z.string()})).safeParse(node.data?.fileInputs).data ?? [];
}

export function available(source: CanvasNode, target: CanvasNode) {
  const output = kind(source)?.output;
  if (fileInputs(target).some(item => item.sourceId === source.id)) return false;
  if (!output || source.id === target.id || !kind(target)?.inputs.includes(output)) return false;
  if (output === "subject") return !!completeSubject(source);
  if (output === "text") return true;
  if (source.type?.endsWith("GenerationNode")) return true;
  return hasNodeOutput(source, output);
}

// 仅改写已标注的区间。同名手写文字、粘贴内容、标点与换行逐字保留。
export function mapMentions(input: Prompt, change: (item: Mention, text: string) => string | null): Prompt {
  let offset = 0;
  let prompt = "";
  const mentions: Mention[] = [];
  for (const item of input.mentions) {
    prompt += input.prompt.slice(offset, item.start);
    const text = change(item, input.prompt.slice(item.start, item.end));
    if (text !== null) {
      mentions.push({ ...item, start: prompt.length, end: prompt.length + text.length });
      prompt += text;
    }
    offset = item.end;
  }
  return { prompt: prompt + input.prompt.slice(offset), mentions };
}

function promptChange(node: CanvasNode, input: Prompt) {
  const speakers = node.data?.speakers;
  const previous = promptOf(node).mentions;
  const removed = new Set(previous.map(item => item.sourceId));
  for (const item of input.mentions) removed.delete(item.sourceId);
  return {
    prompt: input.prompt, mentions: input.mentions.length || node.data?.fileInputs ? input.mentions : undefined,
    ...(Array.isArray(speakers) && removed.size ? { speakers: speakers.filter(id => !removed.has(id)) } : {}),
  };
}

export function rewriteReferences(current: CanvasDocument, sourceId: string, name?: string, targetId?: string) {
  const nodes = current.nodes.map(node => {
    if (targetId && node.id !== targetId) return node;
    const files = fileInputs(node);
    if (!name && files.some(item => item.sourceId === sourceId)) {
      return { ...node, data: { ...node.data, fileInputs: files.filter(item => item.sourceId !== sourceId) } };
    }
    if (!node.data?.mentions) return node;
    const input = promptOf(node);
    if (!input.mentions.some(item => item.sourceId === sourceId)) return node;
    const next = mapMentions(input, (item, text) => item.sourceId === sourceId ? name ? "@" + name : null : text);
    return { ...node, data: { ...node.data, ...promptChange(node, next), mentions: next.mentions } };
  });
  return { ...current, nodes, edges: name ? current.edges : current.edges.filter(edge =>
    edge.source !== sourceId || (targetId && edge.target !== targetId)) };
}

// 选区只要碰到真实提及，就按整个提及编辑，不会留下半个失效名称。
export function splicePrompt(input: Prompt, start: number, end: number, text: string, sourceId?: string) {
  for (const item of input.mentions) {
    if (item.start < end && item.end > start) {
      start = Math.min(start, item.start);
      end = Math.max(end, item.end);
    }
  }
  const cursor = start + text.length;
  const shift = cursor - end;
  const mentions = [
    ...input.mentions.filter(item => item.end <= start),
    ...(sourceId ? [{ start, end: cursor, sourceId }] : []),
    ...input.mentions.filter(item => item.start >= end).map(item => ({ ...item, start: item.start + shift, end: item.end + shift })),
  ];
  const prompt = input.prompt.slice(0, start) + text + input.prompt.slice(end);
  return { input: { prompt, mentions }, cursor };
}

export function setPrompt(current: CanvasDocument, targetId: string, input: Prompt) {
  const target = current.nodes.find(node => node.id === targetId);
  if (!target) return current;
  const previous = new Set(promptOf(target).mentions.map(item => item.sourceId));
  const ids = new Set(input.mentions.map(item => item.sourceId));
  const edges = current.edges.filter(edge => edge.target !== targetId || !previous.has(edge.source) || ids.has(edge.source));
  for (const edge of edges) if (edge.target === targetId) ids.delete(edge.source);
  for (const source of ids) {
    const node = current.nodes.find(item => item.id === source);
    if (!node || !available(node, target)) return current;
    edges.push({ id: crypto.randomUUID(), source, target: targetId, sourceHandle: kind(node)?.output, targetHandle: "in" });
  }
  // 仅有普通文字时不凭已有手工连线补造绑定。未绑定的输入由模型预览提示处理。
  const change = promptChange(target, input);
  const nodes = current.nodes.map(node => node === target ? { ...node, data: { ...node.data, ...change } } : node);
  return { ...current, nodes, edges };
}

// 同一镜头重复提及共用一份副本和一条线。使用新名称重算区间，再由 setPrompt 同步边。
export function replaceSubject(current: CanvasDocument, targetId: string, sourceId: string, nextId: string) {
  const target = current.nodes.find(item => item.id === targetId);
  const source = current.nodes.find(item => item.id === sourceId);
  const next = current.nodes.find(item => item.id === nextId);
  if (!target || !source || !completeSubject(source) || !next || next === source || !available(next, target)) return current;
  const subject = completeSubject(next);
  const input = promptOf(target);
  if (!subject || !input.mentions.some(item => item.sourceId === sourceId)) return current;
  const speakers = target.data?.speakers;
  const speaking = Array.isArray(speakers) && speakers.includes(sourceId);
  if (speaking && !subject.voice) return current;

  const renamed = mapMentions(input, (item, text) => item.sourceId === sourceId ? "@" + label(next) : text);
  const updated = setPrompt(current, targetId, {
    prompt: renamed.prompt,
    mentions: renamed.mentions.map(item => item.sourceId === sourceId ? { ...item, sourceId: nextId } : item),
  });
  if (!speaking) return updated;
  const ids = [...new Set(speakers.map(id => id === sourceId ? nextId : id))];
  return { ...updated, nodes: updated.nodes.map(item => item.id === targetId
    ? { ...item, data: { ...item.data, speakers: ids } } : item) };
}

export function connectReference(current: CanvasDocument, sourceId: string, targetId: string) {
  const source = current.nodes.find(node => node.id === sourceId);
  const target = current.nodes.find(node => node.id === targetId);
  if (!source || !target || !available(source, target)) return current;
  const input = promptOf(target);
  if (input.mentions.some(item => item.sourceId === sourceId)) return current;
  const end = input.prompt.length;
  return setPrompt(current, targetId, splicePrompt(input, end, end, "@" + label(source), sourceId).input);
}

export function disconnect(current: CanvasDocument, edgeId: string) {
  const edge = current.edges.find(item => item.id === edgeId);
  if (!edge) return current;
  const { source, target } = edge;
  const node = current.nodes.find(item => item.id === target);
  if (node?.type === "videoEditorNode") return removeEditorSourceClips(current, target, source);
  if (node?.type !== "subjectNode") return rewriteReferences(current, source, undefined, target);
  const next = removeSubjectInput(current, source, target);
  const updated = next.nodes.find(item => item.id === target);
  return updated && completeSubject(updated) ? next : rewriteReferences(next, target);
}
