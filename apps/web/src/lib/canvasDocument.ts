import { Sha256 } from "@aws-crypto/sha256-browser";
import axios from "axios";

type Point = { x: number; y: number };
export type CanvasNode = { id: string; type?: string; parentNode?: string; position: Point; data?: Record<string, unknown> };
export type CanvasEdge = { id: string; source: string; target: string; sourceHandle?: string | null; targetHandle?: string | null; interactionWidth?: number };
export type CanvasDocument = { toonflowCanvas: true; nodes: CanvasNode[]; edges: CanvasEdge[]; viewport: Point & { zoom: number } };

type Reader = {
  readTextSnapshot(path: string, options?: { signal?: AbortSignal }): Promise<{ text: string; revision: string; fileId?: string }>;
  stat?(path: string, signal?: AbortSignal): Promise<{ id: string; revision: string }>;
  read(path: string, signal?: AbortSignal, expected?: { id: string; revision: string }): Promise<ArrayBuffer>;
};
type Writer = { writeJsonSnapshot(path: string, data: unknown, revision: string, fileId?: string): Promise<string> };

function isPoint(point: Point) {
  return point && Number.isFinite(point.x) && Number.isFinite(point.y);
}

function validateCanvas(document: CanvasDocument, path: string) {
  if (document?.toonflowCanvas !== true || !Array.isArray(document.nodes) || !Array.isArray(document.edges)
    || !isPoint(document.viewport) || !Number.isFinite(document.viewport.zoom) || document.viewport.zoom <= 0
    || "zoom" in document || "position" in document || "__toonflowCanvas__" in document) {
    throw new Error("画布文件格式无效：" + path);
  }
  const ids = new Set<string>();
  for (const node of document.nodes) {
    if (typeof node?.id !== "string" || !node.id || /[\\/\0]/.test(node.id) || [".", ".."].includes(node.id)
      || ids.has(node.id) || !isPoint(node.position)
      || (node.data !== undefined && (!node.data || typeof node.data !== "object" || Array.isArray(node.data)))) {
      throw new Error("画布节点无效：" + path);
    }
    ids.add(node.id);
  }
  const edges = new Set<string>();
  for (const edge of document.edges) {
    if (typeof edge?.id !== "string" || !edge.id || edges.has(edge.id) || !ids.has(edge.source) || !ids.has(edge.target)) {
      throw new Error("画布连线无效：" + path);
    }
    edges.add(edge.id);
  }
}

async function readCanvasSnapshot(files: Reader, path: string, signal?: AbortSignal) {
  try {
    return await files.readTextSnapshot(path, { signal });
  } catch (error) {
    if (!axios.isAxiosError(error) || error.response?.status !== 413) throw error;
  }
  // 大画布可能超过文本快照上限，用同一次读取的原始字节计算版本并解码。
  const identity = await files.stat?.(path, signal);
  const bytes = new Uint8Array(await files.read(path, signal, identity));
  const hash = new Sha256();
  hash.update(bytes);
  const digest = await hash.digest();
  signal?.throwIfAborted();
  const revision = Array.from(digest, byte => byte.toString(16).padStart(2, "0")).join("");
  const encoding = bytes[0] === 0xff && bytes[1] === 0xfe ? "utf-16le" : bytes[0] === 0xfe && bytes[1] === 0xff ? "utf-16be" : "utf-8";
  return { text: new TextDecoder(encoding, { fatal: true }).decode(bytes), revision, fileId: identity?.id };
}

export async function readCanvasDocument(files: Reader, path: string, signal?: AbortSignal) {
  const snapshot = await readCanvasSnapshot(files, path, signal);
  signal?.throwIfAborted();
  const document: CanvasDocument = JSON.parse(snapshot.text);
  validateCanvas(document, path);
  return { document, revision: snapshot.revision, ...(snapshot.fileId ? { fileId: snapshot.fileId } : {}) };
}

export async function writeCanvasDocument(files: Writer, path: string, document: CanvasDocument, revision: string, fileId?: string) {
  if (!revision?.trim()) throw new Error("画布版本尚未载入，请重新打开画布");
  validateCanvas(document, path);
  return files.writeJsonSnapshot(path, document, revision, fileId);
}
