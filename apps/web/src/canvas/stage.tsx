import { connectSubject } from "./subject";
import { connectReference, disconnect } from "./mentions";
import { validateConnection } from "./connections";
import { appendConnectedSourceToEditor } from "./videoEditorDraft";
import { removeAsset } from "./assetActions";
import { Button } from "@heroui/react";
import { positionView } from "./layout";
import { CanvasTools } from "./tools";
import { Background, ReactFlow, addEdge, useStore, getViewportForBounds, useReactFlow, type Edge, type NodeChange } from "@xyflow/react";
import { useEffect, useLayoutEffect, useMemo, useRef, useState } from "react";
import { useSettings } from "../settings/store";
import { CanvasArea } from "./manager";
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
  const [menu, setMenu] = useState<{ x: number; y: number }>();
  const editor = useEditor();
  const { edit, store } = editor;
  const locateId = useCanvas(state => state.locateId);
  const ready = useStore(state => !!(locateId && state.nodeLookup.get(locateId)?.measured?.width && state.width && state.height));
  const width = useStore(state => state.width);
  const height = useStore(state => state.height);
  const flow = useReactFlow();
  const document = useCanvas(state => state.document);
  const [selected, select] = useState(new Set<string>());
  useEffect(() => { store.setState({ selected }); }, [selected, store]);
  const [chosen, choose] = useState<string>();
  const [connectError, setConnectError] = useState("");
  const connectStart = useRef<{ nodeId: string; handleId?: string | null; handleType?: string | null } | null>(null);
  useEffect(() => {
    if (!connectError) return;
    const timer = setTimeout(() => setConnectError(""), 5000);
    return () => clearTimeout(timer);
  }, [connectError]);
  // 与发送时绑定的编辑器共存。切换画布后，旧会话不能控制新视图。
  useLayoutEffect(() => {
    store.setState({ view: {
      select(ids) { choose(undefined); select(new Set(ids)); },
      fit: ids => positionView(editor, flow, width, height, ids),
      arrange: () => positionView(editor, flow, width, height),
    } });
    return () => store.setState({ view: undefined });
  }, [editor, store, flow, width, height]);
  useEffect(() => {
    if (!ready || !locateId || !flow.viewportInitialized) return;
    store.setState({ locateId: undefined });
    choose(undefined);
    select(new Set([locateId]));
    void flow.setViewport(getViewportForBounds(flow.getNodesBounds([locateId]), width, height, 0.05, 1, "80px"));
  }, [ready, locateId, flow, store, width, height]);
  const edge = document.edges.find(item => item.id === chosen);
  function unlink(id: string) {
    edit(current => disconnect(current, id), true);
    choose(undefined);
  }
  useEffect(() => {
    function key(event: KeyboardEvent) {
      if (event.defaultPrevented || !["Backspace", "Delete"].includes(event.key) || window.document.querySelector('[role="dialog"]')
        || event.target instanceof Element && event.target.closest("textarea,input,[contenteditable],[role=textbox]")) return;
      if (edge) unlink(edge.id);
      else if (selected.size) {
        const ids = document.nodes.filter(n => selected.has(n.id) && n.type !== "canvasGroup");
        edit(current => ids.reduce((doc, node) => removeAsset(doc, node.id), current), true);
        select(new Set());
      }
    }
    window.addEventListener("keydown", key);
    return () => window.removeEventListener("keydown", key);
  }, [edge, selected, document.nodes, edit]);
  const nodes = useMemo(() => flowNodes(document.nodes, selected, node => {
    // 按下鼠标会先清除旧选择。保留未变节点的尺寸，避免重新测量时隐藏松开鼠标的目标。
    const current = flow.getInternalNode(node.id);
    return current?.data.node === node ? current.measured : undefined;
  }), [document.nodes, selected, flow]);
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
    for (const change of changes) {
      if (change.type === "select") {
        if (change.selected) next.add(change.id);
        else next.delete(change.id);
      }
      if (change.type === "position" && change.position) moved.set(change.id, change.position);
    }
    if (changes.some(item => item.type === "select")) select(next);
    if (moved.size) edit(current => ({ ...current, nodes: current.nodes.map(node => {
      const position = moved.get(node.id);
      return position ? { ...node, position } : node;
    }) }));
  }

  return <CanvasArea>
    <ReactFlow className="canvasStage" aria-label="画布" nodes={nodes} edges={edges} nodeTypes={nodeTypes}
      zoomOnDoubleClick={false} onMoveStart={() => setMenu(undefined)}
      onEdgeClick={(_, item) => { select(new Set()); choose(item.id); }}
      onNodeClick={() => choose(undefined)}
      onNodeDragStart={(_, _node, moving) => { choose(undefined); setDragging(new Set(moving.map(item => item.id))); }}
      onNodeDragStop={() => setDragging(undefined)}
      onPaneClick={event => { choose(undefined); setMenu(event.detail === 2 ? { x: event.clientX, y: event.clientY } : undefined); }}
      onPaneContextMenu={event => {
        event.preventDefault();
        setMenu({ x: event.clientX, y: event.clientY });
      }}
      deleteKeyCode={null} nodeDragThreshold={0} selectNodesOnDrag={false} defaultViewport={document.viewport} onNodesChange={onNodesChange}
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
        if (!dropId) return;
        const dropNode = document.nodes.find(n => n.id === dropId);
        if (!dropNode) return;
        const attempt = start.handleType === "target"
          ? { source: dropId, target: start.nodeId, sourceHandle: kind(dropNode)?.output, targetHandle: start.handleId ?? "in" }
          : { source: start.nodeId, target: dropId, sourceHandle: start.handleId, targetHandle: "in" };
        const check = validateConnection(document, attempt);
        if (!check.valid) setConnectError(check.reason);
      }}
      isValidConnection={connection => validateConnection(document, connection).valid}
      onConnect={connection => {
        const check = validateConnection(document, connection);
        if (!check.valid) {
          setConnectError(check.reason);
          return;
        }
        setConnectError("");
        edit(current => {
          if (current.nodes.some(node => node.id === connection.target && node.type === "subjectNode")) {
            return connectSubject(current, connection.source, connection.target);
          }
          if (current.nodes.some(node => node.id === connection.target && node.type?.endsWith("GenerationNode"))) {
            return connectReference(current, connection.source, connection.target);
          }
          const sourceNode = current.nodes.find(node => node.id === connection.source);
          const sourceHandle = connection.sourceHandle ?? (sourceNode ? kind(sourceNode)?.output : undefined);
          const withEdge = {
            ...current,
            edges: addEdge({ ...connection, sourceHandle, targetHandle: "in", id: crypto.randomUUID() }, current.edges),
          };
          if (current.nodes.some(node => node.id === connection.target && node.type === "videoEditorNode")) {
            return appendConnectedSourceToEditor(withEdge, connection.target, connection.source);
          }
          return withEdge;
        }, true);
      }} onMoveEnd={(_, viewport) => edit(current => ({ ...current, viewport }))}>
      <Background gap={22} size={1} color="color-mix(in srgb, var(--foreground) 18%, transparent)" />
    </ReactFlow>
    <CanvasTools projectId={projectId} menu={menu} close={() => setMenu(undefined)} />

    {connectError && <div className="canvasIsland top-20 left-1/2 -translate-x-1/2 px-3 py-1.5 text-sm" role="alert">
      <span>{connectError}</span>
      <Button size="sm" variant="ghost" onPress={() => setConnectError("")}>关闭</Button>
    </div>}
    {edge && <div className="canvasIsland bottom-20 left-1/2 -translate-x-1/2">
      <Button size="sm" variant="ghost" onPress={() => unlink(edge.id)}>断开连线</Button>
    </div>}
    {!nodes.length && <p className="pointer-events-none absolute top-1/2 left-1/2 -translate-1/2 text-sm text-muted">双击空白处添加节点</p>}
  </CanvasArea>;
}
