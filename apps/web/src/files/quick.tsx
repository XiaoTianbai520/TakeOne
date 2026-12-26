import { Button, Input } from "@heroui/react";
import { useQuery } from "@tanstack/react-query";
import { File, LocateFixed } from "lucide-react";
import { useContext, useEffect, useRef, useState } from "react";
import { EditorContext, type CanvasEditor } from "../canvas/editor";
import { readCanvasDocument, type ProjectFiles } from "../canvas/files";
import { label } from "../canvas/node";
import { errorText } from "../session";
import { list } from "./entries";
import { useProjectOpener } from "./context";

type Item = { name: string; path: string; id?: string; nodeId?: string };
async function index(files: ProjectFiles, editor: CanvasEditor | null, signal: AbortSignal) {
  const items: Item[] = [];
  const errors: string[] = [];
  const entries = await list(files, signal);
  if (entries.length > 10000) errors.push("仅检查前 10000 项，其他文件可通过文件管理打开。");
  for (const entry of entries.slice(0, 10000)) {
    if (entry.type !== "file") continue;
    items.push(entry);
    if (entry.kind !== "canvas") continue;
    try {
      const doc = editor?.path === entry.path ? editor.store.getState().document : (await readCanvasDocument(files, entry.path, signal)).document;
      for (const node of doc.nodes) items.push({ path: entry.path, nodeId: node.id, name: label(node) });
    } catch (reason) {
      signal.throwIfAborted();
      errors.push(entry.path + " · " + errorText(reason));
    }
  }
  return { items, errors };
}

export function Quick({ files }: { files: ProjectFiles }) {
  const editor = useContext(EditorContext);
  const { openFile, openNode } = useProjectOpener();
  const [query, setQuery] = useState("");
  const [selected, select] = useState(0);
  const active = useRef<HTMLButtonElement>(null);
  const result = useQuery({
    queryKey: ["quickOpen", files.projectId],
    gcTime: 0,
    refetchOnWindowFocus: false,
    queryFn: ({ signal }) => index(files, editor, signal),
  });
  const normalized = query.trim().toLowerCase();
  const words = normalized.split(/\s+/);
  const rows = (result.data?.items ?? []).filter((item) => words.every((word) => (item.name + " " + item.path).toLowerCase().includes(word)));
  if (normalized) rows.sort((a, b) => Number(b.name.toLowerCase().startsWith(normalized)) - Number(a.name.toLowerCase().startsWith(normalized)));
  const visible = rows.slice(0, 100);
  useEffect(() => active.current?.scrollIntoView({ block: "nearest" }), [selected]);
  function open(item: Item) {
    if (item.nodeId) void openNode(item.path, item.nodeId);
    else openFile(item.path, { id: item.id });
  }
  return (
    <>
      <Input
        autoFocus
        aria-label="搜索文件与节点"
        placeholder="输入文件路径或节点名称"
        value={query}
        onChange={(event) => {
          setQuery(event.target.value);
          select(0);
        }}
        onKeyDown={(event) => {
          if (event.nativeEvent.isComposing || !visible.length) return;
          if (event.key === "Enter") open(visible[selected]);
          else if (["ArrowDown", "ArrowUp"].includes(event.key))
            select((selected + (event.key === "ArrowDown" ? 1 : -1) + visible.length) % visible.length);
          else return;
          event.preventDefault();
        }}
      />
      <p className="text-xs text-muted" role="status">
        {result.isPending ? "正在读取项目文件…" : "找到 " + rows.length + " 项" + (rows.length > 100 ? "，仅显示前 100 项" : "")}
      </p>
      {result.error && <p role="alert">{errorText(result.error)}</p>}
      {!!result.data?.errors.length && <p role="alert">{result.data.errors[0]}</p>}
      <div className="min-h-0 overflow-auto">
        {visible.map((item, i) => (
          <Button
            key={JSON.stringify([item.path, item.nodeId])}
            onPress={() => open(item)}
            ref={selected === i ? active : undefined}
            variant={selected === i ? "secondary" : "ghost"}
            className="w-full justify-start"
            aria-label={item.nodeId ? "定位 " + item.name + " · " + item.path : "打开 " + item.path}>
            {item.nodeId ? <LocateFixed size={16} /> : <File size={16} />}
            <span className="mr-auto max-w-1/2 truncate">{item.name}</span>
            <span className="truncate text-xs text-muted">
              {item.nodeId ? "节点 · " : ""}
              {item.path}
            </span>
          </Button>
        ))}
      </div>
    </>
  );
}
