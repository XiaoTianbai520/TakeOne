import { Button } from "@heroui/react";
import { useEffect, useRef, useState, type RefObject } from "react";
import { getViewportForBounds, Handle, Position, useStore, useReactFlow, type Node, type NodeProps } from "@xyflow/react";
import { useGenerationTask } from "./generationTask";
import { TextBody } from "./writing/TextBody";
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

// 仅定位目标监听媒体，避免把加载占位或视频的默认高度当作成片高度。
export function LocateCard({ id, card }: { id: string; card: RefObject<HTMLElement | null> }) {
  const { store } = useEditor();
  const flow = useReactFlow();
  const width = useStore(s => s.width);
  const height = useStore(s => s.height);
  const measured = useStore(s => !!s.nodeLookup.get(id)?.measured?.width);
  useEffect(() => {
    const element = card.current;
    if (!element || !measured || !width || !height || !flow.viewportInitialized) return;
    function locate() {
      const { locateId, view } = store.getState();
      if (locateId !== id || !view || !element) return;
      // loadedmetadata 先于 React Flow 的尺寸回报。读实际布局，不改文档中的节点尺寸。
      const bounds = { ...flow.getNodesBounds([id]), width: element.offsetWidth, height: element.offsetHeight };
      view.select([id]);
      store.setState({ locateId: undefined });
      void flow.setViewport(getViewportForBounds(bounds, width, height, 0.05, 1, "80px"));
    }
    const media = element.querySelector("video, img");
    if (media instanceof HTMLVideoElement && !media.readyState && !media.error ||
        media instanceof HTMLImageElement && !media.complete) {
      const event = media instanceof HTMLVideoElement ? "loadedmetadata" : "load";
      media.addEventListener(event, locate);
      media.addEventListener("error", locate);
      return () => {
        media.removeEventListener(event, locate);
        media.removeEventListener("error", locate);
      };
    }
    locate();
  }, [card, id, measured, width, height, flow, store]);
  return null;
}
export function NodeCard({ data: { node }, selected }: NodeProps<FlowNode>) {
  const editor = useEditor();
  const card = useRef<HTMLElement>(null);
  const locating = useCanvas(s => s.locateId === node.id);
  const single = useCanvas(s => s.selected?.size === 1 && s.selected.has(node.id));
  const waiting = useCanvas(s => waitingInputs(s.document, node.id).waiting);
  // 已挂接的上游正文也可能为空。只在此卡片保留实际核对出的来源，不写入画布。
  const [emptyText, waitForText] = useState<string>();
  const linked = useCanvas(s => !!emptyText && s.document.edges.some(edge =>
    edge.source === emptyText && edge.target === node.id) &&
    s.document.nodes.some(item => item.id === emptyText && item.type === "textNode" && !!item.data?.textPath));
  useEffect(() => { if (!linked) waitForText(undefined); }, [linked, emptyText]);
  useEffect(() => { waitForText(undefined); }, [editor, node.id]);
  const { icon: Icon, output } = kind(node)!;
  const title = label(node);
  const file = getNodeOutputMedia(node);
  const url = useNodeUrl(file);
  const task = useGenerationTask(node);
  const status = task.status || (waiting || linked ? "等待输入" : "");
  return <article ref={card} className={"ws-node nc nc-card kind-" + output} data-selected={selected || undefined}
    style={{ width: node.width }}>
    {locating && (!file || url !== undefined || output === "audio") && <LocateCard key={url} id={node.id} card={card} />}
    <header className="group flex gap-1.5">
      <Icon />
      <h3 className="truncate" title={title}>{title}</h3>
      <AssetActions node={node} />
    </header>
    {output === "text" ? <><TextBody node={node} single={single} waitForText={waitForText} />{single && <Resize node={node} />}</> : file ?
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
    {single && output !== "text" && <>
      <Resize node={node} />
      <PromptToolbar actions={
        <div role="toolbar" aria-label="作品操作" className="nc nc-tools nodrag">
          {file ? <WorkActions key={file.resultId + ":" + file.version} node={node} file={file} url={url} /> :
              <span>添加{nodeLabels[node.type as keyof typeof nodeLabels]}</span>}
        </div>
      }><Composer node={node} task={task} /></PromptToolbar>
    </>}
  </article>;
}
