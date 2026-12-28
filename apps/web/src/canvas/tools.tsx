import { Button, Menu } from "@heroui/react";
import { useReactFlow, useStore, useViewport, type XYPosition } from "@xyflow/react";
import { Maximize, Minus, Plus } from "lucide-react";
import { useEffect, useRef } from "react";
import { AutoLayout } from "./layout";
import { emptySubject } from "./subject";
import { MediaUpload } from "./mediaUpload";
import { LibraryButton } from "../library/dialog";
import { useEditor } from "./editor";
import { kinds, nodeLabels } from "./node";
import { nextAssetName, UndoAction } from "./assetActions";

const tools = ["textNode", "imageGenerationNode", "videoGenerationNode", "audioGenerationNode", "subjectNode", "videoEditorNode"] as const;

export function CanvasTools({ projectId, menu, close }: { projectId: number; menu?: XYPosition; close: () => void }) {
  const flow = useReactFlow();
  const stage = useStore(state => state.domNode);
  const { edit } = useEditor();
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
    const position = { x: center.x - 144, y: center.y - 91 };
    const id = crypto.randomUUID();
    edit(current => {
      const name = nextAssetName(current.nodes, nodeLabels[type]);
      if (!point) {
        while (current.nodes.some(node => !node.parentNode &&
          Math.abs(node.position.x - position.x) < 32 && Math.abs(node.position.y - position.y) < 32)) {
          position.x += 40;
          position.y += 40;
        }
      }
      const node = { id, type, position, data: { label: name, ...(type === "subjectNode" ? {subject: emptySubject()} : {}) } };
      return { ...current, nodes: [...current.nodes, node] };
    });
  }

  return <>
    <aside className="canvasIsland top-1/2 left-4 -translate-y-1/2 flex-col" aria-label="节点工具">
      {tools.map(type => {
        const Icon = kinds[type].icon;
        const tooltip = "添加" + nodeLabels[type] + "节点";
        return <span key={type} title={tooltip}><Button isIconOnly variant="ghost" aria-label={tooltip}
          onPress={() => create(type)}><Icon size={19} /></Button></span>;
      })}
      <LibraryButton compact projectId={projectId} />
      <MediaUpload />
    </aside>
    {menu && <div ref={popup} className="canvasIsland w-44" onKeyDownCapture={event => {
      if (event.key === "Escape") close();
    }} style={{ position: "fixed", left: Math.min(innerWidth - 190, menu.x), top: Math.min(innerHeight - 310, menu.y), zIndex: 10 }}>
      <Menu aria-label="添加节点" autoFocus="first" className="w-full" onAction={key => create(key as typeof tools[number], menu)}>
        {tools.map(type => {
          const Icon = kinds[type].icon;
          return <Menu.Item key={type} id={type} textValue={nodeLabels[type]}><Icon size={16} />{nodeLabels[type]}</Menu.Item>;
        })}
      </Menu>
    </div>}
  </>;
}

export function ViewControls() {
  const flow = useReactFlow();
  const { zoom } = useViewport();
  return <aside className="canvasIsland bottom-4 left-4" aria-label="视图控制">
    <UndoAction />
    <Button isIconOnly variant="ghost" aria-label="缩小" onPress={() => void flow.zoomOut()}><Minus size={16} /></Button>
    <Button variant="ghost" aria-label="恢复原始大小" className="min-w-14 text-xs tabular-nums"
      onPress={() => void flow.zoomTo(1)}>{Math.round(zoom * 100)}%</Button>
    <Button isIconOnly variant="ghost" aria-label="放大" onPress={() => void flow.zoomIn()}><Plus size={16} /></Button>
    <span className="mx-1 h-4 border-l border-border" />
    <Button isIconOnly variant="ghost" aria-label="适应画布"
      onPress={() => void flow.fitView({ padding: 0.2, maxZoom: 1 })}><Maximize size={16} /></Button>
    <AutoLayout />
  </aside>;
}
