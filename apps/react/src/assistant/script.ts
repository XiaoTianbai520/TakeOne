import { z } from "zod";
import type { AgentCanvasToolCall, NodeToolInfo } from "../../../web/src/lib/agentTypes";
import { canvasSchemas } from "../../../web/src/pages/workspace/panels/canvas/canvasSchemas";
import { createCanvasQueries, isCanvasRead } from "../../../web/src/pages/workspace/panels/canvas/canvasQueries";
import type { CanvasEditor } from "../canvas/editor";
import { label } from "../canvas/node";
import { nextAssetName } from "../canvas/assetActions";
import { previewKey } from "../markdown/draft";
import { queryClient } from "../session";

const fresh = z.strictObject({ text: z.string() });
const update = fresh.extend({ fileId: z.string().min(1), revision: z.string().regex(/^[1-9]\d*$/) });
const queries = new WeakMap<CanvasEditor, ReturnType<typeof createCanvasQueries>>();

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
    nodeTypes: () => [{ type: "textNode", label: "文本" }],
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
            parameters: z.toJSONSchema(path ? update : fresh, {target:"draft-07"}),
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
  if (file.id !== canvasFileId || (file.revision !== editor.revision() && file.sha256 !== editor.revision())) {
    throw new Error("画布文件或版本已更改，请重新打开");
  }
  signal.throwIfAborted();
  if (isCanvasRead(call.name)) return reader(editor)(call, canvasPath, signal);
  if (call.name === "addNode") {
    const args = canvasSchemas.addNode.parse(call.args);
    if (args.type !== "textNode") throw new Error("请使用对应的媒体工具");
    const title = nextAssetName(store.getState().document.nodes, args.label ?? "文本");
    const node = { id: crypto.randomUUID(), type: args.type, position: args.position, data: { label: title } };
    editor.edit(doc => ({ ...doc, nodes: [...doc.nodes, node] }), true);
    await saved(editor);
    return { node: { id: node.id, type: node.type, label: title, position: node.position } };
  }
  if (call.name !== "nodeTools" || call.args.name !== "node:setText") throw new Error("暂不支持此画布操作");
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
    const created = await files.createText(path, text, signal);
    fileId = created.id;
    revision = created.revision;
    editor.edit(doc => {
      if (!doc.nodes.includes(node)) throw new Error("文本节点已变化，请重新读取");
      return { ...doc, nodes: doc.nodes.map(item => item === node ? { ...node, data: { ...node.data, textPath: path } } : item) };
    });
    await saved(editor);
  } else {
    if (node.data.textPath !== path) throw new Error("节点正文引用无效");
    const input = update.parse(args);
    const snapshot = await files.readTextSnapshot(path, {signal, expectedFileId: input.fileId, expectedRevision: input.revision});
    signal.throwIfAborted();
    if (store.getState().scriptId === nodeId || !store.getState().document.nodes.includes(node)) throw new Error("节点已变化，请重新核对正文");
    fileId = input.fileId;
    revision = await files.writeTextSnapshot(path, input.text, snapshot);
  }
  void queryClient.invalidateQueries({queryKey: previewKey(files, path)});
  return { delivery: { type: "script", projectId: files.projectId, canvasPath, canvasFileId, nodeId, label: label(node), fileId, revision, path } };
}
