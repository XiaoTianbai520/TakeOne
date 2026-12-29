import { lazy, Suspense } from "react";
import { readCanvasText, type CanvasTextRef } from "@/lib/canvasText";
import { isNodeOutput } from "@/nodes/nodeCore/values";
import { useCanvas, useEditor, type CanvasEditor } from "./editor";
import { readCanvasDocument, type CanvasNode } from "./files";
import { label } from "./node";

const MarkdownDialog = lazy(() => import("../markdown/dialog").then(module => ({ default: module.MarkdownDialog })));

function inlineText(node: CanvasNode) {
  const { textSnapshot, outputs } = node.data ?? {};
  if (typeof textSnapshot === "string") return textSnapshot;
  const output = outputs && typeof outputs === "object" ? Reflect.get(outputs, "text") : undefined;
  if (isNodeOutput(output) && output.dataType === "STRING") return output.value;
  if (textSnapshot !== undefined || output !== undefined) throw new Error("文本节点正文无效");
  return "";
}

async function openBody(editor: CanvasEditor, id: string, path: string, signal: AbortSignal): Promise<{ source: CanvasTextRef; text: string }> {
  const { files, store } = editor;
  if (!await editor.flush()) throw new Error(store.getState().error);
  const { document, fileId } = await readCanvasDocument(files, editor.path, signal);
  if (!fileId || editor.fileId !== fileId) throw new Error("画布文件已被替换，无法按同名内容替代");
  const expectedFileId = store.getState().scriptFileId;
  const node = document.nodes.find(item => item.id === id);
  if (node?.type !== "textNode") throw new Error("找不到原文本节点，可能已被删除，无法按同名内容替代");
  const local = store.getState().document.nodes.find(item => item.id === id);
  if (local?.type !== "textNode" || local.data?.textPath !== node.data?.textPath) {
    throw new Error("节点正文引用已变化，请重新打开画布");
  }
  if (node.data?.textPath !== undefined) {
    if (node.data.textPath !== path) throw new Error("文本文件路径无效");
    const result = await readCanvasText<CanvasTextRef>(
      {
        kind: "canvasText",
        canvas: { projectId: files.projectId, path: editor.path, fileId },
        nodeId: id,
        ...(expectedFileId ? { fileId: expectedFileId } : {}),
      },
      signal,
    );
    return { source: result.source, text: result.text };
  }

  if (expectedFileId) throw new Error("原文本节点的正文引用已移除，无法按同名内容替代");
  // 仅无引用的节点需要首次挂接正文。已有引用即使读取失败也不能创建空文件代替。
  const text = inlineText(node);
  const created = await editor.createScript(id, text, signal);
  return { source: created, text };
}

export function ScriptDialog() {
  const editor = useEditor();
  const id = useCanvas(state => state.scriptId);
  const node = useCanvas(state => state.document.nodes.find(item => item.id === id));
  if (!id) return null;
  const path = "assets/" + id + "/content.md";
  return (
    <Suspense fallback={<p role="status">正在打开正文…</p>}>
      <MarkdownDialog
        files={editor.files}
        path={path}
        title={node ? label(node) : "正文"}
        ariaLabel="编辑正文"
        onDraft={textDraft => editor.store.setState({ textDraft })}
        loadSource={signal => openBody(editor, id, path, signal)}
        onClose={writingSelection => {
          const state = editor.store.getState();
          if (state.scriptId !== id) return;
          if (writingSelection) state.view?.select([id]);
          editor.store.setState({ scriptId: undefined, scriptFileId: undefined, writingSelection });
        }}
      />
    </Suspense>
  );
}
