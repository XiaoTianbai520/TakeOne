import { Button, Menu } from "@heroui/react";
import { useReactFlow, useStore, useViewport, type XYPosition } from "@xyflow/react";
import { Folder, Sparkles, Upload, Hand, MousePointer2, Map as MapIcon, Maximize, Minus, Plus } from "lucide-react";
import { useEffect, useRef } from "react";
import { useAssistantHandoff } from "../assistant/handoff";
import { AutoLayout } from "./layout";
import { connectReference } from "./mentions";
import { MediaUpload } from "./mediaUpload";
import { LibraryButton } from "../library/dialog";
import { useCanvas, useEditor, type CanvasEditor } from "./editor";
import { kinds, nodeLabels, newContentNode, kind } from "./nodeTypes";
import type { NodeType } from "@/nodes/catalog";
import { nextAssetName, UndoAction } from "./assetActions";

const tools = Object.keys(kinds) as NodeType[];

export function addContent(editor: CanvasEditor, type: NodeType, point: XYPosition, source?: string, avoid = false) {
  const { nodes } = editor.store.getState().document;
  const name = nextAssetName(nodes, nodeLabels[type]);
  const position = { ...point };
  if (avoid) {
    while (nodes.some(node => Math.abs(node.position.x - position.x) < 32 && Math.abs(node.position.y - position.y) < 32)) {
      position.x += 40;
      position.y += 40;
    }
  }
  const node = newContentNode(type, position, name);
  editor.edit(current => {
    const next = { ...current, nodes: [...current.nodes, node] };
    return source ? connectReference(next, source, node.id) : next;
  }, true);
  editor.reveal(node.id);
}

export function CanvasTools({ projectId, menu, close, empty }: { empty: boolean; projectId: number; menu?: XYPosition & { source?: string }; close: () => void }) {
  const flow = useReactFlow();
  const assistant = useAssistantHandoff();
  const upload = useRef<HTMLButtonElement>(null);
  const library = useRef<HTMLButtonElement>(null);
  const stage = useStore(state => state.domNode);
  const editor = useEditor();
  const source = useCanvas(s => s.document.nodes.find(n => n.id === menu?.source));
  const options = source ? tools.filter(type => kinds[type].inputs.includes(kind(source)!.output)) : tools;
  const popup = useRef<HTMLDivElement>(null);
  useEffect(() => {
    if (!menu) return;
    function outside(event: PointerEvent) {
      if (!popup.current?.contains(event.target as Node)) close();
    }
    document.addEventListener("pointerdown", outside);
    return () => document.removeEventListener("pointerdown", outside);
  }, [menu, close]);

  function create(type: typeof tools[number], point?: XYPosition) {
    close();
    if (!stage) return;
    const rect = stage.getBoundingClientRect();
    const center = flow.screenToFlowPosition(point ?? { x: rect.left + rect.width / 2, y: rect.top + rect.height / 2 });
    const {width,height} = kinds[type];
    const position = source ? center : { x: center.x - width / 2, y: center.y - height / 2 };
    addContent(editor, type, position, source?.id, !point);
  }

  const bounds = menu && stage?.getBoundingClientRect();
  return <>
    <aside className="ws-rail" aria-label="节点工具">
      {tools.map(type => {
        const Icon = kinds[type].icon;
        const tooltip = "添加" + nodeLabels[type] + "节点";
        return <span key={type} title={tooltip}><Button isIconOnly variant="ghost" aria-label={tooltip}
          onPress={() => create(type)}><Icon size={19} /></Button></span>;
      })}
      <hr /><LibraryButton ref={library} compact projectId={projectId} />
      <MediaUpload ref={upload} />
    </aside>
    {empty && !menu && <div className="ws-empty">
      <p>双击画布创建节点，或拖入媒体与 Markdown。上传、拖入或粘贴的媒体添加后项目成员可见。</p>
      <div className="ws-empty-cards">
        <Button className="ws-empty-card" onPress={() => upload.current?.click()}><Upload size={20} />上传素材</Button>
        <Button className="ws-empty-card" onPress={() => library.current?.click()}><Folder size={20} />从素材库开始</Button>
        {assistant && <Button className="ws-empty-card" onPress={assistant.openConversation}><Sparkles size={20} />与 AI 创作</Button>}
      </div>
    </div>}
    {menu && bounds && <div ref={popup} className={source ? "nc nc-menu" : "canvasIsland w-44"} onKeyDownCapture={event => {
      if (event.key === "Escape") { close(); stage?.focus({ preventScroll: true }); }
    }} style={{
      position: "absolute", zIndex: 10,
      left: Math.max(8, Math.min(bounds.width - 190, menu.x - bounds.left)),
      top: Math.max(8, Math.min(bounds.height - 310, menu.y - bounds.top)),
     }}>
      {source && <small>基于此素材创作</small>}
      <Menu aria-label="添加节点" autoFocus="first" className="w-full" onAction={key => create(key as typeof tools[number], menu)}>
        {options.map(type => {
          const Icon = kinds[type].icon;
          return <Menu.Item key={type} id={type} textValue={nodeLabels[type]}><Icon size={16} />{nodeLabels[type]}</Menu.Item>;
        })}
      </Menu>
    </div>}
  </>;
}

export function ViewControls({ hand, setHand, map, toggleMap }: { hand: boolean; setHand: (value: boolean) => void; map: boolean; toggleMap: () => void }) {
  const flow = useReactFlow();
  const { zoom } = useViewport();
  return <aside className="ws-bl" aria-label="视图控制">
    <Button isIconOnly variant="ghost" aria-label="选择工具" aria-pressed={!hand} onPress={() => setHand(false)}><MousePointer2 size={15} /></Button>
    <Button isIconOnly variant="ghost" aria-label="抓手平移" aria-pressed={hand} onPress={() => setHand(true)}><Hand size={15} /></Button>
    <Button isIconOnly variant="ghost" aria-label="小地图" aria-pressed={map} onPress={toggleMap}><MapIcon size={15} /></Button>
    <span className="ws-sep" />
    <UndoAction />
    <Button isIconOnly variant="ghost" aria-label="缩小" onPress={() => void flow.zoomOut()}><Minus size={16} /></Button>
    <Button variant="ghost" aria-label="恢复原始大小" className="min-w-14 text-xs tabular-nums"
      onPress={() => void flow.zoomTo(1)}>{Math.round(zoom * 100)}%</Button>
    <Button isIconOnly variant="ghost" aria-label="放大" onPress={() => void flow.zoomIn()}><Plus size={16} /></Button>
    <span className="mx-1 h-4 border-l border-border" />
    <Button isIconOnly variant="ghost" aria-label="适应画布"
      onPress={() => void flow.fitView({ padding: { left: '78px', right: '48px', top: '88px', bottom: '76px' }, maxZoom: 1 })}><Maximize size={16} /></Button>
    <AutoLayout />
  </aside>;
}
