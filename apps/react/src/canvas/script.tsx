import axios from "axios";
import { lazy, Suspense } from "react";
import { isNodeOutput } from "../../../web/src/nodes/nodeCore/values";
import { useCanvas, useEditor, type CanvasEditor } from "./editor";
import { readCanvasDocument, type CanvasNode } from "./files";
import { label } from "./node";

const MarkdownDialog = lazy(() => import("../markdown/dialog").then(module => ({default: module.MarkdownDialog})));

function inlineText(node: CanvasNode) {
  const { textSnapshot, outputs } = node.data ?? {};
  if (typeof textSnapshot === "string") return textSnapshot;
  const output = outputs && typeof outputs === "object" ? Reflect.get(outputs, "text") : undefined;
  if (isNodeOutput(output) && output.dataType === "STRING") return output.value;
  if (textSnapshot !== undefined || output !== undefined) throw new Error("文本节点正文无效");
  return "";
}

async function openBody(editor: CanvasEditor, id: string, path: string, signal: AbortSignal) {
  const { files, store } = editor;
  if (!await editor.flush()) throw new Error(store.getState().error);
  const { document, fileId } = await readCanvasDocument(files, editor.path, signal);
  if (editor.fileId !== fileId) throw new Error("画布文件已被替换");
  const expectedFileId = store.getState().scriptFileId;
  const node = document.nodes.find(item => item.id === id);
  if (node?.type !== "textNode") throw new Error("文本节点已不存在，请重新打开画布");
  const local = store.getState().document.nodes.find(item => item.id === id);
  if (local?.type !== "textNode" || local.data?.textPath !== node.data?.textPath) {
    throw new Error("节点正文引用已变化，请重新打开画布");
  }
  if (node.data?.textPath !== undefined) {
    if (node.data.textPath !== path) throw new Error("文本文件路径无效");
    return files.readTextSnapshot(path, {signal, expectedFileId});
  }

  if (expectedFileId) throw new Error("交付正文引用已移除");
  // 仅无引用的节点需要首次创建正文。已有引用即使读取失败也不能创建空文件代替。
  const text = inlineText(node);
  try {
    await files.write(path, text, true, signal);
  } catch (error) {
    if (!axios.isAxiosError(error) || error.response?.status !== 409 || error.response.data?.data?.code !== "EEXIST") throw error;
  }
  const snapshot = await files.readTextSnapshot(path, {signal});
  if (snapshot.text !== text) throw new Error("正文版本冲突，请重新打开画布");
  signal.throwIfAborted();
  editor.edit(current => ({ ...current, nodes: current.nodes.map(item => {
    if (item.id !== id) return item;
    const { textSnapshot, outputs, ...data } = item.data ?? {};
    const remaining = outputs && typeof outputs === "object" ? Object.fromEntries(Object.entries(outputs).filter(([key]) => key !== "text")) : {};
    return { ...item, data: { ...data, textPath: path, outputs: remaining } };
  }) }));
  if (!await editor.flush()) throw new Error(store.getState().error);
  return snapshot;
}

export function ScriptDialog() {
  const editor = useEditor();
  const id = useCanvas(state => state.scriptId);
  const node = useCanvas(state => state.document.nodes.find(item => item.id === id));
  if (!id) return null;
  const path = "assets/" + id + "/content.md";
  return <Suspense fallback={<p role="status">正在打开剧本…</p>}>
    <MarkdownDialog files={editor.files} path={path} title={node ? label(node) : "剧本"} ariaLabel="编辑剧本"
      load={signal => openBody(editor, id, path, signal)}
      onClose={() => editor.store.setState({ scriptId: undefined, scriptFileId: undefined })} />
  </Suspense>;
}
