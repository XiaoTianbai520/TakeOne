import { Button } from "@heroui/react";
import { AudioLines, Clock, Film, FolderPlus, RefreshCw, Video } from "lucide-react";
import { editorConnectedInputs } from "./connections";
import { useCanvas, useEditor } from "./editor";
import type { CanvasNode } from "./files";

function countItems(value: unknown) {
  return Array.isArray(value) ? value.length : 0;
}

function formatMeta(node: CanvasNode) {
  const data = node.data ?? {};
  const settings = (data.exportSettings ?? data.output) as Record<string, unknown> | undefined;
  const resolution = typeof settings?.resolution === "string" ? settings.resolution : "1080P";
  const fps = typeof settings?.fps === "number" ? settings.fps : 24;
  return `${resolution} · ${fps}fps`;
}

export function VideoEditorCard({ node }: { node: CanvasNode }) {
  const { openVideoEditor, openVideoEditorPicker } = useEditor();
  const document = useCanvas(state => state.document);
  const inputs = editorConnectedInputs(document, node.id);
  const readyVideos = inputs.filter(item => item.output === "video" && item.ready);
  const waitingCount = inputs.filter(item => !item.ready).length;
  const videoClipCount = countItems(node.data?.videoClips) || inputs.filter(item => item.output === "video").length;
  const audioClipCount = countItems(node.data?.audioClips) || inputs.filter(item => item.output === "audio").length;
  const subtitleCount = countItems(node.data?.subtitles);

  return (
    <div className="nodrag nopan grid gap-2 px-2 pb-2">
      <div
        className="relative flex aspect-video flex-col items-center justify-center gap-1.5 overflow-hidden rounded-xl border border-border bg-background px-3 py-4 text-center"
        aria-label="剪辑器草稿预览"
      >
        {readyVideos.length > 0 ? (
          <>
            <Film size={24} strokeWidth={1.5} className="text-foreground" />
            <span className="text-xs font-medium text-foreground">
              剪辑预览 · {readyVideos.length}/{inputs.filter(i => i.output === "video").length} 路视频就绪
            </span>
            <span className="text-[11px] text-muted">
              {waitingCount > 0 ? `另有 ${waitingCount} 路素材等待输入` : "打开剪辑器编辑时间轴与混音"}
            </span>
          </>
        ) : (
          <>
            <Clock size={22} strokeWidth={1.5} className="text-muted" />
            <span className="text-xs font-medium text-foreground">等待输入</span>
            <span className="text-[11px] text-muted">
              {inputs.length > 0 ? `已接入 ${inputs.length} 路素材，等待上游产出` : "接入视频或音频节点开始粗剪"}
            </span>
          </>
        )}
        <span className="absolute top-2 left-2 rounded-md bg-surface/90 px-1.5 py-0.5 text-[11px] text-muted border border-border">
          草稿 · 不入历史
        </span>
      </div>

      {inputs.length > 0 && (
        <ul aria-label="剪辑器已接入素材" className="grid max-h-36 gap-1 overflow-y-auto rounded-xl bg-background p-2 text-xs">
          {inputs.map(item => (
            <li key={item.edgeId} className="grid gap-1 rounded-lg bg-surface px-2 py-1.5 border border-border">
              <div className="flex items-center gap-1.5">
                {item.output === "video" ? <Video size={13} className="shrink-0 text-muted" /> : <AudioLines size={13} className="shrink-0 text-muted" />}
                <span className="min-w-0 flex-1 truncate font-medium text-foreground" title={item.label}>{item.label}</span>
                {item.ready ? (
                  <span className="shrink-0 rounded bg-default px-1.5 py-0.5 text-[11px] text-foreground">已就绪</span>
                ) : (
                  <span className="shrink-0 rounded border border-dashed border-border px-1.5 py-0.5 text-[11px] text-muted">等待输入</span>
                )}
              </div>
              {item.adoptedMismatch && (
                <div role="status" className="flex items-center gap-1 text-[11px] text-warning">
                  <RefreshCw size={11} className="shrink-0" />
                  <span>上游有新版本，可替换</span>
                </div>
              )}
            </li>
          ))}
        </ul>
      )}

      <div className="flex items-center justify-between px-1 text-[11px] text-muted">
        <span>{videoClipCount} 镜头 · {audioClipCount} 音轨 · {subtitleCount} 字幕</span>
        <span>{formatMeta(node)}</span>
      </div>

      <div className="flex items-center gap-2 pt-0.5">
        <Button size="sm" variant="secondary" className="flex-1" aria-label="选材" onPress={() => openVideoEditorPicker(node.id)}>
          <FolderPlus size={14} />选材
        </Button>
        <Button size="sm" variant="primary" className="flex-1" aria-label="打开剪辑器" onPress={() => openVideoEditor(node.id)}>
          <Film size={14} />打开剪辑器
        </Button>
      </div>
    </div>
  );
}
