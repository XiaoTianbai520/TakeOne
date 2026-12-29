import { z } from "zod";
import axios from "axios";

type Point = { x: number; y: number };
export type CanvasNode = { id: string; type?: string; parentNode?: string; position: Point; width?: number; height?: number; data?: Record<string, unknown> };
export type CanvasEdge = { id: string; source: string; target: string; sourceHandle?: string | null; targetHandle?: string | null; interactionWidth?: number };
export type CanvasDocument = { toonflowCanvas: true; nodes: CanvasNode[]; edges: CanvasEdge[]; viewport: Point & { zoom: number } };

type Reader = {
  readTextSnapshot(path: string, options?: { signal?: AbortSignal }): Promise<{ text: string; revision: string; fileId?: string }>;
  stat?(path: string, signal?: AbortSignal): Promise<{ id: string; revision: string }>;
  read(path: string, signal?: AbortSignal, expected?: { id: string; revision: string }): Promise<ArrayBuffer>;
};
type Writer = { writeJsonSnapshot(path: string, data: unknown, revision: string, fileId?: string): Promise<string> };

const name = z.string().trim().min(1);
const point = { x: z.number(), y: z.number() };
const positive = z.int().positive();
const result = z.strictObject({
  resultId: name, version: positive, url: z.string().regex(/^assets\/canvas-media\/[^/\\]+$/),
  mimeType: name, durationMs: positive.optional(),
});
const output = z.strictObject({ dataType: z.enum(["IMAGE", "VIDEO", "AUDIO"]), value: result });
const parameters = z.partialRecord(z.enum([
  "size", "ratio", "resolution", "duration", "generateAudio", "voice", "speed", "volume", "pitch",
  "language", "format", "sampleRate", "referenceAudioTranscript", "negativePrompt", "seed", "steps", "other",
]), z.unknown());
const nodeData = z.strictObject({
  label: name, prompt: z.string(), parameters,
  mentions: z.array(z.strictObject({ sourceId: name, start: z.int().nonnegative(), end: positive })),
  providerId: name.optional(), modelId: name.optional(),
  textPath: name.optional(), originalPath: name.optional(), originalName: name.optional(),
  outputs: z.record(z.string(), output).optional(),
  generation: z.strictObject({ owner: positive, key: name }).optional(),
  origin: z.literal("composed").optional(), exportJobId: name.optional(),
});
const schema = z.strictObject({
  toonflowCanvas: z.literal(true),
  viewport: z.strictObject({ ...point, zoom: z.number().positive() }),
  nodes: z.array(z.strictObject({
    id: name, type: z.enum(["textNode", "imageNode", "videoNode", "audioNode"]),
    position: z.strictObject(point), width: z.number().positive(), height: z.number().positive(), data: nodeData,
  })),
  edges: z.array(z.strictObject({ id: name, source: name, target: name })),
});

function splitsPair(text: string, offset: number) {
  return /[\uD800-\uDBFF]/.test(text.charAt(offset - 1)) && /[\uDC00-\uDFFF]/.test(text.charAt(offset));
}

function validateCanvas(document: CanvasDocument, path: string) {
  const parsed = schema.safeParse(document);
  if (!parsed.success) throw new Error("画布格式无效或包含停用字段：" + path + " · " + parsed.error.issues[0].path.join("."));
  const references = new Map<string, Set<string>>();
  for (const { id, type, data } of parsed.data.nodes) {
    const { prompt, outputs, mentions, modelId, providerId } = data;
    if (/[\\/\0]/.test(id) || [".", ".."].includes(id) || references.has(id) || !!modelId !== !!providerId
      || data.textPath && (type !== "textNode" || data.textPath !== "assets/" + id + "/content.md")
      || (data.origin || data.exportJobId) && type !== "videoNode" || data.exportJobId && !data.origin) throw new Error("画布节点无效：" + id);
    if (outputs) {
      const media = type.slice(0, -4);
      const item = outputs[media];
      if (!item || Object.keys(outputs).length !== 1 || item.dataType !== media.toUpperCase()
        || !item.value.mimeType.startsWith(media + "/") || (media !== "image" && !item.value.durationMs)) {
        throw new Error("画布作品无效：" + id);
      }
    }
    const sources = new Set<string>();
    let offset = 0;
    for (const { sourceId, start, end } of mentions) {
      if (sourceId === id || start < offset || end <= start + 1 || end > prompt.length || prompt[start] !== "@"
        || splitsPair(prompt, end)) throw new Error("画布提及无效：" + id);
      sources.add(sourceId);
      offset = end;
    }
    references.set(id, sources);
  }
  const edges = new Set<string>();
  for (const { id, source, target } of document.edges) {
    if (edges.has(id) || !references.has(source) || !references.get(target)?.delete(source)) {
      throw new Error("画布连线无效：" + id);
    }
    edges.add(id);
  }
  for (const sources of references.values()) if (sources.size) throw new Error("画布提及缺少连线：" + path);
}

function requireIdentity(revision: string, fileId?: string): asserts fileId is string {
  if (!/^\d+$/.test(revision)) throw new Error("画布版本尚未载入，请重新打开画布");
  if (!fileId?.trim()) throw new Error("画布身份已失效，请重新打开");
}

async function readCanvasSnapshot(files: Reader, path: string, signal?: AbortSignal) {
  try {
    return await files.readTextSnapshot(path, { signal });
  } catch (error) {
    if (!axios.isAxiosError(error) || error.response?.status !== 413) throw error;
  }
  // 大画布改用同一版本的原始字节，条件写仍沿用服务端的十进制版本。
  const identity = await files.stat?.(path, signal);
  if (!identity) throw new Error("画布身份已失效，请重新打开");
  const bytes = await files.read(path, signal, identity);
  signal?.throwIfAborted();
  return { text: new TextDecoder("utf-8", { fatal: true }).decode(bytes), revision: identity.revision, fileId: identity.id };
}

export async function readCanvasDocument(files: Reader, path: string, signal?: AbortSignal) {
  const snapshot = await readCanvasSnapshot(files, path, signal);
  signal?.throwIfAborted();
  requireIdentity(snapshot.revision, snapshot.fileId);
  const document: CanvasDocument = JSON.parse(snapshot.text);
  validateCanvas(document, path);
  return { document, revision: snapshot.revision, fileId: snapshot.fileId };
}

export async function writeCanvasDocument(files: Writer, path: string, document: CanvasDocument, revision: string, fileId?: string) {
  requireIdentity(revision, fileId);
  validateCanvas(document, path);
  return files.writeJsonSnapshot(path, document, revision, fileId);
}
