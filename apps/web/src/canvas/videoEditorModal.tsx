import { useAssistantHandoff } from "../assistant/handoff";
import { MediaPreview } from "./mediaPreview";
import { Button, Input, ListBox, Select, Slider, TextArea, TextField } from "@heroui/react";
import {
  AlertTriangle,
  ArrowLeft,
  AudioLines,
  Captions,
  ChevronLeft,
  ChevronRight,
  Clapperboard,
  Download,
  Film,
  Link2,
  Link2Off,
  Minus,
  Pause,
  Play,
  Plus,
  Redo2,
  RefreshCw,
  Scissors,
  Trash2,
  Undo2,
  Upload,
  Volume2,
  VolumeX,
} from "lucide-react";
import { useEffect, useMemo, useRef, useState } from "react";
import { useCanvas, useEditor } from "./editor";
import type { ProjectFiles } from "./files";
import { label } from "./node";
import {
  cancelVideoEditorExport,
  dismissVideoEditorExport,
  exportProblem,
  isExportBusy,
  retryVideoEditorExport,
  startVideoEditorExport,
  useVideoEditorExport,
} from "./videoEditorExport";
import {
  addAudioTrack,
  addClipFromSource,
  addSubtitle,
  adoptSourceVersion,
  computeClipStarts,
  computeDraftDuration,
  connectedEditorSources,
  DEFAULT_AUDIO_TRACKS,
  detectReplaceableSources,
  formatTimecode,
  importSubtitles,
  linkAudioClip,
  linkSubtitle,
  moveVideoClip,
  readEditorDraft,
  removeAudioClip,
  removeAudioTrack,
  removeSubtitle,
  removeVideoClip,
  resolvePlaybackAt,
  roundSec,
  splitVideoClip,
  trimVideoClip,
  updateAudioClip,
  updateSubtitle,
  updateVideoClip,
  writeEditorDraft,
  type AudioClip,
  type ConnectedEditorSource,
  type ExportFps,
  type ExportResolution,
  type PlaybackAudioState,
  type VideoEditorDraft,
} from "./videoEditorDraft";

type Selection =
  | { kind: "video"; id: string }
  | { kind: "audio"; id: string }
  | { kind: "subtitle"; id: string }
  | null;

const MAX_SUBTITLE_BYTES = 5 * 1024 * 1024;
const FOCUSABLE_SELECTOR = [
  "button:not([disabled])",
  "[href]",
  'input:not([disabled]):not([type="hidden"])',
  "select:not([disabled])",
  "textarea:not([disabled])",
  '[tabindex]:not([tabindex="-1"])',
].join(",");

function getFocusableElements(container: HTMLElement | null): HTMLElement[] {
  if (!container) return [];
  return Array.from(container.querySelectorAll<HTMLElement>(FOCUSABLE_SELECTOR)).filter(el => {
    if (el.hasAttribute("hidden") || el.getAttribute("aria-hidden") === "true") return false;
    const style = window.getComputedStyle(el);
    return style.display !== "none" && style.visibility !== "hidden";
  });
}

export type VideoEditorModalProps = {
  onExportToCanvas?: (editorId: string, draft: VideoEditorDraft) => void;
  onReloadConflict?: () => void;
};

function useResolvedMediaUrl(files: ProjectFiles, path?: string, mimeType?: string) {
  const [url, setUrl] = useState<string>();
  useEffect(() => {
    if (!path) {
      setUrl(undefined);
      return;
    }
    let active = true;
    const handle = files.acquireUrl(path, mimeType ?? "application/octet-stream");
    handle.url.then(resolved => {
      if (active) setUrl(resolved);
    }, () => {
      if (active) setUrl(undefined);
    });
    return () => {
      active = false;
      handle.release();
    };
  }, [files, path, mimeType]);
  return url;
}

function AudioTrackPlayer({
  files,
  clip,
  playback,
  playing,
  scrubToken,
}: {
  files: ProjectFiles;
  clip: AudioClip;
  playback?: PlaybackAudioState;
  playing: boolean;
  scrubToken: number;
}) {
  const src = useResolvedMediaUrl(files, clip.url ?? clip.adoptedOutputUrl, clip.mimeType ?? "audio/mpeg");
  const audioRef = useRef<HTMLAudioElement | null>(null);

  useEffect(() => {
    const el = audioRef.current;
    if (!el || !src) return;
    if (!playback || playback.gain <= 0) {
      el.muted = true;
      el.volume = 0;
      if (!el.paused) el.pause();
      return;
    }
    el.muted = false;
    el.volume = playback.gain;
    if (el.readyState >= 1 && Math.abs(el.currentTime - playback.clipLocalTimeSec) > 0.3) {
      try {
        el.currentTime = playback.clipLocalTimeSec;
      } catch {
        // Ignore seek errors on unbuffered elements
      }
    }
    if (playing) {
      if (el.paused) void el.play().catch(() => {});
    } else if (!el.paused) {
      el.pause();
    }
  }, [src, playback, playing, scrubToken]);

  if (!src) return null;
  return (
    <audio
      ref={audioRef}
      src={src}
      preload="auto"
      aria-hidden="true"
      className="hidden"
    />
  );
}

export function VideoEditorModal({ onExportToCanvas, onReloadConflict }: VideoEditorModalProps = {}) {
  const editor = useEditor();
  const assistant = useAssistantHandoff();
  const editorId = useCanvas(state => state.videoEditorId);
  const pickerOpen = useCanvas(state => !!state.videoEditorPickerId);
  const document = useCanvas(state => state.document);
  const status = useCanvas(state => state.status);
  const saveError = useCanvas(state => state.error);
  const canUndo = useCanvas(state => state.canUndo);
  const canRedo = useCanvas(state => state.canRedo);

  const editorNode = useMemo(
    () => (editorId ? document.nodes.find(node => node.id === editorId && node.type === "videoEditorNode") : undefined),
    [document.nodes, editorId],
  );

  const draft = useMemo(
    () => (editorNode ? readEditorDraft(editorNode, document) : null),
    [editorNode, document],
  );

  const sources = useMemo(
    () => (editorId ? connectedEditorSources(document, editorId) : []),
    [document, editorId],
  );

  const replaceableMap = useMemo(() => {
    if (!editorId) return new Map<string, ConnectedEditorSource>();
    return new Map(detectReplaceableSources(document, editorId).map(item => [item.sourceNodeId, item]));
  }, [document, editorId]);

  const [selected, setSelected] = useState<Selection>(null);
  const [playhead, setPlayhead] = useState(0);
  const [playing, setPlaying] = useState(false);
  const [scrubToken, setScrubToken] = useState(0);
  const [zoom, setZoom] = useState(1);
  const [notice, setNotice] = useState("");
  const exportState = useVideoEditorExport(editor, editorId);
  const problem = exportProblem(exportState);
  const exportBusy = isExportBusy(exportState);
  const dialogRef = useRef<HTMLDivElement | null>(null);
  const previousFocusRef = useRef<HTMLElement | null>(null);
  const subtitleInputRef = useRef<HTMLInputElement | null>(null);
  const videoRef = useRef<HTMLVideoElement | null>(null);
  const modalOpen = Boolean(editorId && editorNode);

  // 打开全屏剪辑器时记录并捕获焦点，关闭时将焦点归还触发控件
  useEffect(() => {
    if (!modalOpen) return;
    previousFocusRef.current = window.document.activeElement instanceof HTMLElement ? window.document.activeElement : null;
    const focusables = getFocusableElements(dialogRef.current);
    (focusables[0] ?? dialogRef.current)?.focus();
    return () => {
      const target = previousFocusRef.current;
      previousFocusRef.current = null;
      if (target && target.isConnected) {
        target.focus();
      }
    };
  }, [modalOpen]);

  const totalDuration = useMemo(
    () => Math.max(1, draft ? computeDraftDuration(draft) : 1),
    [draft],
  );
  const clipStarts = useMemo(
    () => computeClipStarts(draft?.videoClips ?? []),
    [draft?.videoClips],
  );
  const playback = useMemo(
    () => (draft ? resolvePlaybackAt(draft, playhead) : { video: null, audios: [], subtitles: [] }),
    [draft, playhead],
  );

  const activeVideoSrc = useResolvedMediaUrl(
    editor.files,
    playback.video?.clip.adoptedOutputUrl,
    playback.video?.clip.adoptedMimeType ?? "video/mp4",
  );

  // 打开剪辑器时默认选中首个视频片段，并在节点删除时重置选中
  useEffect(() => {
    if (!draft) {
      setSelected(null);
      setPlaying(false);
      return;
    }
    setSelected(prev => {
      if (prev?.kind === "video" && draft.videoClips.some(c => c.id === prev.id)) return prev;
      if (prev?.kind === "audio" && draft.audioClips.some(a => a.id === prev.id)) return prev;
      if (prev?.kind === "subtitle" && draft.subtitles.some(s => s.id === prev.id)) return prev;
      return draft.videoClips[0] ? { kind: "video", id: draft.videoClips[0].id } : null;
    });
  }, [editorId, draft]);

  // 提示消息自动淡出
  useEffect(() => {
    if (!notice) return;
    const timer = setTimeout(() => setNotice(""), 4000);
    return () => clearTimeout(timer);
  }, [notice]);

  // 真实时间轴播放时钟（驱动多段视频、多轨音频与实时字幕同步）
  useEffect(() => {
    if (!playing || !draft) return;
    let rafId = 0;
    let last = performance.now();
    const tick = (now: number) => {
      const dt = Math.min(0.2, Math.max(0, (now - last) / 1000));
      last = now;
      setPlayhead(prev => {
        const next = prev + dt;
        if (next >= totalDuration) {
          setPlaying(false);
          return 0;
        }
        return roundSec(next);
      });
      rafId = requestAnimationFrame(tick);
    };
    rafId = requestAnimationFrame(tick);
    return () => cancelAnimationFrame(rafId);
  }, [playing, draft, totalDuration]);

  // 同步 <video> 元素的时间、静音、音量和播放/暂停状态
  useEffect(() => {
    const el = videoRef.current;
    if (!el || !playback.video || !activeVideoSrc) return;
    el.muted = playback.video.clip.muted || playback.video.gain <= 0;
    el.volume = playback.video.gain;
    if (el.readyState >= 1 && Math.abs(el.currentTime - playback.video.sourceTimeSec) > 0.3) {
      try {
        el.currentTime = playback.video.sourceTimeSec;
      } catch {
        // Ignore seek errors while loading
      }
    }
    if (playing) {
      if (el.paused) void el.play().catch(() => {});
    } else if (!el.paused) {
      el.pause();
    }
  }, [activeVideoSrc, playback.video, playing, scrubToken]);

  // 弹窗内键盘快捷键：Tab/Shift+Tab 焦点捕获、Esc 返回画布（无子弹窗时）、Space 播放/暂停、Ctrl+Z / Ctrl+Shift+Z / Ctrl+Y 撤销重做
  useEffect(() => {
    if (!editorId || !editorNode) return;
    function onKeyDown(event: KeyboardEvent) {
      if (pickerOpen || event.defaultPrevented) return;
      if (event.key === "Tab") {
        const container = dialogRef.current;
        const focusables = getFocusableElements(container);
        if (focusables.length === 0) {
          event.preventDefault();
          container?.focus();
          return;
        }
        const first = focusables[0];
        const last = focusables[focusables.length - 1];
        const active = window.document.activeElement as HTMLElement | null;
        if (event.shiftKey) {
          if (!active || !container?.contains(active) || active === first || active === container) {
            event.preventDefault();
            last.focus();
          }
        } else if (!active || !container?.contains(active) || active === last) {
          event.preventDefault();
          first.focus();
        }
        return;
      }
      const inField = event.target instanceof Element && event.target.closest("input,textarea,[contenteditable]");
      if (event.key === "Escape") {
        event.preventDefault();
        setPlaying(false);
        void editor.flush();
        editor.closeVideoEditor();
        return;
      }
      if (inField) return;
      if (event.key === " ") {
        event.preventDefault();
        setPlaying(v => !v);
        return;
      }
      if (event.ctrlKey || event.metaKey) {
        const lower = event.key.toLowerCase();
        if (!event.shiftKey && lower === "z") {
          event.preventDefault();
          void editor.undo();
        } else if ((event.shiftKey && lower === "z") || (!event.shiftKey && lower === "y")) {
          event.preventDefault();
          void editor.redo();
        }
      }
    }
    window.addEventListener("keydown", onKeyDown);
    return () => window.removeEventListener("keydown", onKeyDown);
  }, [editor, editorId, editorNode, pickerOpen]);

  if (!editorId || !editorNode || !draft) return null;

  const editorTitle = label(editorNode);
  const currentEditorId = editorId;
  const currentDraft = draft;

  function commitDraft(updater: (curr: VideoEditorDraft) => VideoEditorDraft) {
    editor.edit(doc => {
      const target = doc.nodes.find(n => n.id === currentEditorId && n.type === "videoEditorNode");
      if (!target) return doc;
      const latest = readEditorDraft(target, doc);
      const next = updater(latest);
      return writeEditorDraft(doc, currentEditorId, next);
    }, true);
  }

  function seekTo(sec: number) {
    setPlayhead(roundSec(Math.max(0, Math.min(totalDuration, sec))));
    setScrubToken(v => v + 1);
  }

  function handleClose() {
    setPlaying(false);
    void editor.flush();
    editor.closeVideoEditor();
  }

  function handleAddSourceClip(src: ConnectedEditorSource) {
    if (!src.ready) {
      setNotice(`「${src.label}」正在等待上游生成，就绪后即可加入时间轴`);
      return;
    }
    let createdId = "";
    commitDraft(curr => {
      const next = addClipFromSource(curr, src, {
        startTimeSec: src.kind === "audio" ? playhead : undefined,
      });
      createdId = src.kind === "video"
        ? next.videoClips.at(-1)?.id ?? ""
        : next.audioClips.at(-1)?.id ?? "";
      return next;
    });
    if (createdId) {
      setSelected({ kind: src.kind === "video" ? "video" : "audio", id: createdId });
    }
  }

  function handleAdoptVersion(src: ConnectedEditorSource) {
    commitDraft(curr => adoptSourceVersion(curr, src));
    setNotice(`已采用「${src.label}」的新版本 v${src.version}`);
  }

  function handleSplitSelected() {
    if (selected?.kind !== "video") return;
    commitDraft(curr => splitVideoClip(curr, selected.id, playhead));
  }

  function handleRemoveSelected() {
    if (!selected) return;
    if (selected.kind === "video") {
      commitDraft(curr => removeVideoClip(curr, selected.id));
    } else if (selected.kind === "audio") {
      commitDraft(curr => removeAudioClip(curr, selected.id));
    } else {
      commitDraft(curr => removeSubtitle(curr, selected.id));
    }
    setSelected(null);
  }

  async function handleSubtitleFileChange(event: React.ChangeEvent<HTMLInputElement>) {
    const file = event.target.files?.[0];
    event.target.value = "";
    if (!file) return;
    const lower = file.name.toLowerCase();
    if (!lower.endsWith(".srt") && !lower.endsWith(".vtt")) {
      setNotice("仅支持导入 .srt 或 .vtt 字幕文件");
      return;
    }
    if (file.size > MAX_SUBTITLE_BYTES) {
      setNotice("字幕文件不能超过 5 MB");
      return;
    }
    let content = "";
    try {
      content = await file.text();
    } catch {
      setNotice("读取字幕文件失败，请检查文件编码后重试");
      return;
    }
    let addedCount = 0;
    commitDraft(curr => {
      const before = curr.subtitles.length;
      const next = importSubtitles(curr, content);
      addedCount = next.subtitles.length - before;
      return next;
    });
    setNotice(addedCount > 0 ? `已导入 ${addedCount} 条字幕` : "未解析到有效字幕条目");
  }

  function handleExportClick() {
    if (exportBusy) return;
    if (onExportToCanvas) {
      void editor.flush();
      onExportToCanvas(currentEditorId, currentDraft);
      return;
    }
    void startVideoEditorExport(editor, currentEditorId);
  }

  function handleViewExportedNode() {
    if (!exportState.exportedNodeId) return;
    setPlaying(false);
    editor.closeVideoEditor();
    try {
      editor.locate(exportState.exportedNodeId);
    } catch {
      // 目标节点已被移除时忽略定位
    }
  }

  const selVideo = selected?.kind === "video" ? currentDraft.videoClips.find(c => c.id === selected.id) : undefined;
  const selAudio = selected?.kind === "audio" ? currentDraft.audioClips.find(a => a.id === selected.id) : undefined;
  const selAudioIsBgm = selAudio
    ? currentDraft.audioTracks.some(track => track.id === selAudio.trackId && track.kind === "bgm")
    : false;
  const selSub = selected?.kind === "subtitle" ? currentDraft.subtitles.find(s => s.id === selected.id) : undefined;

  const pct = (sec: number) => `${Math.max(0, Math.min(100, (sec / totalDuration) * 100))}%`;
  const playbackAudioById = new Map(playback.audios.map(item => [item.clip.id, item]));
  const rulerStep = totalDuration > 40 ? 5 : totalDuration > 16 ? 2 : 1;
  const rulerTicks = Array.from({ length: Math.floor(totalDuration / rulerStep) + 1 }, (_, i) => i * rulerStep);

  return (
    <div
      ref={dialogRef}
      tabIndex={-1}
      role="dialog"
      aria-modal="true"
      data-focus-managed="true"
      aria-label={`${editorTitle} · 全屏剪辑工作区`}
      className="ws-cut fixed inset-0 z-50 flex h-screen w-screen flex-col overflow-hidden bg-background text-foreground outline-none"
    >
      {/* 顶栏 */}
      <header className="flex h-[54px] shrink-0 items-center justify-between gap-2 border-b border-border bg-surface px-3">
        <div className="flex min-w-0 items-center gap-2">
          <Button size="sm" variant="secondary" aria-label="返回画布" onPress={handleClose}>
            <ArrowLeft size={14} />返回画布
          </Button>
          <span className="h-4 border-l border-border" />
          <Clapperboard size={16} className="shrink-0 text-muted" />
          <h2 className="truncate text-sm font-semibold">{editorTitle}</h2>
          <span className="hidden shrink-0 rounded-md border border-border bg-background px-2 py-0.5 text-xs text-muted lg:inline">
            草稿 {formatTimecode(totalDuration)} · 不入历史
          </span>
        </div>

        <div className="flex shrink-0 items-center gap-1.5">
          <Button
            size="sm"
            variant="ghost"
            isIconOnly
            isDisabled={!canUndo}
            aria-label="撤销"
            onPress={() => void editor.undo()}
          >
            <Undo2 size={15} />
          </Button>
          <Button
            size="sm"
            variant="ghost"
            isIconOnly
            isDisabled={!canRedo}
            aria-label="重做"
            onPress={() => void editor.redo()}
          >
            <Redo2 size={15} />
          </Button>
          <span className="mx-1 h-4 border-l border-border" />

          <Select
            aria-label="导出分辨率"
            className="w-24"
            value={currentDraft.exportSettings.resolution}
            onChange={value => {
              if (value === "1080P" || value === "720P") {
                commitDraft(curr => ({
                  ...curr,
                  exportSettings: { ...curr.exportSettings, resolution: value as ExportResolution },
                }));
              }
            }}
          >
            <Select.Trigger className="h-8 text-xs">
              <Select.Value />
              <Select.Indicator />
            </Select.Trigger>
            <Select.Popover>
              <ListBox>
                <ListBox.Item id="1080P" textValue="1080P">1080P</ListBox.Item>
                <ListBox.Item id="720P" textValue="720P">720P</ListBox.Item>
              </ListBox>
            </Select.Popover>
          </Select>

          <Select
            aria-label="导出帧率"
            className="w-24"
            value={String(currentDraft.exportSettings.fps)}
            onChange={value => {
              const fps = Number(value);
              if (fps === 24 || fps === 25 || fps === 30) {
                commitDraft(curr => ({
                  ...curr,
                  exportSettings: { ...curr.exportSettings, fps: fps as ExportFps },
                }));
              }
            }}
          >
            <Select.Trigger className="h-8 text-xs">
              <Select.Value />
              <Select.Indicator />
            </Select.Trigger>
            <Select.Popover>
              <ListBox>
                <ListBox.Item id="24" textValue="24 fps">24 fps</ListBox.Item>
                <ListBox.Item id="25" textValue="25 fps">25 fps</ListBox.Item>
                <ListBox.Item id="30" textValue="30 fps">30 fps</ListBox.Item>
              </ListBox>
            </Select.Popover>
          </Select>

          <span className="rounded-md border border-border bg-background px-2 py-1 text-xs font-medium text-muted">
            MP4
          </span>

          <Button
            size="sm"
            variant="primary"
            isDisabled={currentDraft.videoClips.length === 0 || exportBusy || exportState.phase === "unconfirmed"}
            aria-label="导出成片到画布"
            onPress={handleExportClick}
          >
            <Download size={14} />{exportBusy ? "导出中…" : "导出成片到画布"}
          </Button>
        </div>
      </header>

      {/* 导出成片状态横幅 */}
      {exportBusy && (
        <div role="status" aria-label="导出成片进度" className="flex shrink-0 items-center justify-between gap-3 border-b border-border bg-surface px-4 py-2 text-xs text-foreground">
          <span>
            {exportState.phase === "submitting"
              ? "正在提交导出成片任务…"
              : exportState.phase === "queued"
                ? `导出任务排队中（${currentDraft.exportSettings.resolution} · ${currentDraft.exportSettings.fps}fps · MP4），不会产生草稿历史`
                : `正在合成成片并导出到画布（${currentDraft.exportSettings.resolution} · ${currentDraft.exportSettings.fps}fps · MP4）…`}
          </span>
          <Button
            size="sm"
            variant="secondary"
            isDisabled={!exportState.jobId || exportState.cancelling}
            aria-label="取消导出"
            onPress={() => void cancelVideoEditorExport(editor, currentEditorId)}
          >
            {exportState.cancelling ? "取消中…" : "取消导出"}
          </Button>
        </div>
      )}
      {problem && (
        <div role="alert" aria-label={problem.label} className="flex shrink-0 items-center justify-between gap-3 border-b border-danger/40 bg-danger/10 px-4 py-2 text-xs text-foreground">
          <div className="flex min-w-0 items-center gap-2">
            <AlertTriangle size={14} className="shrink-0 text-danger" />
            <span className="truncate">{problem.message}</span>
          </div>
          <div className="flex shrink-0 items-center gap-1.5">
            {problem.action && (
              <Button size="sm" variant="primary" onPress={() => void retryVideoEditorExport(editor, currentEditorId)}>
                {problem.action}
              </Button>
            )}
            <Button
              size="sm"
              variant="ghost"
              onPress={() => dismissVideoEditorExport(editor, currentEditorId)}
            >
              关闭
            </Button>
          </div>
        </div>
      )}
      {exportState.phase === "cancelled" && (
        <div role="status" aria-label="导出成片已取消" className="flex shrink-0 items-center justify-between gap-3 border-b border-border bg-surface px-4 py-2 text-xs text-muted">
          <span>导出已取消，未新增视频节点或生成历史。</span>
          <Button size="sm" variant="ghost" onPress={() => dismissVideoEditorExport(editor, currentEditorId)}>关闭</Button>
        </div>
      )}
      {exportState.phase === "succeeded" && (
        <div role="status" aria-label="导出成片完成" className="flex shrink-0 items-center justify-between gap-3 border-b border-border bg-surface px-4 py-2 text-xs text-foreground">
          <span>{exportState.statusMessage || "成片已导出到画布，并收录至「生成历史 → 视频」（合成）。"}</span>
          <div className="flex shrink-0 items-center gap-1.5">
            {exportState.exportedNodeId && (
              <Button size="sm" variant="secondary" aria-label="查看画布成片" onPress={handleViewExportedNode}>
                查看画布成片
              </Button>
            )}
            <Button size="sm" variant="ghost" onPress={() => dismissVideoEditorExport(editor, currentEditorId)}>关闭</Button>
          </div>
        </div>
      )}

      {/* 版本冲突 / 提示横幅 */}
      {status === "conflict" && (
        <div role="alert" className="flex shrink-0 items-center justify-between gap-3 border-b border-danger/40 bg-danger/10 px-4 py-2 text-xs text-foreground">
          <div className="flex items-center gap-2">
            <AlertTriangle size={14} className="shrink-0 text-danger" />
            <span>{saveError || "画布版本冲突，已保留你的本地修改，未覆盖最新保存。"}</span>
          </div>
          {onReloadConflict && (
            <Button size="sm" variant="secondary" onPress={onReloadConflict}>载入最新版本</Button>
          )}
        </div>
      )}
      {notice && (
        <div role="status" className="flex shrink-0 items-center justify-between border-b border-border bg-surface px-4 py-1.5 text-xs text-muted">
          <span>{notice}</span>
          <Button size="sm" variant="ghost" onPress={() => setNotice("")}>关闭</Button>
        </div>
      )}

      {/* 上半工作区：素材池 + 真实播放舞台 + 属性面板 */}
      <div className="grid min-h-0 flex-1 grid-cols-[248px_minmax(0,1fr)_276px] xl:grid-cols-[264px_minmax(0,1fr)_292px]">
        {/* 左栏：已接入素材池 */}
        <aside aria-label="已接入素材" className="flex min-h-0 flex-col border-r border-border bg-surface">
          <div className="flex items-center justify-between border-b border-border px-3 py-2">
            <span className="text-xs font-medium text-muted">已接入素材 ({sources.length})</span>
            <Button
              size="sm"
              variant="secondary"
              aria-label="选材"
              onPress={() => editor.openVideoEditorPicker(currentEditorId)}
            >
              <Plus size={12} />选材
            </Button>
          </div>
          <div className="flex-1 space-y-2 overflow-y-auto p-2.5">
            {sources.map(src => {
              const outdated = replaceableMap.get(src.sourceNodeId);
              return (
                <div key={src.sourceNodeId} className="rounded-xl border border-border bg-background p-2">
                  <div className="flex items-center gap-2">
                    <div className="ws-source-thumb">
                      {src.kind === "video" && src.url && src.mimeType ? <MediaPreview file={{ url: src.url, mimeType: src.mimeType }} name={src.label} output="video" thumbnail /> : src.kind === "video" ? <Film size={16} /> : <AudioLines size={16} />}
                    </div>
                    <div className="min-w-0 flex-1">
                      <div className="truncate text-xs font-medium text-foreground" title={src.label}>{src.label}</div>
                      <div className="mt-0.5 flex items-center gap-1.5 text-[11px] text-muted">
                        {src.ready ? (
                          <span>{src.kind === "video" ? "视频" : "音频"} · v{src.version} · {src.durationSec}s</span>
                        ) : (
                          <span className="rounded border border-dashed border-border px-1 text-[10px]">等待输入</span>
                        )}
                      </div>
                    </div>
                    <Button
                      size="sm"
                      variant="ghost"
                      isIconOnly
                      isDisabled={!src.ready}
                      aria-label={`将 ${src.label} 加入时间轴`}
                      onPress={() => handleAddSourceClip(src)}
                    >
                      <Plus size={14} />
                    </Button>
                  </div>
                  {outdated && (
                    <div className="mt-2">
                      <Button
                        size="sm"
                        variant="secondary"
                        className="w-full text-xs"
                        aria-label={`采用新版本 ${src.label}`}
                        onPress={() => handleAdoptVersion(outdated)}
                      >
                        <RefreshCw size={11} />采用新版本 (v{outdated.version} · {outdated.durationSec}s)
                      </Button>
                    </div>
                  )}
                </div>
              );
            })}
            {!sources.length && (
              <p className="py-6 text-center text-xs text-muted">暂无已接入素材，请点击「选材」或从画布连线接入。</p>
            )}
          </div>
        </aside>

        {/* 中栏：真实视频播放 + 多轨混音 + 实时字幕舞台 */}
        <section aria-label="时间轴预览" className="flex min-h-0 flex-col gap-2 bg-background p-3">
          <div className="relative flex min-h-0 flex-1 items-center justify-center overflow-hidden rounded-xl border border-border bg-black">
            {playback.video && activeVideoSrc ? (
              <video
                ref={videoRef}
                src={activeVideoSrc}
                playsInline
                preload="auto"
                aria-label={`时间轴主预览 ${playback.video.clip.sourceName}`}
                className="max-h-full max-w-full object-contain"
                onLoadedMetadata={event => {
                  if (playback.video) {
                    event.currentTarget.currentTime = playback.video.sourceTimeSec;
                    event.currentTarget.muted = playback.video.clip.muted || playback.video.gain <= 0;
                    event.currentTarget.volume = playback.video.gain;
                    if (playing) void event.currentTarget.play().catch(() => {});
                  }
                }}
              />
            ) : (
              <div className="flex flex-col items-center gap-1 text-center text-xs text-white/80">
                <Film size={24} />
                <span>{currentDraft.videoClips.length ? "正在加载预览媒体…" : "时间轴暂无视频片段，请从左侧接入"}</span>
              </div>
            )}

            {playback.video && (
              <span className="absolute top-2.5 left-2.5 rounded-md bg-black/70 px-2 py-0.5 text-xs text-white">
                {playback.video.clip.sourceName} · v{playback.video.clip.adoptedVersion}
              </span>
            )}

            {playback.subtitles.length > 0 && (
              <div
                aria-label="当前字幕预览"
                className="pointer-events-none absolute right-6 bottom-4 left-6 flex flex-col items-center gap-1"
              >
                {playback.subtitles.map(sub => (
                  <span key={sub.id} className="rounded-md bg-black/75 px-3 py-1 text-center text-sm whitespace-pre-wrap text-white">
                    {sub.text}
                  </span>
                ))}
              </div>
            )}

            {/* 多轨真实音频播放节点 */}
            {currentDraft.audioClips.map(audioClip => (
              <AudioTrackPlayer
                key={audioClip.id}
                files={editor.files}
                clip={audioClip}
                playback={playbackAudioById.get(audioClip.id)}
                playing={playing}
                scrubToken={scrubToken}
              />
            ))}
          </div>

          {/* 播放控制与缩放条 */}
          <div className="flex shrink-0 items-center gap-2 rounded-xl border border-border bg-surface px-3 py-2">
            <Button
              size="sm"
              variant="primary"
              isIconOnly
              aria-label={playing ? "暂停预览" : "播放预览"}
              onPress={() => setPlaying(v => !v)}
            >
              {playing ? <Pause size={14} /> : <Play size={14} />}
            </Button>
            <span className="w-24 shrink-0 text-xs tabular-nums text-foreground">
              {playhead.toFixed(1)}s / {totalDuration.toFixed(1)}s
            </span>
            <Slider
              aria-label="预览播放位置"
              minValue={0}
              maxValue={totalDuration}
              step={0.1}
              value={Math.min(playhead, totalDuration)}
              onChange={val => seekTo(Array.isArray(val) ? val[0] : val)}
              className="min-w-0 flex-1"
            >
              <Slider.Track className="ws-cut-track">
                <Slider.Fill className="ws-cut-fill" />
                <Slider.Thumb className="ws-cut-thumb" />
              </Slider.Track>
            </Slider>
            <div className="flex shrink-0 items-center gap-1">
              <Button size="sm" variant="ghost" isIconOnly aria-label="缩小时间轴" onPress={() => setZoom(z => Math.max(1, Number((z - 0.5).toFixed(1))))}>
                <Minus size={13} />
              </Button>
              <span className="w-10 text-center text-[11px] tabular-nums text-muted">{Math.round(zoom * 100)}%</span>
              <Button size="sm" variant="ghost" isIconOnly aria-label="放大时间轴" onPress={() => setZoom(z => Math.min(4, Number((z + 0.5).toFixed(1))))}>
                <Plus size={13} />
              </Button>
            </div>
            <span className="shrink-0 rounded bg-background px-1.5 py-0.5 text-[11px] text-muted">
              {currentDraft.videoClips.length} 镜头
            </span>
          </div>
        </section>

        {/* 右栏：选中片段属性检查器 */}
        <aside aria-label="片段属性" className="flex min-h-0 flex-col border-l border-border bg-surface">
          <div className="flex items-center justify-between border-b border-border px-3 py-2">
            <span className="text-xs font-medium text-muted">
              {selVideo ? "视频片段属性" : selAudio ? "音轨片段属性" : selSub ? "字幕属性" : "时间轴属性"}
            </span>
            {selected && (
              <Button
                size="sm"
                variant="ghost"
                isIconOnly
                aria-label="仅移除选中片段"
                onPress={handleRemoveSelected}
              >
                <Trash2 size={14} />
              </Button>
            )}
          </div>

          <div className="flex-1 space-y-3 overflow-y-auto p-3 text-xs">
            {selVideo && (
              <div className="space-y-3">
                <div className="font-semibold text-foreground">{selVideo.sourceName}</div>
                <div className="grid grid-cols-2 gap-1.5">
                  <Button
                    size="sm"
                    variant="secondary"
                    aria-label="前移镜头"
                    onPress={() => commitDraft(curr => moveVideoClip(curr, selVideo.id, -1))}
                  >
                    <ChevronLeft size={13} />前移镜头
                  </Button>
                  <Button
                    size="sm"
                    variant="secondary"
                    aria-label="后移镜头"
                    onPress={() => commitDraft(curr => moveVideoClip(curr, selVideo.id, 1))}
                  >
                    后移镜头<ChevronRight size={13} />
                  </Button>
                </div>

                <div className="space-y-1">
                  <div className="flex justify-between text-muted">
                    <span>入点裁剪</span>
                    <span className="tabular-nums">{selVideo.trimStartSec.toFixed(1)}s</span>
                  </div>
                  <Slider
                    aria-label="入点裁剪"
                    minValue={0}
                    maxValue={Math.max(0.2, roundSec(selVideo.trimEndSec - 0.2))}
                    step={0.1}
                    value={selVideo.trimStartSec}
                    onChange={val => {
                      const nextStart = Array.isArray(val) ? val[0] : val;
                      commitDraft(curr => trimVideoClip(curr, selVideo.id, nextStart, selVideo.trimEndSec));
                    }}
                  >
                    <Slider.Track className="ws-cut-track"><Slider.Fill className="ws-cut-fill" /><Slider.Thumb className="ws-cut-thumb" /></Slider.Track>
                  </Slider>
                </div>

                <div className="space-y-1">
                  <div className="flex justify-between text-muted">
                    <span>出点裁剪（净长 {(selVideo.trimEndSec - selVideo.trimStartSec).toFixed(1)}s）</span>
                    <span className="tabular-nums">{selVideo.trimEndSec.toFixed(1)}s</span>
                  </div>
                  <Slider
                    aria-label="出点裁剪"
                    minValue={Math.min(selVideo.sourceDurationSec, roundSec(selVideo.trimStartSec + 0.2))}
                    maxValue={selVideo.sourceDurationSec}
                    step={0.1}
                    value={selVideo.trimEndSec}
                    onChange={val => {
                      const nextEnd = Array.isArray(val) ? val[0] : val;
                      commitDraft(curr => trimVideoClip(curr, selVideo.id, selVideo.trimStartSec, nextEnd));
                    }}
                  >
                    <Slider.Track className="ws-cut-track"><Slider.Fill className="ws-cut-fill" /><Slider.Thumb className="ws-cut-thumb" /></Slider.Track>
                  </Slider>
                </div>

                <div className="space-y-1">
                  <div className="flex items-center justify-between text-muted">
                    <span>原声音量</span>
                    <span className="tabular-nums">{selVideo.muted ? "已静音" : `${selVideo.volume}%`}</span>
                  </div>
                  <div className="flex items-center gap-2">
                    <Button
                      size="sm"
                      variant="ghost"
                      isIconOnly
                      aria-label={selVideo.muted ? "取消静音原声" : "静音原声"}
                      onPress={() => commitDraft(curr => updateVideoClip(curr, selVideo.id, { muted: !selVideo.muted }))}
                    >
                      {selVideo.muted ? <VolumeX size={14} /> : <Volume2 size={14} />}
                    </Button>
                    <Slider
                      aria-label="原声音量"
                      minValue={0}
                      maxValue={100}
                      step={1}
                      value={selVideo.volume}
                      onChange={val => commitDraft(curr => updateVideoClip(curr, selVideo.id, { volume: Array.isArray(val) ? val[0] : val }))}
                      className="flex-1"
                    >
                      <Slider.Track className="ws-cut-track"><Slider.Fill className="ws-cut-fill" /><Slider.Thumb className="ws-cut-thumb" /></Slider.Track>
                    </Slider>
                  </div>
                </div>

                <Button
                  size="sm"
                  variant="secondary"
                  className="w-full"
                  aria-label="在播放头分割"
                  onPress={handleSplitSelected}
                >
                  <Scissors size={13} />在播放头分割片段
                </Button>
              </div>
            )}

            {selAudio && (
              <div className="space-y-3">
                <div className="font-semibold text-foreground">{selAudio.name}</div>
                <Select
                  aria-label="音轨归属"
                  value={selAudio.trackId}
                  onChange={value => {
                    if (typeof value === "string") {
                      commitDraft(curr => updateAudioClip(curr, selAudio.id, { trackId: value }));
                    }
                  }}
                >
                  <Select.Trigger className="h-8 text-xs">
                    <Select.Value />
                    <Select.Indicator />
                  </Select.Trigger>
                  <Select.Popover>
                    <ListBox>
                      {currentDraft.audioTracks.map(track => (
                        <ListBox.Item key={track.id} id={track.id} textValue={track.name}>{track.name}</ListBox.Item>
                      ))}
                    </ListBox>
                  </Select.Popover>
                </Select>

                <div className="space-y-1.5 rounded-lg border border-border bg-background p-2">
                  {selAudioIsBgm ? (
                    <div className="text-[11px] text-muted">
                      背景音乐始终独立，不跟随镜头移动
                    </div>
                  ) : (
                    <>
                      <div className="text-[11px] text-muted">
                        {selAudio.linkedClipId
                          ? "已关联镜头：移动镜头时同步平移"
                          : "独立音轨：固定在时间轴位置，不随镜头移动"}
                      </div>
                      <Button
                        size="sm"
                        variant="secondary"
                        className="w-full"
                        aria-label={selAudio.linkedClipId ? "解除镜头关联" : "关联到镜头"}
                        isDisabled={!selAudio.linkedClipId && currentDraft.videoClips.length === 0}
                        onPress={() => commitDraft(curr => linkAudioClip(
                          curr,
                          selAudio.id,
                          selAudio.linkedClipId ? undefined : curr.videoClips[0]?.id,
                        ))}
                      >
                        {selAudio.linkedClipId ? <><Link2Off size={13} />解除镜头关联</> : <><Link2 size={13} />关联到镜头</>}
                      </Button>
                      {selAudio.linkedClipId && currentDraft.videoClips.length > 1 && (
                        <Select
                          aria-label="选择关联镜头"
                          value={selAudio.linkedClipId}
                          onChange={value => {
                            if (typeof value === "string") {
                              commitDraft(curr => linkAudioClip(curr, selAudio.id, value));
                            }
                          }}
                        >
                          <Select.Trigger className="h-8 text-xs">
                            <Select.Value />
                            <Select.Indicator />
                          </Select.Trigger>
                          <Select.Popover>
                            <ListBox>
                              {currentDraft.videoClips.map(vc => (
                                <ListBox.Item key={vc.id} id={vc.id} textValue={vc.sourceName}>{vc.sourceName}</ListBox.Item>
                              ))}
                            </ListBox>
                          </Select.Popover>
                        </Select>
                      )}
                    </>
                  )}
                </div>

                <TextField
                  aria-label="音轨起点（秒）"
                  value={String(selAudio.startTimeSec)}
                  onChange={val => {
                    const num = Number(val);
                    if (Number.isFinite(num) && num >= 0) {
                      commitDraft(curr => updateAudioClip(curr, selAudio.id, { startTimeSec: num }));
                    }
                  }}
                >
                  <span className="text-muted">起点时间（秒）</span>
                  <Input className="h-8 text-xs" />
                </TextField>

                <div className="space-y-1">
                  <div className="flex items-center justify-between text-muted">
                    <span>音量</span>
                    <span className="tabular-nums">{selAudio.muted ? "已静音" : `${selAudio.volume}%`}</span>
                  </div>
                  <div className="flex items-center gap-2">
                    <Button
                      size="sm"
                      variant="ghost"
                      isIconOnly
                      aria-label={selAudio.muted ? "取消音轨静音" : "音轨静音"}
                      onPress={() => commitDraft(curr => updateAudioClip(curr, selAudio.id, { muted: !selAudio.muted }))}
                    >
                      {selAudio.muted ? <VolumeX size={14} /> : <Volume2 size={14} />}
                    </Button>
                    <Slider
                      aria-label="音轨音量"
                      minValue={0}
                      maxValue={100}
                      step={1}
                      value={selAudio.volume}
                      onChange={val => commitDraft(curr => updateAudioClip(curr, selAudio.id, { volume: Array.isArray(val) ? val[0] : val }))}
                      className="flex-1"
                    >
                      <Slider.Track className="ws-cut-track"><Slider.Fill className="ws-cut-fill" /><Slider.Thumb className="ws-cut-thumb" /></Slider.Track>
                    </Slider>
                  </div>
                </div>

                <div className="grid grid-cols-2 gap-2">
                  <div className="space-y-1">
                    <div className="flex justify-between text-muted">
                      <span>淡入</span>
                      <span className="tabular-nums">{selAudio.fadeInSec.toFixed(1)}s</span>
                    </div>
                    <Slider
                      aria-label="音频淡入"
                      minValue={0}
                      maxValue={Math.min(5, selAudio.durationSec)}
                      step={0.1}
                      value={selAudio.fadeInSec}
                      onChange={val => commitDraft(curr => updateAudioClip(curr, selAudio.id, { fadeInSec: Array.isArray(val) ? val[0] : val }))}
                    >
                      <Slider.Track className="ws-cut-track"><Slider.Fill className="ws-cut-fill" /><Slider.Thumb className="ws-cut-thumb" /></Slider.Track>
                    </Slider>
                  </div>
                  <div className="space-y-1">
                    <div className="flex justify-between text-muted">
                      <span>淡出</span>
                      <span className="tabular-nums">{selAudio.fadeOutSec.toFixed(1)}s</span>
                    </div>
                    <Slider
                      aria-label="音频淡出"
                      minValue={0}
                      maxValue={Math.min(5, selAudio.durationSec)}
                      step={0.1}
                      value={selAudio.fadeOutSec}
                      onChange={val => commitDraft(curr => updateAudioClip(curr, selAudio.id, { fadeOutSec: Array.isArray(val) ? val[0] : val }))}
                    >
                      <Slider.Track className="ws-cut-track"><Slider.Fill className="ws-cut-fill" /><Slider.Thumb className="ws-cut-thumb" /></Slider.Track>
                    </Slider>
                  </div>
                </div>
              </div>
            )}

            {selSub && (
              <div className="space-y-3">
                <div className="font-semibold text-foreground">字幕内容</div>
                <TextField
                  aria-label="字幕文字"
                  value={selSub.text}
                  onChange={text => commitDraft(curr => updateSubtitle(curr, selSub.id, { text }))}
                >
                  <TextArea rows={3} placeholder="输入字幕内容…" />
                </TextField>
                <div className="grid grid-cols-2 gap-2">
                  <TextField
                    aria-label="字幕起点（秒）"
                    value={String(selSub.startTimeSec)}
                    onChange={val => {
                      const num = Number(val);
                      if (Number.isFinite(num) && num >= 0) {
                        commitDraft(curr => updateSubtitle(curr, selSub.id, { startTimeSec: num }));
                      }
                    }}
                  >
                    <span className="text-muted">起点（秒）</span>
                    <Input className="h-8 text-xs" />
                  </TextField>
                  <TextField
                    aria-label="字幕时长（秒）"
                    value={String(selSub.durationSec)}
                    onChange={val => {
                      const num = Number(val);
                      if (Number.isFinite(num) && num > 0) {
                        commitDraft(curr => updateSubtitle(curr, selSub.id, { durationSec: num }));
                      }
                    }}
                  >
                    <span className="text-muted">时长（秒）</span>
                    <Input className="h-8 text-xs" />
                  </TextField>
                </div>
                <Button
                  size="sm"
                  variant="secondary"
                  className="w-full"
                  aria-label={selSub.linkedClipId ? "解除字幕镜头关联" : "关联字幕到镜头"}
                  isDisabled={!selSub.linkedClipId && currentDraft.videoClips.length === 0}
                  onPress={() => commitDraft(curr => linkSubtitle(
                    curr,
                    selSub.id,
                    selSub.linkedClipId ? undefined : curr.videoClips[0]?.id,
                  ))}
                >
                  {selSub.linkedClipId ? <><Link2Off size={13} />解除镜头关联</> : <><Link2 size={13} />关联到镜头</>}
                </Button>
              </div>
            )}

            {!selected && (
              <p className="py-6 text-center text-muted">在下方时间轴选中视频、音轨或字幕片段以编辑属性。</p>
            )}
            {assistant && <section className="ws-polish">
              <h3>助手接续精修</h3>
              <p>回到画布后，在对话中说明要调整的镜头、音量或字幕。</p>
              <Button fullWidth size="sm" variant="secondary" onPress={() => { handleClose(); assistant.openConversation(); }}>去对话填写需求</Button>
            </section>}
          </div>
        </aside>
      </div>

      {/* 下半区：多轨时间轴 */}
      <section aria-label="多轨时间轴" className="flex h-[256px] shrink-0 flex-col border-t border-border bg-surface">
        <div className="flex h-9 shrink-0 items-center justify-between gap-2 border-b border-border px-3">
          <span className="truncate text-xs text-muted">
            点击时间尺定位播放头 · 移动镜头时原声及关联对白、音效、字幕同步平移，未关联背景音乐保持原位
          </span>
          <div className="flex shrink-0 items-center gap-1.5">
            {selVideo && (
              <Button size="sm" variant="secondary" onPress={handleSplitSelected}>
                <Scissors size={12} />分割
              </Button>
            )}
            <Button
              size="sm"
              variant="secondary"
              aria-label="添加字幕"
              onPress={() => {
                let newId = "";
                commitDraft(curr => {
                  const next = addSubtitle(curr, {
                    text: "新字幕",
                    startTimeSec: playhead,
                    durationSec: 2.5,
                    linkedClipId: playback.video?.clip.id,
                  });
                  newId = next.subtitles.at(-1)?.id ?? "";
                  return next;
                });
                if (newId) setSelected({ kind: "subtitle", id: newId });
              }}
            >
              <Captions size={12} />添加字幕
            </Button>
            <Button
              size="sm"
              variant="secondary"
              aria-label="导入字幕"
              onPress={() => subtitleInputRef.current?.click()}
            >
              <Upload size={12} />导入字幕
            </Button>
            <input ref={subtitleInputRef} hidden type="file" accept=".srt,.vtt" aria-label="选择字幕文件" onChange={e => void handleSubtitleFileChange(e)} />
            <Button
              size="sm"
              variant="secondary"
              aria-label="添加音轨"
              onPress={() => commitDraft(curr => addAudioTrack(curr, `A${curr.audioTracks.length + 1} 扩展音轨`, "sfx"))}
            >
              <Plus size={12} />添加音轨
            </Button>
          </div>
        </div>

        <div className="min-h-0 flex-1 overflow-auto">
          <div style={{ minWidth: `${Math.round(zoom * 100)}%` }}>
            {/* 时间尺 */}
            <div className="flex h-7 border-b border-border bg-background/70">
              <div className="flex w-32 shrink-0 items-center border-r border-border px-2 text-[11px] font-medium text-muted">
                时间尺
              </div>
              <div
                className="relative flex-1 cursor-pointer select-none"
                onPointerDown={e => {
                  const rect = e.currentTarget.getBoundingClientRect();
                  const ratio = Math.max(0, Math.min(1, (e.clientX - rect.left) / Math.max(1, rect.width)));
                  seekTo(ratio * totalDuration);
                }}
              >
                {rulerTicks.map(sec => {
                  const alignClass = sec === 0
                    ? "translate-x-0 pl-1"
                    : sec >= totalDuration
                      ? "-translate-x-full pr-1"
                      : "-translate-x-1/2";
                  return (
                    <span
                      key={sec}
                      style={{ left: pct(sec) }}
                      className={`absolute top-1 text-[10px] tabular-nums text-muted ${alignClass}`}
                    >
                      {sec}s
                    </span>
                  );
                })}
                <div className="pointer-events-none absolute top-0 bottom-0 w-0.5 bg-foreground" style={{ left: pct(playhead) }} />
              </div>
            </div>

            {/* V1 主视频轨 */}
            <div className="flex h-11 border-b border-border">
              <div className="flex w-32 shrink-0 items-center gap-1.5 border-r border-border px-2 text-xs font-medium text-foreground">
                <Film size={13} className="shrink-0 text-muted" />
                <span className="truncate">V1 主视频</span>
              </div>
              <div className="relative flex-1 bg-background/40">
                <div className="pointer-events-none absolute top-0 bottom-0 z-10 w-0.5 bg-foreground/70" style={{ left: pct(playhead) }} />
                {currentDraft.videoClips.map(clip => {
                  const start = clipStarts.get(clip.id) ?? 0;
                  const len = Math.max(0.2, clip.trimEndSec - clip.trimStartSec);
                  const isSel = selected?.kind === "video" && selected.id === clip.id;
                  return (
                    <Button
                      key={clip.id}
                      variant="ghost"
                      aria-label={`视频片段 ${clip.sourceName}`}
                      style={{ left: pct(start), width: pct(len) }}
                      className={`absolute top-1 bottom-1 flex h-auto min-w-6 flex-col items-start justify-center gap-0.5 overflow-hidden rounded-lg border px-2 py-0 text-left leading-none ${
                        isSel ? "border-foreground bg-default ring-1 ring-foreground" : "border-border bg-surface"
                      }`}
                      onPress={() => setSelected({ kind: "video", id: clip.id })}
                    >
                      <span className="w-full truncate text-[11px] font-medium leading-tight text-foreground">{clip.sourceName}</span>
                      <span className="w-full truncate text-[10px] leading-tight tabular-nums text-muted">
                        {clip.trimStartSec.toFixed(1)}–{clip.trimEndSec.toFixed(1)}s{clip.muted ? " · 静音" : ""}
                      </span>
                    </Button>
                  );
                })}
              </div>
            </div>

            {/* 多条音轨 */}
            {currentDraft.audioTracks.map(track => {
              const clipsOnTrack = currentDraft.audioClips.filter(a => a.trackId === track.id);
              const isCustom = !DEFAULT_AUDIO_TRACKS.some(def => def.id === track.id);
              return (
                <div key={track.id} className="flex h-9 border-b border-border">
                  <div className="flex w-32 shrink-0 items-center justify-between gap-1 border-r border-border px-2 text-xs text-foreground">
                    <span className="flex min-w-0 items-center gap-1.5">
                      <AudioLines size={12} className="shrink-0 text-muted" />
                      <span className="truncate">{track.name}</span>
                    </span>
                    {isCustom && (
                      <Button
                        size="sm"
                        variant="ghost"
                        isIconOnly
                        aria-label={`删除音轨 ${track.name}`}
                        className="size-6 min-w-0"
                        onPress={() => commitDraft(curr => removeAudioTrack(curr, track.id))}
                      >
                        <Trash2 size={11} />
                      </Button>
                    )}
                  </div>
                  <div className="relative flex-1 bg-background/30">
                    <div className="pointer-events-none absolute top-0 bottom-0 z-10 w-0.5 bg-foreground/70" style={{ left: pct(playhead) }} />
                    {clipsOnTrack.map(audio => {
                      const isSel = selected?.kind === "audio" && selected.id === audio.id;
                      return (
                        <Button
                          key={audio.id}
                          variant="ghost"
                          aria-label={`音轨片段 ${audio.name}`}
                          style={{ left: pct(audio.startTimeSec), width: pct(audio.durationSec) }}
                          className={`absolute top-1 bottom-1 flex h-auto min-w-6 items-center gap-1 overflow-hidden rounded-lg border px-2 py-0.5 text-left ${
                            isSel ? "border-foreground bg-default ring-1 ring-foreground" : "border-border bg-surface"
                          }`}
                          onPress={() => setSelected({ kind: "audio", id: audio.id })}
                        >
                          {audio.linkedClipId && <Link2 size={11} className="shrink-0 text-foreground" />}
                          <span className="truncate text-[11px] text-foreground">
                            {audio.name} · {audio.startTimeSec.toFixed(1)}s{audio.muted ? " · 静音" : ""}
                          </span>
                        </Button>
                      );
                    })}
                  </div>
                </div>
              );
            })}

            {/* T1 字幕轨 */}
            <div className="flex h-9 border-b border-border">
              <div className="flex w-32 shrink-0 items-center gap-1.5 border-r border-border px-2 text-xs text-foreground">
                <Captions size={13} className="shrink-0 text-muted" />
                <span className="truncate">T1 字幕</span>
              </div>
              <div className="relative flex-1 bg-background/20">
                <div className="pointer-events-none absolute top-0 bottom-0 z-10 w-0.5 bg-foreground/70" style={{ left: pct(playhead) }} />
                {currentDraft.subtitles.map(sub => {
                  const isSel = selected?.kind === "subtitle" && selected.id === sub.id;
                  return (
                    <Button
                      key={sub.id}
                      variant="ghost"
                      aria-label={`字幕 ${sub.text}`}
                      style={{ left: pct(sub.startTimeSec), width: pct(sub.durationSec) }}
                      className={`absolute top-1 bottom-1 flex h-auto min-w-6 items-center gap-1 overflow-hidden rounded-lg border px-2 py-0.5 text-left ${
                        isSel ? "border-foreground bg-default ring-1 ring-foreground" : "border-border bg-surface"
                      }`}
                      onPress={() => setSelected({ kind: "subtitle", id: sub.id })}
                    >
                      {sub.linkedClipId && <Link2 size={11} className="shrink-0 text-foreground" />}
                      <span className="truncate text-[11px] text-foreground">{sub.text || "（空字幕）"}</span>
                    </Button>
                  );
                })}
              </div>
            </div>
          </div>
        </div>
      </section>
    </div>
  );
}
