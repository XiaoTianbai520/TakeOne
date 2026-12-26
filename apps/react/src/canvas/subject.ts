import { z } from "zod";
import { isNodeOutput } from "../../../web/src/nodes/nodeCore/values";
import type { CanvasDocument, CanvasEdge, CanvasNode } from "./files";

export const subjectCategories = ["角色", "场景", "服装", "道具", "产品", "风格", "其他"] as const;
const prefix = "assets/canvas-media/";
const schema = z.strictObject({
  category: z.enum(subjectCategories),
  description: z.string().refine(value => [...value].length <= 1000),
  images: z.array(z.strictObject({
    sourceId: z.string().min(1),
    file: z.strictObject({ url: z.string().startsWith(prefix), mimeType: z.string().startsWith("image/") }),
  })).max(4),
});

export type Subject = z.infer<typeof schema>;
export type SubjectImage = Subject["images"][number];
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
  if (!subject?.images.length || typeof node.data?.label !== "string" || subjectNameError(node.data.label)) return;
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
export function imageOf(node: CanvasNode) {
  if (node.type !== "imageNode" && node.type !== "imageGenerationNode") return;
  const outputs = node.data?.outputs;
  const result = outputs && typeof outputs === "object" && Reflect.get(outputs, "image");
  if (!isNodeOutput(result) || result.dataType !== "IMAGE") return;
  const { url, mimeType, assetId } = result.value;
  const frame = /^assets\/([0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12})\/frame\.png$/.exec(url);
  const id = frame ? "f-" + frame[1].replaceAll("-", "") : assetId;
  if (!url.startsWith(prefix) && !id) return;
  const image = { sourceId: node.id, file: { url: id ? prefix + id : url, mimeType } };
  return { image, preview: result.value };
}

export function canAddToSubject(source: CanvasNode, target: CanvasNode) {
  const subject = subjectOf(target);
  return !!subject && subject.images.length < 4 && !subject.images.some(ref => ref.sourceId === source.id) && !!imageOf(source);
}

export function subjectEdges(target: string, subject: Subject, edges: CanvasEdge[]) {
  return subject.images.map(({ sourceId: source }) => edges.find(edge => edge.source === source && edge.target === target)
    ?? { id: crypto.randomUUID(), source, target, sourceHandle: "image", targetHandle: "in" });
}

export function applySubject(current: CanvasDocument, id: string, subject: Subject): CanvasDocument {
  return {
    ...current,
    nodes: current.nodes.map(node => node.id === id ? { ...node, data: { ...node.data, subject } } : node),
    edges: [...current.edges.filter(edge => edge.target !== id), ...subjectEdges(id, subject, current.edges)],
  };
}

export function connectSubject(current: CanvasDocument, sourceId: string, targetId: string) {
  const source = current.nodes.find(n => n.id === sourceId);
  const target = current.nodes.find(n => n.id === targetId);
  if (!source || !target || !canAddToSubject(source, target)) return current;
  const subject = subjectOf(target)!;
  return applySubject(current, targetId, { ...subject, images: [...subject.images, imageOf(source)!.image] });
}

export function removeSubjectInput(current: CanvasDocument, source: string, target: string) {
  const node = current.nodes.find(n => n.id === target);
  const subject = node && subjectOf(node);
  if (!subject) return current;
  const main = subject.images[0]?.sourceId === source;
  const next = applySubject(current, target, {
    ...subject, images: main ? [] : subject.images.filter(image => image.sourceId !== source),
  });
  return main ? { ...next, edges: next.edges.filter(edge => edge.source !== target) } : next;
}
