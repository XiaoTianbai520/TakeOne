import { Button, Input } from "@heroui/react";
import { ArrowDownLeft, ArrowUpRight, Box, ChevronDown, ChevronRight, Folder, Layers3, LocateFixed, Search, X } from "lucide-react";
import { useLayoutEffect, useRef, useState } from "react";
import { useCanvas, useEditor } from "./editor";
import type { CanvasNode } from "./files";
import { MediaPreview } from "./mediaPreview";
import { isNodeOutput } from "@/nodes/nodeCore/values";
import { kind, label } from "./node";

export function ManagerToggle() {
  const { store } = useEditor();
  const open = useCanvas(state => !!state.managerOpen);
  return <Button variant="ghost" aria-label="画布管理" aria-expanded={open} aria-controls={open ? "canvasManager" : undefined}
    onPress={() => store.setState({ managerOpen: !open })}><Layers3 size={15} /><span className="ws-tl-label">画布管理</span></Button>;
}

function NodeList({ query }: { query: string }) {
  const { locate } = useEditor();
  const nodes = useCanvas(state => state.document.nodes);
  const selected = useCanvas(state => state.selected);
  const [collapsed, collapse] = useState(new Set<string>());
  const children = new Map<string | undefined, CanvasNode[]>();
  for (const node of nodes) {
    const siblings = children.get(node.parentNode) ?? [];
    siblings.push(node);
    children.set(node.parentNode, siblings);
  }

  function rows(node: CanvasNode, depth: number, filter: string): React.ReactNode {
    const group = node.type === "canvasGroup";
    const title = label(node);
    const match = title.toLowerCase().includes(filter);
    const open = !!query || !collapsed.has(node.id);
    const items = group && open ? children.get(node.id)?.map(child => rows(child, depth + 1, match ? "" : filter)).filter(Boolean) : [];
    if (!match && !items?.length) return null;

    return <li key={node.id}>
      <div className="flex items-center" style={{ paddingLeft: Math.min(6, depth) * 16 }}>
        {group && !query ? <Button isIconOnly variant="ghost" size="sm" aria-label={(open ? "收起 " : "展开 ") + title}
          aria-expanded={open} onPress={() => {
            const next = new Set(collapsed);
            if (open) next.add(node.id);
            else next.delete(node.id);
            collapse(next);
          }}>{open ? <ChevronDown size={14} /> : <ChevronRight size={14} />}</Button> : null}
        <Button size="sm" variant="ghost" aria-current={selected?.has(node.id) || undefined} className="ws-row"
          aria-label={"定位 " + title} onPress={() => locate(node.id)}>
          <ManagerPreview node={node} /><span className="truncate" title={title}>{title}</span><LocateFixed className="ml-auto shrink-0" size={14} />
        </Button>
      </div>
      {!!items?.length && <ul>{items}</ul>}
    </li>;
  }

  const items = children.get(undefined)?.map(node => rows(node, 0, query)).filter(Boolean);
  return items?.length ? <ul className="min-h-0 flex-1 overflow-auto">{items}</ul>
    : <p className="flex-1 py-4 text-center text-sm text-muted">{query ? "没有匹配的节点或编组" : "画布暂无节点"}</p>;
}

function Relations() {
  const { locate } = useEditor();
  const { nodes, edges } = useCanvas(state => state.document);
  const selected = useCanvas(state => state.selected);
  const active = nodes.find(node => selected?.has(node.id));
  if (!active || selected?.size !== 1 || active.type === "canvasGroup") return null;
  const index = new Map(nodes.map(node => [node.id, node]));
  const related = edges.filter(edge => edge.target === active.id || edge.source === active.id);
  return <section aria-label="直接引用关系" className="max-h-[38%] shrink-0 overflow-auto border-t border-border pt-3">
    <h3 className="mb-1 truncate px-2 text-sm font-medium">{label(active)}</h3>
    {related.map(edge => {
      const incoming = edge.target === active.id;
      const other = index.get(incoming ? edge.source : edge.target)!;
      const Icon = incoming ? ArrowDownLeft : ArrowUpRight;
      return <Button key={edge.id} variant="ghost" size="sm" className="w-full justify-start" onPress={() => locate(other.id)}
        aria-label={(incoming ? "引用 " : "被引用 ") + label(other)}>
        <Icon size={14} className="shrink-0" /><span className="shrink-0 text-muted">{incoming ? "引用" : "被引用"}</span>
        <span className="truncate" title={label(other)}>{label(other)}</span>
      </Button>;
    })}
    {!related.length && <p className="p-2 text-xs text-muted">暂无直接引用</p>}
  </section>;
}

export function ManagerPanel() {
  const open = useCanvas(state => state.managerOpen);
  return open ? <CanvasManager /> : null;
}

function ManagerPreview({ node }: { node: CanvasNode }) {
  const anchor = useRef<HTMLSpanElement>(null);
  const [visible, setVisible] = useState(false);
  useLayoutEffect(() => {
    const observer = new IntersectionObserver(([entry]) => setVisible(entry.isIntersecting));
    observer.observe(anchor.current!);
    return () => observer.disconnect();
  }, []);
  const meta = kind(node);
  const Icon = node.type === "canvasGroup" ? Folder : meta?.icon ?? Box;
  const output = meta?.output;
  const outputs = node.data?.outputs;
  const result = output && outputs && typeof outputs === "object" && Reflect.get(outputs, output);
  return <span ref={anchor} className="ws-thumb" aria-hidden="true">
    {visible && (output === "image" || output === "video") && isNodeOutput(result) && typeof result.value === "object"
      ? <MediaPreview file={result.value} name={label(node)} output={output} thumbnail /> : <Icon size={15} />}
  </span>;
}

function CanvasManager() {
  const count = useCanvas(state => state.document.nodes.length);
  const { store } = useEditor();
  const panel = useRef<HTMLElement>(null);
  const [query, search] = useState("");
  const [limit, setLimit] = useState(480);
  const [preferred, setPreferred] = useState(286);
  const width = Math.min(preferred, limit);
  const resize = (value: number) => setPreferred(Math.min(limit, Math.max(240, value)));
  useLayoutEffect(() => {
    const observer = new ResizeObserver(([entry]) => setLimit(Math.max(240, Math.min(480, Math.floor(entry.contentRect.width * 0.38)))));
    observer.observe(panel.current!.parentElement!);
    return () => observer.disconnect();
  }, []);
  function close() {
    store.setState({ managerOpen: false });
    document.querySelector<HTMLButtonElement>('button[aria-controls="canvasManager"]')?.focus();
  }
  return <aside ref={panel} id="canvasManager" aria-label="画布管理" style={{ width }}
    className="ws-side ws-side-left"
    onKeyDown={event => { if (event.key === "Escape" && !event.nativeEvent.isComposing) close(); }}>
    <div className="ws-side-head"><Layers3 size={16} />
      <h2 className="mr-auto">画布管理</h2>
      <Button variant="ghost" size="sm" isIconOnly aria-label="关闭画布管理" onPress={close}><X size={16} /></Button>
    </div>
    <label className="ws-filter"><Search size={14} /><Input aria-label="搜索节点或编组" placeholder="搜索节点或编组" value={query} onChange={event => search(event.target.value)} /></label>
    <p className="ws-count">当前画布 · {count} 个节点</p>
    <NodeList query={query.trim().toLowerCase()} />
    <Relations />
    <div role="separator" aria-label="调整画布管理宽度" aria-orientation="vertical" tabIndex={0}
      aria-valuenow={width} aria-valuemin={240} aria-valuemax={limit}
      className="absolute inset-y-3 -right-1 w-2 cursor-ew-resize touch-none rounded-full hover:bg-foreground/30"
      onKeyDown={event => {
        if (event.key === "ArrowLeft") resize(width - 16);
        if (event.key === "ArrowRight") resize(width + 16);
      }}
      onPointerDown={event => event.currentTarget.setPointerCapture(event.pointerId)}
      onPointerMove={event => {
        if (event.currentTarget.hasPointerCapture(event.pointerId)) resize(event.clientX - panel.current!.getBoundingClientRect().left);
      }} />
  </aside>;
}
