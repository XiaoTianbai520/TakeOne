import { clips } from "./media";
import { scene } from "./navigation";
import { validateTextRange } from "@/lib/canvasText";
import { nextAssetName, newContentNode } from "@/canvas/nodeTypes";
const bodyText =
  "# 潮汐来信\n\n第一集 · 海边车站\n\n## 01 外景 / 灯塔 / 黄昏\n\n潮水退去，白色灯塔下长长的影子。远处，最后一班列车的汽笛声顺着海风飘来。\n\n## 02 外景 / 站台 / 日落\n\n夏禾走到黄线外，停下来。\n\n### 近景 · 旧信封\n\n水汽把信封的边角浸成了浅灰色。";
const pic = (id: string, label: string, n: number, x: number, y: number) => ({
  id,
  type: "imageNode",
  position: { x, y },
  data: {
    label,
    outputs: { image: { dataType: "IMAGE", value: { url: "assets/canvas-media/scene" + n + ".jpg", mimeType: "image/jpeg" } } },
  },
});
const sample: Record<string, any>[] = [
  {
    id: "t",
    type: "textNode",
    position: { x: 0, y: 99 },
    data: {
      textPath: "assets/t/content.md",
      label: "第 1 集 · 剧本",
      outputs: {
        text: {
          dataType: "STRING",
          value:
            "潮汐来信\n\n第一集 · 海边车站\n\n01  外景 / 灯塔 / 黄昏\n\n潮水退去，白色灯塔下长长的影子。远处，最后一班列车的汽笛声顺着海风飘来。",
        },
      },
    },
  },
  pic("a", "海岬灯塔", 0, 398, 0),
  pic("b", "夏禾 · 角色参考", 1, 398, 285),
  {
    id: "v",
    type: "videoNode",
    position: { x: 822, y: 48 },
    data: {
      label: "镜头 01 · 站台",
      model: JSON.stringify(["video", "m"]),
      mentions: [
        { sourceId: "a", start: 0, end: 5 },
        { sourceId: "b", start: 8, end: 18 },
      ],
      prompt: "@海岬灯塔 远处@夏禾 · 角色参考 站在海边的月台上，列车缓缓驶入。",
      outputs: { video: { dataType: "VIDEO", value: { url: "clip2.mp4", mimeType: "video/mp4", durationMs: 6000 } } },
    },
  },
  ...[5, 4].map((n, i) => ({
    id: "shot" + n,
    type: "videoNode",
    position: { x: 822, y: 300 + i * 252 },
    data: {
      label: i ? "镜头 03 · 灯塔" : "镜头 02 · 月台",
      outputs: { video: { dataType: "VIDEO", value: { url: "clip" + n + ".mp4", mimeType: "video/mp4", durationMs: 6000 } } },
    },
  })),
  {
    id: "s",
    type: "audioNode",
    position: { x: 398, y: 562 },
    data: {
      label: "潮声与海风",
      outputs: { audio: { dataType: "AUDIO", value: { url: "sea.wav", mimeType: "audio/wav", durationMs: 4000 } } },
    },
  },
];
export const focusKind = scene === "image-inline" ? "image" : scene === "audio-inline" ? "audio" : null;
if (focusKind)
  sample[3] = {
    id: "v",
    type: focusKind + "Node",
    position: { x: 822, y: 48 },
    data: {
      label: focusKind === "image" ? "月台 · 概念图" : "旁白",
      model: JSON.stringify([focusKind, focusKind[0]]),
      prompt: focusKind === "image" ? "海边的车站，逆光。" : "在黄昏的海边等最后一班车。",
    },
  };
const z = Math.min((innerWidth - 185) / 1240, (innerHeight - 204) / 770, 1.25);
const doc = {
  toonflowCanvas: true,
  nodes: scene === "empty" ? [] : sample,
  edges:
    scene === "empty" || focusKind
      ? []
      : [
          ["a", "v"],
          ["b", "v"],
        ].map(([source, target], i) => ({ source, target, id: "edge" + i })),
  viewport: focusKind
    ? { x: innerWidth / 2 - 974 * 0.73, y: 129, zoom: 0.73 }
    : scene === "video-inline" || scene === "generation-retry"
      ? { x: innerWidth / 2 - 1010 * 0.73, y: 125, zoom: 0.73 }
      : { x: (innerWidth - 1202 * z) / 2 + 22, y: (innerHeight - 770 * z) / 2 + 44, zoom: z },
};
// 仅在离线原型中使用，刷新后重置。每个项目各自保留画布，正文按节点读取。
type RecordFile = { id: string; revision: number; doc: any };
export const canvasCounts = [3, 2, 2, 4, 1, 5];
const stores = new Map<number, ReturnType<typeof createStore>>();
function createStore(projectId: number) {
  const canvases = new Map<string, RecordFile>();
  const texts = new Map<string, string>();
  const revisions = new Map<string, number>();
  const textRevision = (p: string) => String(revisions.get(p) ?? (texts.has(p) ? 1 : 0));
  const writeText = (p: string, text: string) => {
    revisions.set(p, Number(textRevision(p)) + 1);
    texts.set(p, text);
  };
  const find = (path: string) => {
    const record = canvases.get(path);
    if (!record) throw Error("样例画布不存在");
    return record;
  };
  function add(path: string, data: any) {
    if (canvases.has(path)) throw Error("画布名称已存在");
    const entry: RecordFile = { id: crypto.randomUUID(), revision: 1, doc: structuredClone(data) };
    canvases.set(path, entry);
    return entry;
  }
  if (projectId <= canvasCounts.length) {
    const entry = add("第一集.json", doc);
    entry.id = "demo";
    for (let i = 2; i <= canvasCounts[projectId - 1]; i++) add("分镜草稿 " + i + ".json", { ...doc, nodes: [], edges: [] });
    texts.set("assets/t/content.md", bodyText);
  }
  const files = {
    projectId,
    list: async () => ({
      entries: [...canvases].map(([path, item]) => ({
        path,
        name: path,
        type: "file",
        kind: "canvas",
        id: item.id,
        revision: String(item.revision),
      })),
    }),
    readText: async (p: string) => texts.get(p) ?? JSON.stringify(find(p).doc),
    readTextSnapshot: async (p: string) => {
      if (texts.has(p)) return { text: texts.get(p)!, fileId: p, revision: textRevision(p) };
      const file = find(p);
      return { text: JSON.stringify(file.doc), revision: String(file.revision), fileId: file.id };
    },
    write: async (p: string, text: string) => {
      writeText(p, text);
    },
    writeJson: async (p: string, d: any) => {
      add(p, d);
    },
    writeJsonSnapshot: async (p: string, d: any) => {
      const file = find(p);
      file.doc = structuredClone(d);
      return String(++file.revision);
    },
    isRevisionConflict: () => false,
    stat: async (p: string) => ({ id: find(p).id, revision: String(find(p).revision) }),
    acquireUrl: (path: string) => ({
      release() {},
      url: Promise.resolve(/^(data:|blob:)/.test(path) ? path : clips[path.split("/").pop()!] ?? ""),
    }),
  };
  return { files, texts, find, add, canvases, textRevision, writeText, pending: new Map<string, string[]>() };
}
export function projectStore(id: number) {
  if (!stores.has(id)) stores.set(id, createStore(id));
  return stores.get(id)!;
}
export const demoFiles = (id: number) => projectStore(id).files;
export function countCanvases(id: number) {
  return stores.get(id)?.canvases.size ?? canvasCounts[id - 1] ?? 1;
}

function copyText(payload: any) {
  const { source, canvas, position, label } = payload;
  const from = projectStore(source.canvas.projectId);
  const file = from.find(source.canvas.path);
  const node = file.doc.nodes.find((n: { id: string }) => n.id === source.nodeId);
  const text = from.texts.get(node?.data.textPath);
  if (text === undefined || source.canvas.fileId !== file.id) throw Error("找不到来源正文。");
  if (source.fileId !== node.data.textPath || source.revision !== from.textRevision(source.fileId))
    throw Error("来源正文已更改，请重新选择。");
  const range = source.range && validateTextRange(text, source.range);
  const selected = range ? text.slice(range.start, range.end) : text;
  const target = projectStore(canvas.projectId);
  const entry = target.find(canvas.path);
  if (entry.id !== canvas.fileId || String(entry.revision) !== canvas.revision) throw Error("目标画布已变化，请重新选择。");
  const created = newContentNode("textNode", position, nextAssetName(entry.doc.nodes, label));
  const path = "assets/" + created.id + "/content.md";
  target.texts.set(path, selected);
  entry.doc.nodes.push({ ...created, data: { ...created.data, textPath: path } });
  return {
    kind: "canvasText", nodeId: created.id, fileId: path, revision: "1",
    canvas: { ...canvas, revision: String(++entry.revision) },
  };
}

export function textRequest(path: string, payload: any) {
  if (path.endsWith("/attachments")) {
    // 只向对话传递模拟附件标识，私人附件不进入项目文件或素材库。
    return { kind: "privateMarkdown", projectId: payload.projectId, attachmentId: crypto.randomUUID(), revision: "1" };
  }
  if (payload.kind === "privateMarkdown") throw Error("离线对话只展示附件标记，未保存私人正文，无法分享。");
  if (path.includes("/share/") || !payload.canvas) throw Error("离线演示仅支持在同一项目内复制画布正文。");
  if (path.endsWith("/copy")) {
    if (payload.source.canvas.projectId !== payload.canvas.projectId) throw Error("请先确认分享范围。");
    return copyText(payload);
  }
  const { projectId, path: canvasPath } = payload.canvas;
  const { texts, find, add, writeText, textRevision } = projectStore(projectId);
  const file = find(canvasPath);
  if (path.endsWith("/import")) {
    const content = new TextDecoder().decode(Uint8Array.from(atob(payload.base64), c => c.charCodeAt(0)));
    const name = nextAssetName(file.doc.nodes, payload.fileName.replace(/\.(md|markdown)$/i, ""));
    const created = newContentNode("textNode", payload.position, name);
    const textPath = "assets/" + created.id + "/content.md";
    const originalPath = "assets/" + created.id + "/original.md";
    texts.set(textPath, content);
    texts.set(originalPath, content);
    file.doc.nodes.push({ ...created, data: { ...created.data, textPath, originalPath, originalName: payload.fileName } });
    return {
      source: { kind: "canvasText", canvas: { ...payload.canvas, revision: String(++file.revision) },
        nodeId: created.id, fileId: textPath, revision: "1" },
      original: { path: originalPath, fileId: originalPath, revision: "1" },
    };
  }
  if (path.endsWith("/duplicate")) {
    const copy = structuredClone(file.doc);
    const ids = new Map<string, string>(copy.nodes.map((n: { id: string }) => [n.id, crypto.randomUUID()]));
    for (const n of copy.nodes) {
      n.id = ids.get(n.id);
      if (n.data?.textPath) {
        const newPath = "assets/" + n.id + "/content.md";
        texts.set(newPath, texts.get(n.data.textPath) ?? "");
        n.data.textPath = newPath;
      }
    }
    for (const edge of copy.edges) {
      edge.source = ids.get(edge.source) ?? edge.source;
      edge.target = ids.get(edge.target) ?? edge.target;
    }
    // 节点名、提示词、正文即使恰好等于旧 ID，也必须原样保留。
    const refs = new Set(["parentId", "sourceId", "sourceNodeId", "nodeId"]);
    const next = add(
      payload.target,
      JSON.parse(
        JSON.stringify(copy, (key, value) => (refs.has(key) && typeof value === "string" ? (ids.get(value) ?? value) : value)),
      ),
    );
    return { projectId, path: payload.target, fileId: next.id, revision: "1" };
  }
  const node = file.doc.nodes.find((n: { id: string }) => n.id === payload.nodeId);
  if (!node) throw Error("当前画布没有该文本节点");
  const p = "assets/" + node.id + "/content.md";
  if ((payload.fileId && payload.fileId !== p) || (payload.revision && payload.revision !== textRevision(p)))
    throw Error("正文已更改，请重新打开。");
  if (path.endsWith("/save")) {
    if (!node.data.textPath) {
      node.data.textPath = p;
      file.revision++;
    }
    writeText(p, payload.text);
  }
  const source = {
    kind: "canvasText",
    nodeId: node.id,
    canvas: { projectId, path: canvasPath, fileId: file.id, revision: String(file.revision) },
    revision: textRevision(p),
    fileId: p,
  };
  return path.endsWith("/save") ? source : { text: texts.get(p) ?? "", source };
}

export function previewPrompt(projectId: number, input: { path: string; fileId: string; nodeId: string }) {
  const file = projectStore(projectId).find(input.path);
  if (file.id !== input.fileId) throw Error("样例画布已变更");
  return file.doc.nodes.find((n: { id: string }) => n.id === input.nodeId)?.data.prompt || "";
}

// 演示媒体包含本地地址和模拟剪辑，不能交给正式画布读写接口。
export async function readDemo(files: ReturnType<typeof createStore>["files"], path: string) {
  const { text, fileId, revision } = await files.readTextSnapshot(path);
  if (text === undefined) throw Error("找不到样例画布。");
  return { document: JSON.parse(text), fileId, revision };
}

export async function writeDemo(files: ReturnType<typeof createStore>["files"], path: string, doc: unknown) {
  return files.writeJsonSnapshot(path, doc);
}
