import { connectReference, disconnect } from "./mentions";
import { validateConnection } from "./connections";
import { removeAsset } from "./assetActions";
import { Button } from "@heroui/react";
import { positionView } from "./layout";
import { SelectionActions } from "./selectionActions";
import { CanvasTools } from "./tools";
import { Background, MiniMap, ReactFlow, useKeyPress, useStore, useReactFlow, type Edge, type NodeChange } from "@xyflow/react";
import { useEffect, useLayoutEffect, useMemo, useRef, useState } from "react";
import { useSettings } from "../settings/store";
import { ViewControls } from "./tools";
import { useCanvas, useEditor } from "./editor";
import type { CanvasNode } from "./files";
import { kind, label, NodeCard, type FlowNode } from "./node";
import "@xyflow/react/dist/style.css";
import "./style.css";

const nodeTypes = { card: NodeCard };

function groupSize(node: CanvasNode) {
  const { style } = node as CanvasNode & { style?: { width?: unknown; height?: unknown } };
  function pixels(value: unknown, fallback: number) {
    const size = typeof value === "string" && /^\d+(\.\d+)?px$/.test(value) ? parseFloat(value) : value;
    return typeof size === "number" && size > 0 && Number.isFinite(size) ? size : fallback;
  }
  return { width: pixels(style?.width, 480), height: pixels(style?.height, 320) };
}

function flowNodes(nodes: CanvasNode[], selected: Set<string>, measure: (node: CanvasNode) => FlowNode["measured"]) {
  // React Flow 需要父节点在前。排序不影响原文件顺序和组内坐标。
  const result: FlowNode[] = [];
  const index = new Map(nodes.map(node => [node.id, node]));
  const added = new Set<string>();
  function add(node: CanvasNode) {
    if (added.has(node.id)) return;
    added.add(node.id);
    const parent = node.parentNode && index.get(node.parentNode);
    if (parent) add(parent);
    result.push({
      id: node.id, type: "card", data: { node }, ariaLabel: label(node),
      position: node.position, parentId: node.parentNode, selected: selected.has(node.id),
      measured: measure(node),
      style: node.type === "canvasGroup" ? groupSize(node) : undefined,
    });
  }
  nodes.forEach(add);
  return result;
}

export function CanvasStage({ projectId }: { projectId: number }) {
  const [hand, setHand] = useState(false);
  const pan = useKeyPress("Space");
  const gesture = useRef<symbol | undefined>(undefined);
  const movedBeyondClick = useRef(false);
  const [map, setMap] = useState(false);
  const [menu, setMenu] = useState<{ x: number; y: number; source?: string }>();
  const editor = useEditor();
  const { edit, store } = editor;
  const locateId = useCanvas(state => state.locateId);
  const stage = useStore(state => state.domNode);
  const width = useStore(state => state.width);
  const height = useStore(state => state.height);
  const flow = useReactFlow();
  const document = useCanvas(state => state.document);
  const revealId = useCanvas(state => state.revealId);
  const [selected, select] = useState(new Set<string>());
  const [chosen, choose] = useState<string>();
  // 撤销、工具栏删除和协作刷新均可能移除节点，React Flow 不会为已消失的节点补发取消选择。
  useLayoutEffect(() => {
    const live = new Set(document.nodes.map(node => node.id));
    const current = new Set([...selected].filter(id => live.has(id)));
    const valid = current.size === selected.size ? selected : current;
    if (valid !== selected) select(valid);
    if (store.getState().selected !== valid) store.setState({ selected: valid });
    if (revealId && !live.has(revealId)) store.setState({ revealId: undefined });
    if (locateId && !live.has(locateId)) store.setState({ locateId: undefined });
  }, [selected, store, document.nodes, revealId, locateId]);
  useLayoutEffect(() => {
    if (chosen && !document.edges.some(edge => edge.id === chosen)) choose(undefined);
  }, [chosen, document.edges]);
  const [stageError, setStageError] = useState("");
  const connectStart = useRef<{ nodeId: string; handleId?: string | null; handleType?: string | null } | null>(null);
  useEffect(() => {
    if (!stageError) return;
    const timer = setTimeout(() => setStageError(""), 5000);
    return () => clearTimeout(timer);
  }, [stageError]);
  // 与发送时绑定的编辑器共存。切换画布后，旧会话不能控制新视图。
  useLayoutEffect(() => {
    store.setState({ view: {
      reportError: setStageError,
      measure: id => flow.getInternalNode(id)?.measured,
      restoreViewport(viewport) { void flow.setViewport(viewport); },
      select(ids) { choose(undefined); select(new Set(ids)); },
      fit: ids => positionView(editor, flow, width, height, ids),
      arrange: () => positionView(editor, flow, width, height),
    } });
    return () => store.setState({ view: undefined });
  }, [editor, store, flow, width, height]);
  const edge = document.edges.find(item => item.id === chosen);
  function unlink(id: string) {
    edit(current => disconnect(current, id), true);
    choose(undefined);
  }
  // 点击面板标题等不可聚焦区域会让焦点退回 body，记录按下时的真实归属。
  const canvasIntent = useRef(false);
  useEffect(() => {
    function rememberTarget(event: Event) {
      const target = event.target;
      canvasIntent.current = target instanceof Element && !!stage?.contains(target) &&
        !target.closest("textarea,input,button,select,[contenteditable],[role=textbox],.nodrag");
    }
    window.addEventListener("pointerdown", rememberTarget, true);
    window.addEventListener("focusin", rememberTarget, true);
    return () => {
      window.removeEventListener("pointerdown", rememberTarget, true);
      window.removeEventListener("focusin", rememberTarget, true);
    };
  }, [stage]);
  useEffect(() => {
    function key(event: KeyboardEvent) {
      if (event.defaultPrevented || event.isComposing || event.repeat || menu || !["Backspace", "Delete"].includes(event.key)
        || window.document.querySelector('[role="dialog"], [role="menu"], [role="listbox"]')) return;
      const target = event.target;
      if (!canvasIntent.current || !(target instanceof Element) || (target !== window.document.body &&
        (!target.closest(".canvasStage") || target.closest("textarea,input,button,select,[contenteditable],[role=textbox],.nodrag")))) return;
      if (edge || selected.size) event.preventDefault();
      if (edge) unlink(edge.id);
      else if (selected.size) {
        const ids = document.nodes.filter(n => selected.has(n.id) && n.type !== "canvasGroup");
        edit(current => ids.reduce((doc, node) => removeAsset(doc, node.id), current), true);
        select(new Set());
      }
    }
    window.addEventListener("keydown", key);
    return () => window.removeEventListener("keydown", key);
  }, [edge, selected, document.nodes, edit, menu]);
  // 小地图读取受控节点的尺寸。测量值只属于视图，不能序列化进画布文件。
  const [sizes, setSizes] = useState(new Map<string, { width: number; height: number }>());
  const placed = useCanvas(state => state.placed);
  useEffect(() => {
    if (!placed || !width || !height || !flow.viewportInitialized) return;
    if (!placed.every(id => document.nodes.some(node => node.id === id))) {
      store.setState({ placed: undefined });
      return;
    }
    if (!placed.every(id => sizes.has(id))) return;
    store.setState({ placed: undefined, locateId: undefined });
    if (placed.length === 1) editor.locate(placed[0]);
    else {
      void flow.fitView({ nodes: placed.map(id => ({id})), padding: "92px", maxZoom: 1 });
    }
  }, [placed, width, height, flow, document.nodes, sizes, store, editor]);
  const nodes = useMemo(() => flowNodes(document.nodes, selected, node => sizes.get(node.id)),
    [document.nodes, selected, sizes]);
  useLayoutEffect(() => {
    if (!revealId || !sizes.has(revealId) || !width || !height) return;
    const box = flow.getNodesBounds([revealId]);
    if (!box.width || !box.height) return;
    store.setState({ revealId: undefined });
    stage?.focus({ preventScroll: true });
    const viewport = flow.getViewport();
    const zoom = Math.min(viewport.zoom, Math.max(0.05, (width - 96) / box.width), Math.max(0.05, (height - 166) / box.height));
    const x = Math.max(74 - box.x * zoom, Math.min(viewport.x, width - 22 - (box.x + box.width) * zoom));
    const y = Math.max(102 - box.y * zoom, Math.min(viewport.y, height - 64 - (box.y + box.height) * zoom));
    if (x !== viewport.x || y !== viewport.y || zoom !== viewport.zoom) void flow.setViewport({ x, y, zoom });
  }, [revealId, sizes, width, height, flow, store, stage]);
  const [dragging, setDragging] = useState<Set<string>>();
  const highlight = useSettings().general?.canvasEdgeColorMode !== "none" ? dragging ?? selected : undefined;
  const edges = useMemo(() => {
    const names = new Map(document.nodes.map(node => [node.id, label(node)]));
    return document.edges.map<Edge>(({ id, source, target, sourceHandle, targetHandle }) => ({
      id, source, target, sourceHandle, targetHandle, selected: chosen === id,
      style: highlight?.has(source) || highlight?.has(target) ? { stroke: "var(--foreground)", strokeWidth: 3 } : undefined,
      ariaLabel: names.get(source) + " → " + names.get(target),
    }));
  }, [document.nodes, document.edges, chosen, highlight]);

  function onNodesChange(changes: NodeChange<FlowNode>[]) {
    const moved = new Map<string, CanvasNode["position"]>();
    const next = new Set(selected);
    let measured = sizes;
    for (const change of changes) {
      if (change.type === "dimensions" && change.dimensions) {
        const old = sizes.get(change.id);
        if (old?.width !== change.dimensions.width || old.height !== change.dimensions.height) {
          if (measured === sizes) measured = new Map(sizes);
          measured.set(change.id, change.dimensions);
        }
      }
      if (change.type === "select") {
        if (change.selected) next.add(change.id);
        else next.delete(change.id);
      }
      if (change.type === "position" && change.position) moved.set(change.id, change.position);
    }
    if (measured !== sizes) setSizes(measured);
    if (changes.some(item => item.type === "select")) select(next);
    if (moved.size && gesture.current && !movedBeyondClick.current) {
      // React Flow 的启动阈值会丢掉第一段位移。保留指针起点，只过滤尚未越过点击容差的位置。
      movedBeyondClick.current = document.nodes.some(node => {
        const p = moved.get(node.id);
        return p && Math.hypot(p.x - node.position.x, p.y - node.position.y) * flow.getZoom() > 6;
      });
      if (!movedBeyondClick.current) return;
    }
    if (moved.size) edit(current => {
      let changed = false;
      const nodes = current.nodes.map(node => {
        const position = moved.get(node.id);
        if (!position || position.x === node.position.x && position.y === node.position.y) return node;
        changed = true;
        return { ...node, position };
      });
      return changed ? { ...current, nodes } : current;
    }, gesture.current ?? true);
  }

  function connect(connection: { source: string; target: string; sourceHandle?: string | null; targetHandle?: string | null }) {
    const check = validateConnection(document, connection);
    if (!check.valid) {
      setStageError(check.reason);
      return;
    }
    setStageError("");
    edit(current => connectReference(current, connection.source, connection.target), true);
    store.getState().view?.select([connection.target]);
  }

  useEffect(() => {
    const classes = window.document.documentElement.classList;
    const modifier = (event: KeyboardEvent) => {
      classes.toggle("nc-selecting", event.ctrlKey || event.metaKey || event.shiftKey);
      classes.remove("nc-pointing-card");
    };
    const point = (event: PointerEvent) => {
      if (!classes.contains("nc-selecting")) return;
      classes.toggle("nc-pointing-card", event.target instanceof Element && !!event.target.closest(".nc-card"));
    };
    const clear = () => classes.remove("nc-selecting", "nc-pointing-card");
    window.addEventListener("keydown", modifier);
    window.addEventListener("keyup", modifier);
    window.addEventListener("pointermove", point);
    window.addEventListener("blur", clear);
    return () => {
      clear();
      window.removeEventListener("keydown", modifier);
      window.removeEventListener("keyup", modifier);
      window.removeEventListener("pointermove", point);
      window.removeEventListener("blur", clear);
    };
  }, []);
  const panning = hand || pan;
  return <>
    <ReactFlow tabIndex={-1} className="canvasStage" aria-label="画布" nodes={nodes} edges={edges} nodeTypes={nodeTypes}
      multiSelectionKeyCode={["Control", "Meta", "Shift"]}
      nodesDraggable={!panning} panOnDrag={panning || [1]} selectionOnDrag={!panning} panActivationKeyCode={null}
      zoomOnDoubleClick={false} onMoveStart={() => setMenu(undefined)}
      onEdgeClick={(_, item) => { select(new Set()); choose(item.id); }}
      onNodeClick={() => choose(undefined)}
      onNodeDragStart={(_, _node, moving) => { gesture.current = Symbol(); movedBeyondClick.current = false; choose(undefined); setDragging(new Set(moving.map(item => item.id))); }}
      onNodeDragStop={() => { gesture.current = undefined; setDragging(undefined); }}
      onSelectionStart={() => { choose(undefined); select(new Set()); }}
      onPaneClick={() => { select(new Set()); choose(undefined); setMenu(undefined); }}
      onDoubleClick={event => {
        if (event.target instanceof Element && event.target.classList.contains("react-flow__pane")) {
          // 双击空白会选中空的节点容器。清除该选区，避免新卡片和提示词被一并高亮。
          window.getSelection()?.removeAllRanges();
          setMenu({ x: event.clientX, y: event.clientY });
        }
      }}
      onPaneContextMenu={event => {
        event.preventDefault();
        setMenu({ x: event.clientX, y: event.clientY });
      }}
      deleteKeyCode={null} nodeDragThreshold={0} nodeClickDistance={6} selectNodesOnDrag={false} defaultViewport={document.viewport} onNodesChange={onNodesChange}
      minZoom={0.05} maxZoom={4}
      onConnectStart={(_, params) => {
        connectStart.current = params.nodeId ? { nodeId: params.nodeId, handleId: params.handleId, handleType: params.handleType } : null;
      }}
      onConnectEnd={(event, state) => {
        const start = connectStart.current;
        connectStart.current = null;
        if (state.isValid || !start) return;
        const targetEl = event.target instanceof Element ? event.target.closest<HTMLElement>(".react-flow__node") : null;
        const dropId = targetEl?.dataset.id;
        if (!dropId) {
          if (start.handleType === "source" && "clientX" in event && event.target instanceof Element &&
              event.target.closest(".react-flow__pane")) {
            setMenu({ x: event.clientX, y: event.clientY, source: start.nodeId });
          }
          return;
        }
        const dropNode = document.nodes.find(n => n.id === dropId);
        if (!dropNode) return;
        const attempt = start.handleType === "target"
          ? { source: dropId, target: start.nodeId, sourceHandle: kind(dropNode)?.output, targetHandle: start.handleId ?? "in" }
          : { source: start.nodeId, target: dropId, sourceHandle: start.handleId, targetHandle: "in" };
        if (event.target instanceof Element && event.target.closest(".react-flow__handle")) {
          const check = validateConnection(document, attempt);
          if (!check.valid) setStageError(check.reason);
          return;
        }
        connect(attempt);
      }}
      isValidConnection={connection => validateConnection(document, connection).valid}
      onConnect={connect} onMoveEnd={(_, viewport) => edit(current => {
        const { x, y, zoom } = current.viewport;
        return viewport.x === x && viewport.y === y && viewport.zoom === zoom ? current : { ...current, viewport };
      })}>
      {map && <MiniMap style={{ bottom: 62 }} position="bottom-right" ariaLabel="小地图" pannable zoomable nodeColor="var(--muted)" maskColor="color-mix(in srgb, var(--background) 65%, transparent)" />}
      <Background gap={22} size={1.1} color="var(--dot)" />
    </ReactFlow>
    <SelectionActions nodes={document.nodes.filter(node => selected.has(node.id))} />
    <CanvasTools empty={!nodes.length} projectId={projectId} menu={menu} close={() => setMenu(undefined)} />

    {stageError && <div className="canvasIsland top-20 left-1/2 -translate-x-1/2 px-3 py-1.5 text-sm" role="alert">
      <span className="wrap-anywhere">{stageError}</span>
      <Button size="sm" variant="ghost" onPress={() => setStageError("")}>关闭</Button>
    </div>}
    {edge && <div className="canvasIsland bottom-20 left-1/2 -translate-x-1/2">
      <Button size="sm" variant="ghost" onPress={() => unlink(edge.id)}>断开连线</Button>
    </div>}
  <ViewControls hand={panning} setHand={setHand} map={map} toggleMap={() => setMap(value => !value)} />
  </>;
}
