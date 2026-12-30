import { z } from "zod";
import { saveCanvasText } from "@/lib/canvasText";
import { changeNodes } from "./nodeCommands";
import type { AgentCanvasToolCall, NodeToolInfo } from "@/lib/agentTypes";
import { canvasSchemas } from "@/pages/workspace/panels/canvas/canvasSchemas";
import { createCanvasQueries, isCanvasRead } from "@/pages/workspace/panels/canvas/canvasQueries";
import type { CanvasEditor } from "../canvas/editor";
import type { CanvasDocument, CanvasNode } from "../canvas/files";
import { label, nodeLabels, newContentNode } from "../canvas/nodeTypes";
import { nextAssetName } from "../canvas/assetActions";
import { validateConnection } from "../canvas/connections";
import { connectReference } from "../canvas/mentions";
import { previewKey } from "../markdown/draft";
import { queryClient } from "../session";

const fresh = z.strictObject({ text: z.string() });
const update = fresh.extend({ fileId: z.string().min(1), revision: z.string().regex(/^[1-9]\d*$/) });
const queries = new WeakMap<CanvasEditor, ReturnType<typeof createCanvasQueries>>();

function applyConnectEdges(doc: CanvasDocument, requests: z.infer<typeof canvasSchemas.connectEdges>["edges"]) {
  let current = doc;
  for (const item of requests) {
    const check = validateConnection(current, item);
    if (!check.valid) throw new Error(check.reason);
    current = connectReference(current, item.source, item.target);
  }
  return current;
}

function reader(editor: CanvasEditor) {
  const cached = queries.get(editor);
  if (cached) return cached;
  const state = editor.store.getState;
  const nodes = () => state().document.nodes.map(node => ({
    ...node, selected: !!state().selected?.has(node.id), data: node.data ?? {},
  }));
  const read = createCanvasQueries({
    nodes, edges: () => state().document.edges, findNode: id => nodes().find(node => node.id === id),
    viewport: () => state().document.viewport, selectedCount: () => state().selected?.size ?? 0,
    nodeRevision: editor.revision, edgeRevision: editor.revision,
    // 普通流只绑定发送时的画布，不枚举项目内其他画布。
    canvases: async () => [{ id: editor.path, name: editor.path.slice(0, -5) }],
    nodeTypes: () => (Object.entries(nodeLabels) as Array<[string, string]>).map(([type, title]) => ({ type, label: title })),
    nodeTools: () => ({
      version: 1,
      *list(ids, names): IterableIterator<NodeToolInfo> {
        if (names && !names.includes("node:setText")) return;
        for (const node of nodes()) {
          if (node.type !== "textNode" || !ids.includes(node.id)) continue;
          const path = node.data.textPath;
          yield {
            nodeId: node.id, nodeLabel: label(node), name: "node:setText",
            description: path ? "先用 read 读取正文并传回 fileId 和 revision，再修改完整正文" : "写入完整剧本正文",
            parameters: z.toJSONSchema(path ? update : fresh, { target: "draft-07" }),
          };
        }
      },
    }),
  });
  queries.set(editor, read);
  return read;
}

async function saved(editor: CanvasEditor) {
  if (!await editor.flush()) throw new Error("画布未保存，请先处理冲突");
}

export async function scriptCall(editor: CanvasEditor, call: AgentCanvasToolCall, signal: AbortSignal) {
  const { store, files, fileId: canvasFileId, path: canvasPath } = editor;
  await saved(editor);
  signal.throwIfAborted();
  if (!canvasFileId) throw new Error("未能确认画布文件身份，请重新打开");
  const file = await files.stat(canvasPath, signal);
  if (file.id !== canvasFileId || file.revision !== editor.revision()) {
    throw new Error("画布文件或版本已更改，请重新打开");
  }
  signal.throwIfAborted();
  if (isCanvasRead(call.name)) return reader(editor)(call, canvasPath, signal);
  if (call.name === "addNode") {
    const args = canvasSchemas.addNode.parse(call.args);
    const title = nextAssetName(store.getState().document.nodes, args.label ?? nodeLabels[args.type]);
    const node: CanvasNode = newContentNode(args.type, args.position, title);
    if (args.data) node.data = { ...node.data, ...args.data };
    editor.edit(doc => ({ ...doc, nodes: [...doc.nodes, node] }), true);
    await saved(editor);
    return { node: { id: node.id, type: node.type, label: title, position: node.position } };
  }
  if (call.name === "connectEdges") {
    const args = canvasSchemas.connectEdges.parse(call.args);
    const next = applyConnectEdges(store.getState().document, args.edges);
    editor.edit(() => next, true);
    await saved(editor);
    return { ok: true, edgeCount: next.edges.length, revision: editor.revision() };
  }
  if (call.name !== "nodeTools") {
    await changeNodes(editor, call);
    await saved(editor);
    return { ok: true, revision: editor.revision() };
  }
  if (call.args.name !== "node:setText") throw new Error("仅支持文本节点的剧本写入");
  const { nodeId, args } = canvasSchemas.nodeTools.parse(call.args);
  const node = store.getState().document.nodes.find(item => item.id === nodeId);
  if (node?.type !== "textNode") throw new Error("未找到目标文本节点");
  if (store.getState().scriptId === nodeId) throw new Error("正在手动编辑，请稍后重新读取正文");
  const path = "assets/" + nodeId + "/content.md";
  let fileId: string, revision: string;
  if (node.data?.textPath === undefined) {
    if (node.data?.textSnapshot !== undefined || (node.data?.outputs && Object.hasOwn(node.data.outputs, "text"))) {
      throw new Error("请先从画布打开并核对已有正文");
    }
    const { text } = fresh.parse(args);
    const savedRef = await editor.createScript(nodeId, text, signal);
    fileId = savedRef.fileId;
    revision = savedRef.revision;
  } else {
    if (node.data.textPath !== path) throw new Error("节点正文引用无效");
    const input = update.parse(args);
    const savedRef = await saveCanvasText(
      {
        canvas: editor.identity(),
        nodeId,
        fileId: input.fileId,
        revision: input.revision,
        text: input.text,
      },
      signal,
    );
    signal.throwIfAborted();
    if (store.getState().scriptId === nodeId || !store.getState().document.nodes.some(item => item.id === nodeId)) {
      throw new Error("节点已变化，请重新核对正文");
    }
    fileId = savedRef.fileId;
    revision = savedRef.revision;
  }
  void queryClient.invalidateQueries({ queryKey: previewKey(files, path) });
  return { delivery: { type: "script", projectId: files.projectId, canvasPath, canvasFileId, nodeId, label: label(node), fileId, revision, path } };
}
