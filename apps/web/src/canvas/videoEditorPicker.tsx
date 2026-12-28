import { Button, Input, Modal, TextField } from "@heroui/react";
import { useInfiniteQuery } from "@tanstack/react-query";
import { AudioLines, Check, Clock, Film, Video } from "lucide-react";
import { useMemo, useState } from "react";
import { generationUrl, itemName, type MediaItem } from "../library/history";
import { savedUrl } from "../library/personal";
import { PlacementDialog, type PlacementSource } from "../library/placement";
import { assetUrl, uploadsKey, uploadsUrl } from "../library/upload";
import { errorText, request, useUser } from "../session";
import { hasNodeOutput, validateConnection } from "./connections";
import { useCanvas, useEditor } from "./editor";
import type { CanvasDocument } from "./files";
import { kind, label } from "./node";
import { appendConnectedSourceToEditor } from "./videoEditorDraft";

type PickerTab = "当前画布" | "生成历史" | "我保存的" | "我上传的";
type MediaFilter = "all" | "video" | "audio";

export function connectPlacedNodesToEditor(doc: CanvasDocument, editorId: string, nodeIds: string[]): CanvasDocument {
  const editor = doc.nodes.find(node => node.id === editorId && node.type === "videoEditorNode");
  if (!editor) return doc;
  let current = doc;
  for (const sourceId of nodeIds) {
    const source = current.nodes.find(node => node.id === sourceId);
    if (!source) continue;
    const output = kind(source)?.output;
    if (output !== "video" && output !== "audio") continue;
    if (current.edges.some(edge => edge.source === sourceId && edge.target === editorId)) {
      continue;
    }
    const check = validateConnection(current, {
      source: sourceId,
      target: editorId,
      sourceHandle: output,
      targetHandle: "in",
    });
    if (check.valid) {
      current = {
        ...current,
        edges: [
          ...current.edges,
          { id: crypto.randomUUID(), source: sourceId, target: editorId, sourceHandle: output, targetHandle: "in" },
        ],
      };
    }
    current = appendConnectedSourceToEditor(current, editorId, sourceId);
  }
  return current;
}

export function VideoEditorPicker() {
  const editor = useEditor();
  const user = useUser();
  const pickerId = useCanvas(state => state.videoEditorPickerId);
  const document = useCanvas(state => state.document);
  const [tab, setTab] = useState<PickerTab>("当前画布");
  const [mediaFilter, setMediaFilter] = useState<MediaFilter>("all");
  const [search, setSearch] = useState("");
  const [selectedLibrary, setSelectedLibrary] = useState<Map<string, PlacementSource>>(new Map());
  const [placing, setPlacing] = useState<PlacementSource[]>();

  const targetEditor = useMemo(
    () => (pickerId ? document.nodes.find(node => node.id === pickerId && node.type === "videoEditorNode") : undefined),
    [document.nodes, pickerId],
  );

  const libraryQuery = useInfiniteQuery({
    queryKey: [
      ...(tab === "我保存的" ? [savedUrl] : tab === "生成历史" ? ["generationHistory"] : uploadsKey),
      user.id,
      "videoEditorPicker",
      mediaFilter,
    ],
    gcTime: 0,
    enabled: !!targetEditor && tab !== "当前画布",
    initialPageParam: 0,
    queryFn: ({ signal, pageParam }) => request<{ items: MediaItem[]; total: number }>({
      url: tab === "我保存的" ? savedUrl : tab === "生成历史" ? generationUrl : uploadsUrl,
      signal,
      params: {
        ...(mediaFilter === "all" ? {} : { mediaType: mediaFilter }),
        page: pageParam,
        size: 36,
      },
    }),
    getNextPageParam: (last, pages) => (pages.length * 36 < last.total ? pages.length : undefined),
  });

  if (!pickerId || !targetEditor) return null;

  const editorLabel = label(targetEditor);
  const connectedIds = new Set(document.edges.filter(e => e.target === pickerId).map(e => e.source));
  const queryLower = search.trim().toLowerCase();

  const canvasNodes = document.nodes.filter(node => {
    const out = kind(node)?.output;
    if (out !== "video" && out !== "audio") return false;
    if (mediaFilter !== "all" && out !== mediaFilter) return false;
    if (queryLower && !label(node).toLowerCase().includes(queryLower)) return false;
    return true;
  });

  const libraryItems = (libraryQuery.data?.pages.flatMap(page => page.items) ?? []).filter(item => {
    if (item.mediaType !== "video" && item.mediaType !== "audio") return false;
    if (mediaFilter !== "all" && item.mediaType !== mediaFilter) return false;
    if (queryLower && !itemName(item).toLowerCase().includes(queryLower)) return false;
    return true;
  });

  function closeAll() {
    setPlacing(undefined);
    setSelectedLibrary(new Map());
    setSearch("");
    editor.closeVideoEditorPicker();
  }

  function connectExistingNode(sourceId: string) {
    editor.edit(current => connectPlacedNodesToEditor(current, pickerId!, [sourceId]), true);
  }

  function toggleLibraryItem(item: MediaItem) {
    setSelectedLibrary(prev => {
      const next = new Map(prev);
      if (next.has(item.id)) next.delete(item.id);
      else next.set(item.id, { id: item.id, version: item.version });
      return next;
    });
  }

  function confirmLibrarySelection() {
    if (!selectedLibrary.size) return;
    setPlacing([...selectedLibrary.values()]);
  }

  return <>
    <Modal.Backdrop isOpen variant="opaque" onOpenChange={open => { if (!open && !placing) closeAll(); }}>
      <Modal.Container placement="center">
        <Modal.Dialog
          aria-label="剪辑器选材"
          className="nodrag nopan nowheel grid h-[min(640px,88vh)] w-[min(860px,92vw)] max-w-none grid-rows-[auto_auto_minmax(0,1fr)_auto] gap-3"
        >
          <Modal.Header className="flex items-center justify-between gap-2">
            <div className="flex items-center gap-2 min-w-0">
              <Film size={18} className="shrink-0 text-muted" />
              <Modal.Heading className="truncate">为「{editorLabel}」选材</Modal.Heading>
            </div>
            <span className="shrink-0 rounded-md border border-border bg-background px-2 py-0.5 text-xs text-muted">
              仅自动连接到当前剪辑器
            </span>
          </Modal.Header>

          <div className="flex flex-wrap items-center gap-2 border-b border-border pb-2">
            <div className="flex items-center gap-1" role="group" aria-label="素材来源">
              {(["当前画布", "生成历史", "我保存的", "我上传的"] as const).map(value => (
                <Button
                  key={value}
                  size="sm"
                  variant={tab === value ? "secondary" : "ghost"}
                  aria-pressed={tab === value}
                  onPress={() => { setTab(value); setSearch(""); }}
                >
                  {value}
                </Button>
              ))}
            </div>
            <div className="flex items-center gap-1" role="group" aria-label="媒体类型筛选">
              {([["all", "全部"], ["video", "视频"], ["audio", "音频"]] as const).map(([value, title]) => (
                <Button
                  key={value}
                  size="sm"
                  variant={mediaFilter === value ? "secondary" : "ghost"}
                  aria-pressed={mediaFilter === value}
                  onPress={() => setMediaFilter(value)}
                >
                  {title}
                </Button>
              ))}
            </div>
            <TextField className="ml-auto w-48" value={search} onChange={setSearch} aria-label="筛选素材名称">
              <Input placeholder="按名称搜索…" />
            </TextField>
          </div>

          <div className="min-h-0 overflow-y-auto pr-1">
            {tab === "当前画布" ? (
              canvasNodes.length ? (
                <div className="grid grid-cols-2 gap-2.5 sm:grid-cols-3">
                  {canvasNodes.map(node => {
                    const out = kind(node)?.output;
                    const ready = hasNodeOutput(node, out);
                    const connected = connectedIds.has(node.id);
                    const name = label(node);
                    return (
                      <div
                        key={node.id}
                        className="flex flex-col gap-2 rounded-xl border border-border bg-background p-3"
                      >
                        <div className="flex items-center gap-2">
                          {out === "video" ? <Video size={16} className="shrink-0 text-muted" /> : <AudioLines size={16} className="shrink-0 text-muted" />}
                          <span className="min-w-0 flex-1 truncate text-sm font-medium text-foreground" title={name}>{name}</span>
                          {ready ? (
                            <span className="shrink-0 rounded bg-default px-1.5 py-0.5 text-[11px] text-foreground">已就绪</span>
                          ) : (
                            <span className="inline-flex shrink-0 items-center gap-0.5 rounded border border-dashed border-border px-1.5 py-0.5 text-[11px] text-muted">
                              <Clock size={10} />等待输入
                            </span>
                          )}
                        </div>
                        <p className="text-xs text-muted">
                          {connected ? "已接入当前剪辑器，可直接复用片段" : "直接连接画布已有节点，不重复创建副本"}
                        </p>
                        <Button
                          size="sm"
                          variant={connected ? "ghost" : "secondary"}
                          isDisabled={connected}
                          aria-label={connected ? `已连接 ${name}` : `连接 ${name}`}
                          onPress={() => connectExistingNode(node.id)}
                        >
                          {connected ? <><Check size={13} />已接入</> : "连接到剪辑器"}
                        </Button>
                      </div>
                    );
                  })}
                </div>
              ) : (
                <p className="py-12 text-center text-sm text-muted">当前画布暂无可接入的视频或音频节点</p>
              )
            ) : (
              <div className="grid gap-3">
                {libraryQuery.isError && <p role="alert" className="text-sm text-danger">{errorText(libraryQuery.error)}</p>}
                {libraryItems.length ? (
                  <div className="grid grid-cols-2 gap-2.5 sm:grid-cols-4">
                    {libraryItems.map(item => {
                      const name = itemName(item);
                      const checked = selectedLibrary.has(item.id);
                      return (
                        <Button
                          key={item.id}
                          variant={checked ? "secondary" : "ghost"}
                          aria-pressed={checked}
                          aria-label={`选择 ${name}`}
                          className="flex h-auto min-w-0 flex-col items-stretch gap-1.5 whitespace-normal rounded-xl border border-border p-2 text-left"
                          onPress={() => toggleLibraryItem(item)}
                        >
                          <div className="relative grid aspect-video w-full place-items-center overflow-hidden rounded-lg bg-background">
                            {item.mediaType === "video" ? (
                              item.hasThumbnail ? (
                                <img src={assetUrl(item.id) + "/thumbnail"} alt={name} className="size-full object-cover" />
                              ) : (
                                <Video size={22} className="text-muted" />
                              )
                            ) : (
                              <AudioLines size={22} className="text-muted" />
                            )}
                            {checked && (
                              <span className="absolute top-1.5 right-1.5 grid size-5 place-items-center rounded-full bg-accent text-accent-foreground">
                                <Check size={12} />
                              </span>
                            )}
                          </div>
                          <span className="truncate text-xs font-medium text-foreground" title={name}>{name}</span>
                          <span className="text-[11px] text-muted">
                            {item.mediaType === "video" ? "视频" : "音频"}
                            {item.durationMs != null ? ` · ${(item.durationMs / 1000).toFixed(1)}s` : ""}
                          </span>
                        </Button>
                      );
                    })}
                  </div>
                ) : (
                  <p className="py-12 text-center text-sm text-muted">
                    {libraryQuery.isPending ? "读取素材库…" : "暂无匹配的视频或音频素材"}
                  </p>
                )}
                {libraryQuery.hasNextPage && (
                  <div className="flex justify-center">
                    <Button size="sm" variant="ghost" isDisabled={libraryQuery.isFetching} onPress={() => void libraryQuery.fetchNextPage()}>
                      加载更多
                    </Button>
                  </div>
                )}
              </div>
            )}
          </div>

          <Modal.Footer className="flex items-center justify-between gap-2 border-t border-border pt-3">
            <span className="text-xs text-muted">
              {tab === "当前画布"
                ? "直接连入画布已有节点不创建副本；从素材库选材将经分享确认后放入独立副本。"
                : `已选择 ${selectedLibrary.size} 项素材（取消不会创建副本或连线）`}
            </span>
            <div className="flex items-center gap-2">
              <Button variant="ghost" onPress={closeAll}>取消</Button>
              {tab !== "当前画布" ? (
                <Button variant="primary" isDisabled={selectedLibrary.size === 0} onPress={confirmLibrarySelection}>
                  添加并连接到剪辑器
                </Button>
              ) : (
                <Button variant="primary" onPress={closeAll}>完成</Button>
              )}
            </div>
          </Modal.Footer>
        </Modal.Dialog>
      </Modal.Container>
    </Modal.Backdrop>
    {placing && (
      <PlacementDialog
        sources={placing}
        editorId={pickerId}
        arrange={(doc, nodeIds) => connectPlacedNodesToEditor(doc, pickerId, nodeIds)}
        close={() => setPlacing(undefined)}
        onAdded={closeAll}
      />
    )}
  </>;
}
