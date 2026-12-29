import { Button } from "@heroui/react";
import { useRef } from "react";
import { Handle, Position, useReactFlow, type Node, type NodeProps } from "@xyflow/react";
import { NotebookPen } from "lucide-react";
import { useQuery } from "@tanstack/react-query";
import { previewKey } from "@/markdown/draft";
import { stripMarkdownPreview } from "../markdown/outline";
import { useEditor, useCanvas } from "./editor";
import type { CanvasNode } from "./files";
import { AssetActions } from "./assetActions";
import { kind, label, nodeLabels } from "./nodeTypes";
import { PromptToolbar } from "./promptToolbar";
import { getNodeOutputMedia, waitingInputs } from "./connections";
import { Artwork, MediaChoice, WorkActions, useNodeUrl } from "./nodeMedia";
import { MediaUpload } from "./mediaUpload";
import { Composer } from "./composer";
import "./nodes.css";

export { kind, kinds, label, nodeLabels } from "./nodeTypes";
export type FlowNode = Node<{ node: CanvasNode }>;

function TextBody({ node, single }: { node: CanvasNode; single: boolean }) {
  const editor = useEditor();
  const path = String(node.data?.textPath ?? "");
  const preview = useQuery({
    queryKey: previewKey(editor.files, path),
    queryFn: ({ signal }) => editor.files.readText(path, 4096, signal),
    enabled: !!path,
  });
  const text = stripMarkdownPreview(preview.data ?? "");
  return <div className="nc-body" onDoubleClick={() => editor.openScript(node.id)}>
    <p className={single ? "nodrag" : ""}>
      {preview.isError ? "正文读取失败" : path && preview.isPending ? "加载中…" : text || "双击编辑正文，或使用 AI 写作"}
    </p>
    <Button variant="ghost" className="nodrag" aria-label="编辑正文" onClick={() => editor.openScript(node.id)}>
      <NotebookPen size={15} />
    </Button>
  </div>;
}

function Resize({ node }: { node: CanvasNode }) {
  const editor = useEditor();
  const flow = useReactFlow();
  const drag = useRef<{ x: number; width: number; gesture: symbol }>(undefined);
  function resize(width: number, gesture: symbol | true) {
    const next = Math.max(240, Math.min(780, width));
    editor.edit(doc => ({ ...doc, nodes: doc.nodes.map(n => {
      if (n.id !== node.id || next === n.width) return n;
      const size = flow.getInternalNode(n.id)?.measured;
      const scale = getNodeOutputMedia(n) && n.type !== "audioNode" ? next / (size?.width ?? n.width!) : 1;
      return { ...n, width: next, height: (size?.height ?? n.height!) * scale };
    }) }), gesture);
  }
  return <Button variant="ghost" className="nc-resize nodrag" aria-label="调整节点大小"
    onKeyDown={event => {
      if (event.key !== "ArrowRight" && event.key !== "ArrowLeft") return;
      event.preventDefault();
      event.stopPropagation();
      resize(node.width! + (event.key === "ArrowRight" ? 16 : -16), true);
    }}
    onPointerDown={event => {
      event.currentTarget.setPointerCapture(event.pointerId);
      drag.current = { width: node.width!, x: event.clientX, gesture: Symbol() };
    }}
    onPointerMove={event => {
      const start = drag.current;
      if (start) resize(start.width + (event.clientX - start.x) / flow.getZoom(), start.gesture);
    }}
    onLostPointerCapture={() => { drag.current = undefined; }} />;
}

export function NodeCard({ data: { node }, selected }: NodeProps<FlowNode>) {
  const editor = useEditor();
  const single = useCanvas(s => s.selected?.size === 1 && s.selected.has(node.id));
  const waiting = useCanvas(s => waitingInputs(s.document, node.id).waiting);
  const { icon: Icon, output } = kind(node)!;
  const title = label(node);
  const file = getNodeOutputMedia(node);
  const url = useNodeUrl(file);
  const status = node.data?.generation ? "生成中…" : waiting ? "等待输入" : "";
  return <article className={"ws-node nc nc-card kind-" + output} data-selected={selected || undefined}
    style={{ width: node.width }}>
    <header className="group flex gap-1.5">
      <Icon />
      <h3 className="truncate" title={title}>{title}</h3>
      <AssetActions node={node} />
    </header>
    {output === "text" ? <TextBody node={node} single={single} /> : file ?
      <div className="nc-media" onClick={e => {
        if (!single && !e.ctrlKey && !e.metaKey && !e.shiftKey) editor.store.getState().view?.select([node.id]);
      }}>
        <Artwork node={node} file={file} url={url} />
      </div> :
      <div className="nc-blank">
        <Icon size={34} />
        <div className="nc-row nodrag">
          <MediaUpload node={node} />
          <MediaChoice node={node} />
        </div>
      </div>}
    {status && <span className="nc-status" role="status">{status}</span>}
    <Handle type="target" position={Position.Left} id="in" aria-label={title + "输入"} />
    <Handle type="source" position={Position.Right} id={output} aria-label={title + "输出"} />
    {single && <>
      <Resize node={node} />
      <PromptToolbar actions={
        <div role="toolbar" aria-label="作品操作" className="nc nc-tools nodrag">
          {output === "text" ? <Button variant="ghost" onClick={() => editor.openScript(node.id)}>编辑正文</Button> :
            file ? <WorkActions key={file.resultId + ":" + file.version} node={node} file={file} url={url} /> :
              <span>添加{nodeLabels[node.type as keyof typeof nodeLabels]}</span>}
        </div>
      }><Composer node={node} /></PromptToolbar>
    </>}
  </article>;
}
