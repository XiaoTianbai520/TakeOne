import { Button } from "@heroui/react";
import { AudioLines, Clock, Download, Film, FolderPlus, RefreshCw, Video } from "lucide-react";
import { useEffect, useState } from "react";
import { editorConnectedInputs } from "./connections";
import { useCanvas, useEditor } from "./editor";
import type { CanvasNode } from "./files";
import {
  computeDraftDuration,
  detectReplaceableSources,
  formatTimecode,
  readEditorDraft,
} from "./videoEditorDraft";
import {
  cancelVideoEditorExport,
  dismissVideoEditorExport,
  exportProblem,
  isExportBusy,
  retryVideoEditorExport,
  startVideoEditorExport,
  useVideoEditorExport,
} from "./videoEditorExport";

export function VideoEditorCard({ node }: { node: CanvasNode }) {
  const editor = useEditor();
  const { files, openVideoEditor, openVideoEditorPicker } = editor;
  const document = useCanvas(state => state.document);
  const exportState = useVideoEditorExport(editor, node.id);
  const problem = exportProblem(exportState);
  const exportBusy = isExportBusy(exportState);
  const inputs = editorConnectedInputs(document, node.id);
  const draft = readEditorDraft(node, document);
  const replaceable = detectReplaceableSources(document, node.id);
  const replaceableIds = new Set(replaceable.map(item => item.sourceNodeId));
  const duration = computeDraftDuration(draft);

  const firstVideo = draft.videoClips.find(clip => !!clip.adoptedOutputUrl);
  const firstVideoUrl = firstVideo?.adoptedOutputUrl;
  const firstVideoMime = firstVideo?.adoptedMimeType ?? "video/mp4";
  const [previewSrc, setPreviewSrc] = useState<string>();

  useEffect(() => {
    if (!firstVideoUrl) {
      setPreviewSrc(undefined);
      return;
    }
    let active = true;
    const handle = files.acquireUrl(firstVideoUrl, firstVideoMime);
    handle.url.then(url => {
      if (active) setPreviewSrc(url);
    }, () => {
      if (active) setPreviewSrc(undefined);
    });
    return () => {
      active = false;
      handle.release();
    };
  }, [files, firstVideoUrl, firstVideoMime]);

  const waitingCount = inputs.filter(item => !item.ready).length;
  const firstSubtitle = draft.subtitles[0];

  return (
    <div className="editor-preview grid gap-2 px-2 pb-2">
      <div
        className="relative flex aspect-video flex-col items-center justify-center gap-1.5 overflow-hidden rounded-xl border border-border bg-background text-center"
        aria-label="剪辑器草稿预览"
        onDoubleClick={() => openVideoEditor(node.id)}
      >
        {firstVideo && previewSrc ? (
          <>
            <video
              src={previewSrc}
              muted
              playsInline
              preload="metadata"
              aria-label={`剪辑草稿首段预览 ${firstVideo.sourceName}`}
              className="size-full object-cover"
            />
            {firstSubtitle && (
              <div className="pointer-events-none absolute right-2 bottom-7 left-2 truncate rounded bg-black/70 px-2 py-0.5 text-[11px] text-white">
                {firstSubtitle.text}
              </div>
            )}
            <span className="absolute bottom-2 left-2 inline-flex items-center gap-1 rounded-md bg-black/75 px-1.5 py-0.5 text-[11px] text-white">
              <Film size={11} />
              剪辑预览 · {formatTimecode(duration)}
            </span>
          </>
        ) : draft.videoClips.length > 0 ? (
          <div className="flex flex-col items-center gap-1 px-3 py-4">
            <Film size={22} strokeWidth={1.5} className="text-foreground" />
            <span className="text-xs font-medium text-foreground">
              剪辑预览 · {formatTimecode(duration)}
            </span>
            <span className="text-[11px] text-muted">
              {waitingCount > 0 ? `另有 ${waitingCount} 路素材等待输入` : "双击或点击打开时间轴编辑"}
            </span>
          </div>
        ) : (
          <div className="flex flex-col items-center gap-1 px-3 py-4">
            <Clock size={22} strokeWidth={1.5} className="text-muted" />
            <span className="text-xs font-medium text-foreground">等待输入</span>
            <span className="text-[11px] text-muted">
              {inputs.length > 0 ? `已接入 ${inputs.length} 路素材，等待上游产出` : "接入视频或音频节点开始粗剪"}
            </span>
          </div>
        )}
        <span className="absolute top-2 left-2 rounded-md border border-border bg-surface/90 px-1.5 py-0.5 text-[11px] text-muted">
          草稿 {formatTimecode(duration)} · 不入历史
        </span>
      </div>

      <div className="nodrag nopan grid gap-2">
        {draft.videoClips.length > 0 && (
          <div className="flex items-center gap-1.5 rounded-lg border border-border bg-background px-2 py-1.5" aria-label="主视频轨缩略条">
            <span className="shrink-0 text-[10px] font-medium text-muted">V1</span>
            <div className="flex h-2 flex-1 gap-0.5 overflow-hidden rounded">
              {draft.videoClips.map(clip => (
                <span
                  key={clip.id}
                  title={`${clip.sourceName} (${(clip.trimEndSec - clip.trimStartSec).toFixed(1)}s)`}
                  className="h-full rounded-xs bg-foreground/25"
                  style={{ flexGrow: Math.max(0.2, clip.trimEndSec - clip.trimStartSec), flexBasis: 0 }}
                />
              ))}
            </div>
          </div>
        )}

        {inputs.length > 0 && (
          <ul aria-label="剪辑器已接入素材" className="grid max-h-36 gap-1 overflow-y-auto rounded-xl bg-background p-2 text-xs">
            {inputs.map(item => {
              const hasNewVersion = item.adoptedMismatch || replaceableIds.has(item.source.id);
              return (
                <li key={item.edgeId} className="grid gap-1 rounded-lg border border-border bg-surface px-2 py-1.5">
                  <div className="flex items-center gap-1.5">
                    {item.output === "video"
                      ? <Video size={13} className="shrink-0 text-muted" />
                      : <AudioLines size={13} className="shrink-0 text-muted" />}
                    <span className="min-w-0 flex-1 truncate font-medium text-foreground" title={item.label}>{item.label}</span>
                    {item.ready ? (
                      <span className="shrink-0 rounded bg-default px-1.5 py-0.5 text-[11px] text-foreground">已就绪</span>
                    ) : (
                      <span className="shrink-0 rounded border border-dashed border-border px-1.5 py-0.5 text-[11px] text-muted">等待输入</span>
                    )}
                  </div>
                  {hasNewVersion && (
                    <div role="status" className="flex items-center gap-1 text-[11px] text-warning">
                      <RefreshCw size={11} className="shrink-0" />
                      <span>上游有新版本，可替换</span>
                    </div>
                  )}
                </li>
              );
            })}
          </ul>
        )}

        <div className="flex items-center justify-between px-1 text-[11px] text-muted">
          <span>{draft.videoClips.length} 镜头 · {draft.audioClips.length} 音轨 · {draft.subtitles.length} 字幕</span>
          <span>{draft.exportSettings.resolution} · {draft.exportSettings.fps}fps</span>
        </div>

        <div className="flex items-center gap-2 pt-0.5">
          <Button size="sm" variant="secondary" className="flex-1" aria-label="选材" onPress={() => openVideoEditorPicker(node.id)}>
            <FolderPlus size={14} />选材
          </Button>
          <Button size="sm" variant="primary" className="flex-1" aria-label="打开剪辑器" onPress={() => openVideoEditor(node.id)}>
            <Film size={14} />打开剪辑器
          </Button>
        </div>

        {exportBusy ? (
          <div role="status" className="flex items-center justify-between gap-2 rounded-lg border border-border bg-background px-2 py-1.5 text-[11px] text-foreground">
            <span className="truncate">{exportState.phase === "queued" ? "导出排队中…" : "正在导出成片…"}</span>
            <Button
              size="sm"
              variant="secondary"
              isDisabled={!exportState.jobId || exportState.cancelling}
              aria-label="取消导出"
              onPress={() => void cancelVideoEditorExport(editor, node.id)}
            >
              取消导出
            </Button>
          </div>
        ) : problem ? (
          <div role="alert" aria-label={problem.label} className="flex items-center justify-between gap-2 rounded-lg border border-danger/40 bg-danger/10 px-2 py-1.5 text-[11px] text-foreground">
            <span className="min-w-0 break-words">{problem.message}</span>
            {problem.action ? (
              <Button size="sm" variant="primary" onPress={() => void retryVideoEditorExport(editor, node.id)}>
                {problem.action}
              </Button>
            ) : (
              <Button size="sm" variant="ghost" onPress={() => dismissVideoEditorExport(editor, node.id)}>关闭</Button>
            )}
          </div>
        ) : exportState.phase === "cancelled" ? (
          <div role="status" className="flex items-center justify-between gap-2 rounded-lg border border-border bg-background px-2 py-1.5 text-[11px] text-muted">
            <span>导出已取消</span>
            {draft.videoClips.length > 0 && (
              <Button size="sm" variant="secondary" aria-label="导出成片到画布" onPress={() => void startVideoEditorExport(editor, node.id)}>
                <Download size={12} />重新导出
              </Button>
            )}
          </div>
        ) : draft.videoClips.length > 0 ? (
          <Button
            size="sm"
            variant="secondary"
            className="w-full"
            aria-label="导出成片到画布"
            onPress={() => void startVideoEditorExport(editor, node.id)}
          >
            <Download size={13} />导出成片到画布
          </Button>
        ) : null}
      </div>
    </div>
  );
}
