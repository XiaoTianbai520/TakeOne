import { z } from "zod";
import { isNodeOutput } from "../../../web/src/nodes/nodeCore/values";
import type { CanvasDocument, CanvasEdge, CanvasNode } from "./files";

export const subjectCategories = ["角色", "场景", "服装", "道具", "产品", "风格", "其他"] as const;
const prefix = "assets/canvas-media/";
export type SubjectKind = "image" | "audio" | "video";
const member = (kind: SubjectKind) => z.strictObject({
  sourceId: z.string().min(1).optional(),
  file: z.strictObject({ url: z.string().startsWith(prefix), mimeType: z.string().startsWith(kind + "/") }),
});
const schema = z.strictObject({
  category: z.enum(subjectCategories),
  description: z.string().refine(value => [...value].length <= 1000),
  images: z.array(member("image")).max(4),
  voice: member("audio").optional(),
  video: member("video").optional(),
}).refine(value => (!value.voice || value.images.length > 0) && (!value.video || !value.images.length));

export type Subject = z.infer<typeof schema>;
export type SubjectReference = Subject["images"][number];
export type Members<T> = { images: T[]; voice?: T; video?: T };

export function accepts(subject: Members<unknown>, kind: SubjectKind) {
  if (subject.video) return false;
  if (kind === "video") return !subject.images.length && !subject.voice;
  if (kind === "audio") return !!subject.images.length && !subject.voice;
  return subject.images.length < 4;
}

export function validDuration(kind: SubjectKind, ms?: number | null) {
  return kind === "image" || (ms != null && Number.isInteger(ms) && ms >= 2000 && ms <= (kind === "audio" ? 5000 : 15000));
}

export function mapMembers<A, B>(members: Members<A>, map: (value: A) => B): Members<B> {
  return {
    images: members.images.map(map),
    ...(members.voice ? { voice: map(members.voice) } : {}),
    ...(members.video ? { video: map(members.video) } : {}),
  };
}

export function subjectReferences(subject: Subject) {
  return [...subject.images, ...(subject.voice ? [subject.voice] : []), ...(subject.video ? [subject.video] : [])];
}

export function emptySubject(): Subject {
  return { category: "角色", description: "", images: [] };
}

export function subjectOf(node: CanvasNode) {
  if (node.type !== "subjectNode") return;
  return schema.safeParse(node.data?.subject).data;
}

export function subjectNameError(name: string) {
  if (!name.trim() || [...name.trim()].length > 20 || /\p{Cc}/u.test(name.trim())) return "主体名称须为 1–20 字";
}

export function completeSubject(node: CanvasNode) {
  const subject = subjectOf(node);
  if (!subject || (!subject.images.length && !subject.video) || typeof node.data?.label !== "string" || subjectNameError(node.data.label)) return;
  return subject;
}

export function subjectCopyName(names: Set<string>, name: string) {
  for (let i = 1; ; i++) {
    const suffix = " " + i;
    const next = [...name].slice(0, 20 - suffix.length).join("").trimEnd() + suffix;
    if (!names.has(next)) return next;
  }
}

// 预览使用当前上游文件。生成结果经服务端校验后固定到本画布持有的只读路径。
export function referenceOf(node: CanvasNode) {
  const kind = (["image", "audio", "video"] as const).find(type =>
    node.type === type + "Node" || node.type === type + "GenerationNode");
  if (!kind) return;
  const outputs = node.data?.outputs;
  const result = outputs && typeof outputs === "object" && Reflect.get(outputs, kind);
  if (!isNodeOutput(result) || result.dataType !== kind.toUpperCase()
    || typeof result.value !== "object") return;
  const { url, mimeType, assetId } = result.value;
  const frame = kind === "image" && /^assets\/([0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12})\/frame\.png$/.exec(url);
  const id = frame ? "f-" + frame[1].replaceAll("-", "") : assetId;
  if (!url.startsWith(prefix) && !id) return;
  const ref = { sourceId: node.id, file: { url: id ? prefix + id : url, mimeType } };
  return { kind, ref, preview: result.value, durationMs: result.value.durationMs };
}

export function canAddToSubject(source: CanvasNode, target: CanvasNode) {
  const subject = subjectOf(target);
  const item = referenceOf(source);
  return !!subject && !!item && validDuration(item.kind, item.durationMs) && accepts(subject, item.kind)
    && !subjectReferences(subject).some(ref => ref.sourceId === source.id);
}

export function subjectEdges(target: string, subject: Subject, edges: CanvasEdge[]) {
  return subjectReferences(subject).flatMap(({ sourceId: source, file }) => {
    if (!source) return [];
    return [edges.find(edge => edge.source === source && edge.target === target)
      ?? { id: crypto.randomUUID(), source, target, sourceHandle: file.mimeType.split("/")[0], targetHandle: "in" }];
  });
}

export function applySubject(current: CanvasDocument, id: string, subject: Subject): CanvasDocument {
  return {
    ...current,
    nodes: current.nodes.map(node => {
      if (node.id !== id) return node;
      const data: Record<string, unknown> = { ...node.data, subject };
      if (subject.voice || !subject.images.length) delete data.voicePending;
      return { ...node, data };
    }),
    edges: [...current.edges.filter(edge => edge.target !== id), ...subjectEdges(id, subject, current.edges)],
  };
}

export function connectSubject(current: CanvasDocument, sourceId: string, targetId: string) {
  const source = current.nodes.find(n => n.id === sourceId);
  const target = current.nodes.find(n => n.id === targetId);
  if (!source || !target || !canAddToSubject(source, target)) return current;
  const subject = subjectOf(target)!;
  const { kind, ref } = referenceOf(source)!;
  const input = kind === "image" ? { images: [...subject.images, ref] } : kind === "video" ? { video: ref } : { voice: ref };
  return applySubject(current, targetId, { ...subject, ...input });
}

export function removeSubjectInput(current: CanvasDocument, source: string, target: string) {
  const node = current.nodes.find(n => n.id === target);
  const subject = node && subjectOf(node);
  if (!subject) return current;
  const main = subject.images[0]?.sourceId === source || subject.video?.sourceId === source;
  const next = applySubject(current, target, {
    category: subject.category, description: subject.description,
    images: main ? [] : subject.images.filter(image => image.sourceId !== source),
    ...(!main && subject.voice && subject.voice.sourceId !== source ? { voice: subject.voice } : {}),
  });
  return main ? { ...next, edges: next.edges.filter(edge => edge.source !== target) } : next;
}

// 选择新产物前复核用户看见的原绑定及候选，避免并发编辑、重新生成或断连后覆盖当前主体。
export function updateSubjectReference(current: CanvasDocument, targetId: string, pinned: SubjectReference, candidateUrl: string) {
  if (!pinned.sourceId) return current;
  const target = current.nodes.find(node => node.id === targetId);
  const source = current.nodes.find(node => node.id === pinned.sourceId);
  const subject = target && completeSubject(target);
  const candidate = source && referenceOf(source);
  if (!subject || !candidate || candidate.ref.file.url !== candidateUrl || candidateUrl === pinned.file.url ||
    !validDuration(candidate.kind, candidate.durationMs) || !pinned.file.mimeType.startsWith(candidate.kind + "/")) return current;
  const selected = subjectReferences(subject).find(item => item.sourceId === pinned.sourceId);
  if (selected?.file.url !== pinned.file.url) return current;
  const members = mapMembers(subject, item => item === selected ? candidate.ref : item);
  return applySubject(current, targetId, { ...subject, ...members });
}
