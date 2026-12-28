import type { CanvasDocument, CanvasNode } from "./files";
import { activeCandidateIndex, getNodeOutputMedia } from "./connections";
import { kind, label } from "./node";

export type ExportResolution = "1080P" | "720P";
export type ExportFps = 24 | 25 | 30;
export type ExportFormat = "mp4";

export type ExportSettings = {
  resolution: ExportResolution;
  fps: ExportFps;
  format: ExportFormat;
};

export type AudioTrackKind = "voice" | "bgm" | "sfx";

export type AudioTrackMeta = {
  id: string;
  name: string;
  kind: AudioTrackKind;
};

export type VideoClip = {
  id: string;
  sourceNodeId: string;
  sourceName: string;
  adoptedVersion: number;
  adoptedOutputUrl?: string;
  adoptedMimeType?: string;
  adoptedAssetId?: string;
  trimStartSec: number;
  trimEndSec: number;
  sourceDurationSec: number;
  volume: number;
  muted: boolean;
};

export type AudioClip = {
  id: string;
  trackId: string;
  sourceNodeId?: string;
  name: string;
  url?: string;
  mimeType?: string;
  assetId?: string;
  adoptedVersion?: number;
  adoptedOutputUrl?: string;
  linkedClipId?: string;
  offsetFromLinkedSec: number;
  startTimeSec: number;
  durationSec: number;
  volume: number;
  fadeInSec: number;
  fadeOutSec: number;
  muted: boolean;
};

export type SubtitleItem = {
  id: string;
  text: string;
  linkedClipId?: string;
  offsetFromLinkedSec: number;
  startTimeSec: number;
  durationSec: number;
};

export type VideoEditorDraft = {
  videoClips: VideoClip[];
  audioClips: AudioClip[];
  subtitles: SubtitleItem[];
  audioTracks: AudioTrackMeta[];
  exportSettings: ExportSettings;
  draftInitialized?: boolean;
};

export type ConnectedEditorSource = {
  edgeId?: string;
  sourceNodeId: string;
  label: string;
  kind: "video" | "audio";
  ready: boolean;
  version: number;
  url?: string;
  mimeType?: string;
  assetId?: string;
  durationSec: number;
};

export type PlaybackVideoState = {
  clip: VideoClip;
  clipStartSec: number;
  clipDurationSec: number;
  sourceTimeSec: number;
  gain: number;
};

export type PlaybackAudioState = {
  clip: AudioClip;
  clipLocalTimeSec: number;
  gain: number;
};

export type PlaybackSnapshot = {
  video: PlaybackVideoState | null;
  audios: PlaybackAudioState[];
  subtitles: SubtitleItem[];
};

export const DEFAULT_EXPORT_SETTINGS: ExportSettings = {
  resolution: "1080P",
  fps: 24,
  format: "mp4",
};

export const DEFAULT_AUDIO_TRACKS: AudioTrackMeta[] = [
  { id: "voice", name: "A1 配音/对白", kind: "voice" },
  { id: "bgm", name: "A2 背景音乐", kind: "bgm" },
  { id: "sfx", name: "A3 音效", kind: "sfx" },
];

const DEFAULT_MEDIA_DURATION_SEC = 5;
const MIN_CLIP_DURATION_SEC = 0.2;

export function roundSec(value: number): number {
  if (!Number.isFinite(value)) return 0;
  return Math.round(value * 1000) / 1000;
}

export function clamp(value: number, min: number, max: number): number {
  if (!Number.isFinite(value)) return min;
  return Math.min(max, Math.max(min, value));
}

export function formatTimecode(seconds: number): string {
  const safe = Math.max(0, Number.isFinite(seconds) ? seconds : 0);
  const mins = Math.floor(safe / 60);
  const secs = Math.floor(safe % 60);
  return `${mins}:${secs.toString().padStart(2, "0")}`;
}

export function sourceVersionOf(node: CanvasNode): number {
  const explicit = node.data?.version;
  if (typeof explicit === "number" && Number.isFinite(explicit) && explicit >= 1) {
    return Math.floor(explicit);
  }
  const output = kind(node)?.output;
  if (output === "video" || output === "audio") {
    const idx = activeCandidateIndex(node, output);
    if (idx >= 0) return idx + 1;
  }
  return 1;
}

export function sourceDurationOf(node: CanvasNode): number {
  const media = getNodeOutputMedia(node);
  if (media && typeof media.durationMs === "number" && Number.isFinite(media.durationMs) && media.durationMs > 0) {
    return roundSec(media.durationMs / 1000);
  }
  const dataDuration = node.data?.duration;
  if (typeof dataDuration === "number" && Number.isFinite(dataDuration) && dataDuration > 0) {
    return roundSec(dataDuration);
  }
  return DEFAULT_MEDIA_DURATION_SEC;
}

export function connectedEditorSources(doc: CanvasDocument, editorId: string): ConnectedEditorSource[] {
  const editor = doc.nodes.find(node => node.id === editorId && node.type === "videoEditorNode");
  if (!editor) return [];
  const byId = new Map(doc.nodes.map(node => [node.id, node]));
  const seen = new Set<string>();
  const items: ConnectedEditorSource[] = [];
  for (const edge of doc.edges) {
    if (edge.target !== editorId || seen.has(edge.source)) continue;
    const source = byId.get(edge.source);
    if (!source) continue;
    const output = kind(source)?.output;
    if (output !== "video" && output !== "audio") continue;
    seen.add(edge.source);
    const media = getNodeOutputMedia(source);
    items.push({
      edgeId: edge.id,
      sourceNodeId: source.id,
      label: label(source),
      kind: output,
      ready: !!media,
      version: sourceVersionOf(source),
      url: media?.url,
      mimeType: media?.mimeType,
      assetId: media?.assetId,
      durationSec: sourceDurationOf(source),
    });
  }
  return items;
}

function parseExportSettings(raw: unknown): ExportSettings {
  if (!raw || typeof raw !== "object") return { ...DEFAULT_EXPORT_SETTINGS };
  const record = raw as Record<string, unknown>;
  const resolution: ExportResolution = record.resolution === "720P" ? "720P" : "1080P";
  const fps: ExportFps = record.fps === 25 || record.fps === 30 ? record.fps : 24;
  return { resolution, fps, format: "mp4" };
}

function parseAudioTracks(raw: unknown): AudioTrackMeta[] {
  if (!Array.isArray(raw) || raw.length === 0) {
    return DEFAULT_AUDIO_TRACKS.map(track => ({ ...track }));
  }
  const result: AudioTrackMeta[] = [];
  const seen = new Set<string>();
  for (const item of raw) {
    if (!item || typeof item !== "object") continue;
    const rec = item as Record<string, unknown>;
    if (typeof rec.id !== "string" || !rec.id.trim() || seen.has(rec.id)) continue;
    seen.add(rec.id);
    const trackKind: AudioTrackKind = rec.kind === "bgm" || rec.kind === "sfx" ? rec.kind : "voice";
    const name = typeof rec.name === "string" && rec.name.trim() ? rec.name.trim() : rec.id;
    result.push({ id: rec.id, name, kind: trackKind });
  }
  for (const def of DEFAULT_AUDIO_TRACKS) {
    if (def.kind !== "bgm" && !seen.has(def.id)) result.push({ ...def });
  }
  return result;
}

// 只修改新建的轨道数组，保留助手已保存的轨道 ID 和用途。
function ensureBackgroundTrack(tracks: AudioTrackMeta[]): string {
  const existing = tracks.find(track => track.kind === "bgm");
  if (existing) return existing.id;
  let id = "bgm";
  for (let n = 2; tracks.some(track => track.id === id); n++) id = `bgm-${n}`;
  tracks.push({ id, kind: "bgm", name: "背景音乐" });
  return id;
}

function normalizeVideoClip(raw: unknown, index: number): VideoClip | null {
  if (!raw || typeof raw !== "object") return null;
  const rec = raw as Record<string, unknown>;
  if (typeof rec.sourceNodeId !== "string" || !rec.sourceNodeId) return null;
  const sourceDurationSec = typeof rec.sourceDurationSec === "number" && rec.sourceDurationSec > 0
    ? roundSec(rec.sourceDurationSec)
    : DEFAULT_MEDIA_DURATION_SEC;
  const trimStartSec = clamp(typeof rec.trimStartSec === "number" ? rec.trimStartSec : 0, 0, Math.max(0, sourceDurationSec - MIN_CLIP_DURATION_SEC));
  const rawEnd = typeof rec.trimEndSec === "number" ? rec.trimEndSec : sourceDurationSec;
  const trimEndSec = clamp(rawEnd, Math.min(sourceDurationSec, trimStartSec + MIN_CLIP_DURATION_SEC), sourceDurationSec);
  const adoptedOutputUrl = typeof rec.adoptedOutputUrl === "string" ? rec.adoptedOutputUrl : undefined;
  return {
    id: typeof rec.id === "string" && rec.id ? rec.id : `vc-${index + 1}`,
    sourceNodeId: rec.sourceNodeId,
    sourceName: typeof rec.sourceName === "string" && rec.sourceName ? rec.sourceName : rec.sourceNodeId,
    adoptedVersion: typeof rec.adoptedVersion === "number" && rec.adoptedVersion >= 1 ? Math.floor(rec.adoptedVersion) : 1,
    ...(adoptedOutputUrl ? { adoptedOutputUrl } : {}),
    ...(typeof rec.adoptedMimeType === "string" ? { adoptedMimeType: rec.adoptedMimeType } : {}),
    ...(typeof rec.adoptedAssetId === "string" ? { adoptedAssetId: rec.adoptedAssetId } : {}),
    trimStartSec: roundSec(trimStartSec),
    trimEndSec: roundSec(trimEndSec),
    sourceDurationSec,
    volume: clamp(typeof rec.volume === "number" ? rec.volume : 100, 0, 100),
    muted: rec.muted === true,
  };
}

function normalizeAudioClip(raw: unknown, index: number): AudioClip | null {
  if (!raw || typeof raw !== "object") return null;
  const rec = raw as Record<string, unknown>;
  const trackId = typeof rec.trackId === "string" && rec.trackId ? rec.trackId : "voice";
  const durationSec = typeof rec.durationSec === "number" && rec.durationSec > 0 ? roundSec(rec.durationSec) : DEFAULT_MEDIA_DURATION_SEC;
  const url = typeof rec.url === "string" ? rec.url : typeof rec.adoptedOutputUrl === "string" ? rec.adoptedOutputUrl : undefined;
  return {
    id: typeof rec.id === "string" && rec.id ? rec.id : `ac-${index + 1}`,
    trackId,
    ...(typeof rec.sourceNodeId === "string" && rec.sourceNodeId ? { sourceNodeId: rec.sourceNodeId } : {}),
    name: typeof rec.name === "string" && rec.name ? rec.name : `音轨 ${index + 1}`,
    ...(url ? { url } : {}),
    ...(typeof rec.mimeType === "string" ? { mimeType: rec.mimeType } : {}),
    ...(typeof rec.assetId === "string" ? { assetId: rec.assetId } : {}),
    ...(typeof rec.adoptedVersion === "number" && rec.adoptedVersion >= 1 ? { adoptedVersion: Math.floor(rec.adoptedVersion) } : {}),
    ...(typeof rec.adoptedOutputUrl === "string" ? { adoptedOutputUrl: rec.adoptedOutputUrl } : url ? { adoptedOutputUrl: url } : {}),
    ...(typeof rec.linkedClipId === "string" && rec.linkedClipId ? { linkedClipId: rec.linkedClipId } : {}),
    offsetFromLinkedSec: roundSec(typeof rec.offsetFromLinkedSec === "number" ? rec.offsetFromLinkedSec : 0),
    startTimeSec: roundSec(Math.max(0, typeof rec.startTimeSec === "number" ? rec.startTimeSec : 0)),
    durationSec,
    volume: clamp(typeof rec.volume === "number" ? rec.volume : 100, 0, 100),
    fadeInSec: roundSec(clamp(typeof rec.fadeInSec === "number" ? rec.fadeInSec : 0, 0, durationSec)),
    fadeOutSec: roundSec(clamp(typeof rec.fadeOutSec === "number" ? rec.fadeOutSec : 0, 0, durationSec)),
    muted: rec.muted === true,
  };
}

function normalizeSubtitle(raw: unknown, index: number): SubtitleItem | null {
  if (!raw || typeof raw !== "object") return null;
  const rec = raw as Record<string, unknown>;
  const durationSec = typeof rec.durationSec === "number" && rec.durationSec > 0 ? roundSec(rec.durationSec) : 2;
  return {
    id: typeof rec.id === "string" && rec.id ? rec.id : `sub-${index + 1}`,
    text: typeof rec.text === "string" ? rec.text : "",
    ...(typeof rec.linkedClipId === "string" && rec.linkedClipId ? { linkedClipId: rec.linkedClipId } : {}),
    offsetFromLinkedSec: roundSec(typeof rec.offsetFromLinkedSec === "number" ? rec.offsetFromLinkedSec : 0),
    startTimeSec: roundSec(Math.max(0, typeof rec.startTimeSec === "number" ? rec.startTimeSec : 0)),
    durationSec,
  };
}

export function createVideoClipFromSource(source: ConnectedEditorSource, name?: string): VideoClip {
  const durationSec = Math.max(MIN_CLIP_DURATION_SEC, roundSec(source.durationSec || DEFAULT_MEDIA_DURATION_SEC));
  return {
    id: `vc-${crypto.randomUUID().slice(0, 8)}`,
    sourceNodeId: source.sourceNodeId,
    sourceName: name?.trim() || source.label,
    adoptedVersion: source.version,
    ...(source.url ? { adoptedOutputUrl: source.url } : {}),
    ...(source.mimeType ? { adoptedMimeType: source.mimeType } : {}),
    ...(source.assetId ? { adoptedAssetId: source.assetId } : {}),
    trimStartSec: 0,
    trimEndSec: durationSec,
    sourceDurationSec: durationSec,
    volume: 100,
    muted: false,
  };
}

export function createAudioClipFromSource(
  source: ConnectedEditorSource,
  options?: { trackId?: string; startTimeSec?: number; linkedClipId?: string; offsetFromLinkedSec?: number; name?: string },
): AudioClip {
  const durationSec = Math.max(MIN_CLIP_DURATION_SEC, roundSec(source.durationSec || DEFAULT_MEDIA_DURATION_SEC));
  return {
    id: `ac-${crypto.randomUUID().slice(0, 8)}`,
    trackId: options?.trackId ?? "bgm",
    sourceNodeId: source.sourceNodeId,
    name: options?.name?.trim() || source.label,
    ...(source.url ? { url: source.url, adoptedOutputUrl: source.url } : {}),
    ...(source.mimeType ? { mimeType: source.mimeType } : {}),
    ...(source.assetId ? { assetId: source.assetId } : {}),
    adoptedVersion: source.version,
    ...(options?.linkedClipId ? { linkedClipId: options.linkedClipId } : {}),
    offsetFromLinkedSec: roundSec(options?.offsetFromLinkedSec ?? 0),
    startTimeSec: roundSec(Math.max(0, options?.startTimeSec ?? 0)),
    durationSec,
    volume: 100,
    fadeInSec: 0,
    fadeOutSec: 0,
    muted: false,
  };
}

export function readEditorDraft(node: CanvasNode, doc?: CanvasDocument): VideoEditorDraft {
  const data = node.data ?? {};
  const audioTracks = parseAudioTracks(data.audioTracks);
  const exportSettings = parseExportSettings(data.exportSettings);
  const rawVideos = Array.isArray(data.videoClips) ? data.videoClips : [];
  const rawAudios = Array.isArray(data.audioClips) ? data.audioClips : [];
  const rawSubs = Array.isArray(data.subtitles) ? data.subtitles : [];
  const videoClips = rawVideos.map(normalizeVideoClip).filter((item): item is VideoClip => item !== null);
  const audioClips = rawAudios.map(normalizeAudioClip).filter((item): item is AudioClip => item !== null);
  const subtitles = rawSubs.map(normalizeSubtitle).filter((item): item is SubtitleItem => item !== null);
  const draftInitialized = data.draftInitialized === true || videoClips.length > 0 || audioClips.length > 0 || subtitles.length > 0;

  if (!draftInitialized && doc) {
    const sources = connectedEditorSources(doc, node.id);
    const autoVideos: VideoClip[] = [];
    const autoAudios: AudioClip[] = [];
    for (const src of sources) {
      if (!src.ready) continue;
      if (src.kind === "video") {
        autoVideos.push({
          ...createVideoClipFromSource(src),
          id: `vc-init-${src.sourceNodeId}`,
        });
      } else {
        autoAudios.push({
          ...createAudioClipFromSource(src, { trackId: ensureBackgroundTrack(audioTracks), startTimeSec: 0 }),
          id: `ac-init-${src.sourceNodeId}`,
        });
      }
    }
    return syncLinkedTimes({
      videoClips: autoVideos,
      audioClips: autoAudios,
      subtitles: [],
      audioTracks,
      exportSettings,
      draftInitialized: false,
    });
  }

  return syncLinkedTimes({
    videoClips,
    audioClips,
    subtitles,
    audioTracks,
    exportSettings,
    draftInitialized,
  });
}

export function writeEditorDraft(doc: CanvasDocument, editorId: string, draft: VideoEditorDraft): CanvasDocument {
  const synced = syncLinkedTimes({ ...draft, draftInitialized: true });
  return {
    ...doc,
    nodes: doc.nodes.map(node => node.id === editorId && node.type === "videoEditorNode"
      ? {
        ...node,
        data: {
          ...node.data,
          videoClips: synced.videoClips,
          audioClips: synced.audioClips,
          subtitles: synced.subtitles,
          audioTracks: synced.audioTracks,
          exportSettings: synced.exportSettings,
          draftInitialized: true,
        },
      }
      : node),
  };
}

export function computeClipStarts(clips: VideoClip[]): Map<string, number> {
  const map = new Map<string, number>();
  let cursor = 0;
  for (const clip of clips) {
    map.set(clip.id, roundSec(cursor));
    cursor += Math.max(MIN_CLIP_DURATION_SEC, clip.trimEndSec - clip.trimStartSec);
  }
  return map;
}

export function computeDraftDuration(draft: VideoEditorDraft): number {
  let maxEnd = 0;
  let videoCursor = 0;
  for (const clip of draft.videoClips) {
    videoCursor += Math.max(MIN_CLIP_DURATION_SEC, clip.trimEndSec - clip.trimStartSec);
  }
  maxEnd = Math.max(maxEnd, videoCursor);
  for (const audio of draft.audioClips) {
    maxEnd = Math.max(maxEnd, audio.startTimeSec + audio.durationSec);
  }
  for (const sub of draft.subtitles) {
    maxEnd = Math.max(maxEnd, sub.startTimeSec + sub.durationSec);
  }
  return roundSec(maxEnd);
}

function isBgmTrack(tracks: AudioTrackMeta[], trackId: string): boolean {
  return tracks.some(track => track.id === trackId && track.kind === "bgm");
}

export function syncLinkedTimes(draft: VideoEditorDraft): VideoEditorDraft {
  const starts = computeClipStarts(draft.videoClips);
  return {
    ...draft,
    audioClips: draft.audioClips.map(audio => {
      if (isBgmTrack(draft.audioTracks, audio.trackId)) {
        return audio.linkedClipId ? { ...audio, linkedClipId: undefined, offsetFromLinkedSec: 0 } : audio;
      }
      if (!audio.linkedClipId || !starts.has(audio.linkedClipId)) return audio;
      const startTimeSec = roundSec(Math.max(0, (starts.get(audio.linkedClipId) ?? 0) + audio.offsetFromLinkedSec));
      return { ...audio, startTimeSec };
    }),
    subtitles: draft.subtitles.map(sub => {
      if (!sub.linkedClipId || !starts.has(sub.linkedClipId)) return sub;
      const startTimeSec = roundSec(Math.max(0, (starts.get(sub.linkedClipId) ?? 0) + sub.offsetFromLinkedSec));
      return { ...sub, startTimeSec };
    }),
  };
}

export function reorderVideoClip(draft: VideoEditorDraft, clipId: string, targetIndex: number): VideoEditorDraft {
  const idx = draft.videoClips.findIndex(clip => clip.id === clipId);
  if (idx < 0) return draft;
  const bounded = clamp(Math.floor(targetIndex), 0, draft.videoClips.length - 1);
  if (idx === bounded) return draft;
  const next = draft.videoClips.slice();
  const [moved] = next.splice(idx, 1);
  next.splice(bounded, 0, moved);
  return syncLinkedTimes({ ...draft, videoClips: next, draftInitialized: true });
}

export function moveVideoClip(draft: VideoEditorDraft, clipId: string, delta: -1 | 1): VideoEditorDraft {
  const idx = draft.videoClips.findIndex(clip => clip.id === clipId);
  if (idx < 0) return draft;
  return reorderVideoClip(draft, clipId, idx + delta);
}

export function trimVideoClip(draft: VideoEditorDraft, clipId: string, trimStartSec: number, trimEndSec: number): VideoEditorDraft {
  const next = draft.videoClips.map(clip => {
    if (clip.id !== clipId) return clip;
    const maxStart = Math.max(0, clip.sourceDurationSec - MIN_CLIP_DURATION_SEC);
    const start = roundSec(clamp(trimStartSec, 0, maxStart));
    const end = roundSec(clamp(trimEndSec, Math.min(clip.sourceDurationSec, start + MIN_CLIP_DURATION_SEC), clip.sourceDurationSec));
    return { ...clip, trimStartSec: start, trimEndSec: end };
  });
  return syncLinkedTimes({ ...draft, videoClips: next, draftInitialized: true });
}

export function updateVideoClip(
  draft: VideoEditorDraft,
  clipId: string,
  patch: Partial<Pick<VideoClip, "sourceName" | "volume" | "muted" | "trimStartSec" | "trimEndSec">>,
): VideoEditorDraft {
  let next: VideoEditorDraft = {
    ...draft,
    draftInitialized: true,
    videoClips: draft.videoClips.map(clip => {
      if (clip.id !== clipId) return clip;
      return {
        ...clip,
        ...(patch.sourceName !== undefined ? { sourceName: patch.sourceName } : {}),
        ...(patch.volume !== undefined ? { volume: clamp(patch.volume, 0, 100) } : {}),
        ...(patch.muted !== undefined ? { muted: patch.muted } : {}),
      };
    }),
  };
  if (patch.trimStartSec !== undefined || patch.trimEndSec !== undefined) {
    const target = next.videoClips.find(c => c.id === clipId);
    if (target) {
      next = trimVideoClip(next, clipId, patch.trimStartSec ?? target.trimStartSec, patch.trimEndSec ?? target.trimEndSec);
    }
  }
  return syncLinkedTimes(next);
}

export function splitVideoClip(draft: VideoEditorDraft, clipId: string, splitAtTimelineSec?: number): VideoEditorDraft {
  const idx = draft.videoClips.findIndex(clip => clip.id === clipId);
  if (idx < 0) return draft;
  const clip = draft.videoClips[idx];
  const starts = computeClipStarts(draft.videoClips);
  const clipStart = starts.get(clip.id) ?? 0;
  const clipLen = clip.trimEndSec - clip.trimStartSec;
  if (clipLen < MIN_CLIP_DURATION_SEC * 2) return draft;

  let splitLocalOffset = clipLen / 2;
  if (typeof splitAtTimelineSec === "number" && Number.isFinite(splitAtTimelineSec)) {
    const candidate = splitAtTimelineSec - clipStart;
    if (candidate >= MIN_CLIP_DURATION_SEC && candidate <= clipLen - MIN_CLIP_DURATION_SEC) {
      splitLocalOffset = candidate;
    }
  }
  const splitSourceTime = roundSec(clip.trimStartSec + splitLocalOffset);
  const first: VideoClip = { ...clip, trimEndSec: splitSourceTime };
  const secondId = `vc-${crypto.randomUUID().slice(0, 8)}`;
  const second: VideoClip = {
    ...clip,
    id: secondId,
    sourceName: `${clip.sourceName} · 后段`,
    trimStartSec: splitSourceTime,
  };
  const nextClips = draft.videoClips.slice();
  nextClips.splice(idx, 1, first, second);

  const firstLen = roundSec(first.trimEndSec - first.trimStartSec);
  const nextAudios = draft.audioClips.map(audio => {
    if (audio.linkedClipId === clip.id && audio.offsetFromLinkedSec >= firstLen) {
      return { ...audio, linkedClipId: secondId, offsetFromLinkedSec: roundSec(audio.offsetFromLinkedSec - firstLen) };
    }
    return audio;
  });
  const nextSubs = draft.subtitles.map(sub => {
    if (sub.linkedClipId === clip.id && sub.offsetFromLinkedSec >= firstLen) {
      return { ...sub, linkedClipId: secondId, offsetFromLinkedSec: roundSec(sub.offsetFromLinkedSec - firstLen) };
    }
    return sub;
  });

  return syncLinkedTimes({
    ...draft,
    videoClips: nextClips,
    audioClips: nextAudios,
    subtitles: nextSubs,
    draftInitialized: true,
  });
}

export function addClipFromSource(
  draft: VideoEditorDraft,
  source: ConnectedEditorSource,
  options?: { trackId?: string; startTimeSec?: number; linkedClipId?: string; name?: string },
): VideoEditorDraft {
  if (!source.ready) return draft;
  if (source.kind === "video") {
    const clip = createVideoClipFromSource(source, options?.name);
    return syncLinkedTimes({
      ...draft,
      videoClips: [...draft.videoClips, clip],
      draftInitialized: true,
    });
  }
  const audioTracks = [...draft.audioTracks];
  const trackId = options?.trackId ?? ensureBackgroundTrack(audioTracks);
  const allowLink = !isBgmTrack(audioTracks, trackId);
  const starts = computeClipStarts(draft.videoClips);
  const linkedStart = allowLink && options?.linkedClipId ? starts.get(options.linkedClipId) : undefined;
  const startTimeSec = options?.startTimeSec ?? linkedStart ?? 0;
  const offsetFromLinkedSec = linkedStart !== undefined ? roundSec(startTimeSec - linkedStart) : 0;
  const clip = createAudioClipFromSource(source, {
    trackId,
    startTimeSec,
    linkedClipId: linkedStart !== undefined ? options?.linkedClipId : undefined,
    offsetFromLinkedSec,
    name: options?.name,
  });
  return syncLinkedTimes({
    ...draft,
    audioTracks,
    audioClips: [...draft.audioClips, clip],
    draftInitialized: true,
  });
}

export function removeVideoClip(draft: VideoEditorDraft, clipId: string): VideoEditorDraft {
  const synced = syncLinkedTimes(draft);
  return syncLinkedTimes({
    ...synced,
    videoClips: synced.videoClips.filter(clip => clip.id !== clipId),
    audioClips: synced.audioClips.map(audio => audio.linkedClipId === clipId
      ? { ...audio, linkedClipId: undefined, offsetFromLinkedSec: 0 }
      : audio),
    subtitles: synced.subtitles.map(sub => sub.linkedClipId === clipId
      ? { ...sub, linkedClipId: undefined, offsetFromLinkedSec: 0 }
      : sub),
    draftInitialized: true,
  });
}

export function removeAudioClip(draft: VideoEditorDraft, audioId: string): VideoEditorDraft {
  return {
    ...draft,
    audioClips: draft.audioClips.filter(audio => audio.id !== audioId),
    draftInitialized: true,
  };
}

export function linkAudioClip(draft: VideoEditorDraft, audioId: string, videoClipId: string | undefined): VideoEditorDraft {
  const target = draft.audioClips.find(audio => audio.id === audioId);
  if (!target) return draft;
  if (videoClipId && isBgmTrack(draft.audioTracks, target.trackId)) {
    return draft;
  }
  const starts = computeClipStarts(draft.videoClips);
  const nextAudios = draft.audioClips.map(audio => {
    if (audio.id !== audioId) return audio;
    if (!videoClipId || !starts.has(videoClipId)) {
      return { ...audio, linkedClipId: undefined, offsetFromLinkedSec: 0 };
    }
    const clipStart = starts.get(videoClipId) ?? 0;
    return {
      ...audio,
      linkedClipId: videoClipId,
      offsetFromLinkedSec: roundSec(audio.startTimeSec - clipStart),
    };
  });
  return syncLinkedTimes({ ...draft, audioClips: nextAudios, draftInitialized: true });
}

export function updateAudioClip(
  draft: VideoEditorDraft,
  audioId: string,
  patch: Partial<Pick<AudioClip, "trackId" | "name" | "startTimeSec" | "durationSec" | "volume" | "fadeInSec" | "fadeOutSec" | "muted">>,
): VideoEditorDraft {
  const starts = computeClipStarts(draft.videoClips);
  const nextAudios = draft.audioClips.map(audio => {
    if (audio.id !== audioId) return audio;
    const nextTrackId = patch.trackId ?? audio.trackId;
    const movesToBgm = isBgmTrack(draft.audioTracks, nextTrackId);
    const durationSec = patch.durationSec !== undefined
      ? roundSec(Math.max(MIN_CLIP_DURATION_SEC, patch.durationSec))
      : audio.durationSec;
    const startTimeSec = patch.startTimeSec !== undefined
      ? roundSec(Math.max(0, patch.startTimeSec))
      : audio.startTimeSec;
    const nextLinkedClipId = movesToBgm ? undefined : audio.linkedClipId;
    const offsetFromLinkedSec = movesToBgm
      ? 0
      : nextLinkedClipId && starts.has(nextLinkedClipId) && patch.startTimeSec !== undefined
        ? roundSec(startTimeSec - (starts.get(nextLinkedClipId) ?? 0))
        : audio.offsetFromLinkedSec;
    return {
      ...audio,
      trackId: nextTrackId,
      ...(patch.name !== undefined ? { name: patch.name } : {}),
      linkedClipId: nextLinkedClipId,
      startTimeSec,
      offsetFromLinkedSec,
      durationSec,
      volume: patch.volume !== undefined ? clamp(patch.volume, 0, 100) : audio.volume,
      fadeInSec: roundSec(clamp(patch.fadeInSec !== undefined ? patch.fadeInSec : audio.fadeInSec, 0, durationSec)),
      fadeOutSec: roundSec(clamp(patch.fadeOutSec !== undefined ? patch.fadeOutSec : audio.fadeOutSec, 0, durationSec)),
      muted: patch.muted !== undefined ? patch.muted : audio.muted,
    };
  });
  return syncLinkedTimes({ ...draft, audioClips: nextAudios, draftInitialized: true });
}

export function addAudioTrack(draft: VideoEditorDraft, name: string, trackKind: AudioTrackKind = "sfx"): VideoEditorDraft {
  const trimmed = name.trim() || `音轨 ${draft.audioTracks.length + 1}`;
  const id = `track-${crypto.randomUUID().slice(0, 8)}`;
  return {
    ...draft,
    audioTracks: [...draft.audioTracks, { id, name: trimmed, kind: trackKind }],
    draftInitialized: true,
  };
}

export function removeAudioTrack(draft: VideoEditorDraft, trackId: string): VideoEditorDraft {
  if (DEFAULT_AUDIO_TRACKS.some(t => t.id === trackId)) return draft;
  return {
    ...draft,
    audioTracks: draft.audioTracks.filter(track => track.id !== trackId),
    audioClips: draft.audioClips.filter(audio => audio.trackId !== trackId),
    draftInitialized: true,
  };
}

export function addSubtitle(
  draft: VideoEditorDraft,
  input: { text: string; startTimeSec: number; durationSec: number; linkedClipId?: string },
): VideoEditorDraft {
  const starts = computeClipStarts(draft.videoClips);
  const startTimeSec = roundSec(Math.max(0, input.startTimeSec));
  const durationSec = roundSec(Math.max(MIN_CLIP_DURATION_SEC, input.durationSec));
  const validLink = input.linkedClipId && starts.has(input.linkedClipId) ? input.linkedClipId : undefined;
  const item: SubtitleItem = {
    id: `sub-${crypto.randomUUID().slice(0, 8)}`,
    text: input.text,
    ...(validLink ? { linkedClipId: validLink } : {}),
    offsetFromLinkedSec: validLink ? roundSec(startTimeSec - (starts.get(validLink) ?? 0)) : 0,
    startTimeSec,
    durationSec,
  };
  return syncLinkedTimes({
    ...draft,
    subtitles: [...draft.subtitles, item],
    draftInitialized: true,
  });
}

export function updateSubtitle(
  draft: VideoEditorDraft,
  subtitleId: string,
  patch: Partial<Pick<SubtitleItem, "text" | "startTimeSec" | "durationSec">>,
): VideoEditorDraft {
  const starts = computeClipStarts(draft.videoClips);
  const nextSubs = draft.subtitles.map(sub => {
    if (sub.id !== subtitleId) return sub;
    const startTimeSec = patch.startTimeSec !== undefined ? roundSec(Math.max(0, patch.startTimeSec)) : sub.startTimeSec;
    const durationSec = patch.durationSec !== undefined ? roundSec(Math.max(MIN_CLIP_DURATION_SEC, patch.durationSec)) : sub.durationSec;
    const offsetFromLinkedSec = sub.linkedClipId && starts.has(sub.linkedClipId) && patch.startTimeSec !== undefined
      ? roundSec(startTimeSec - (starts.get(sub.linkedClipId) ?? 0))
      : sub.offsetFromLinkedSec;
    return {
      ...sub,
      ...(patch.text !== undefined ? { text: patch.text } : {}),
      startTimeSec,
      durationSec,
      offsetFromLinkedSec,
    };
  });
  return syncLinkedTimes({ ...draft, subtitles: nextSubs, draftInitialized: true });
}

export function removeSubtitle(draft: VideoEditorDraft, subtitleId: string): VideoEditorDraft {
  return {
    ...draft,
    subtitles: draft.subtitles.filter(sub => sub.id !== subtitleId),
    draftInitialized: true,
  };
}

export function linkSubtitle(draft: VideoEditorDraft, subtitleId: string, videoClipId: string | undefined): VideoEditorDraft {
  const starts = computeClipStarts(draft.videoClips);
  const nextSubs = draft.subtitles.map(sub => {
    if (sub.id !== subtitleId) return sub;
    if (!videoClipId || !starts.has(videoClipId)) {
      return { ...sub, linkedClipId: undefined, offsetFromLinkedSec: 0 };
    }
    const clipStart = starts.get(videoClipId) ?? 0;
    return {
      ...sub,
      linkedClipId: videoClipId,
      offsetFromLinkedSec: roundSec(sub.startTimeSec - clipStart),
    };
  });
  return syncLinkedTimes({ ...draft, subtitles: nextSubs, draftInitialized: true });
}

function parseTimestamp(raw: string): number | null {
  const cleaned = raw.trim().replace(",", ".");
  const parts = cleaned.split(":");
  if (parts.length < 2 || parts.length > 3) return null;
  const nums = parts.map(Number);
  if (nums.some(n => !Number.isFinite(n) || n < 0)) return null;
  if (nums.length === 3) return roundSec(nums[0] * 3600 + nums[1] * 60 + nums[2]);
  return roundSec(nums[0] * 60 + nums[1]);
}

export function parseSubtitleFile(content: string): Array<{ text: string; startTimeSec: number; durationSec: number }> {
  const text = content.replace(/^\uFEFF/, "").replace(/\r\n/g, "\n").replace(/\r/g, "\n");
  const blocks = text.split(/\n{2,}/);
  const items: Array<{ text: string; startTimeSec: number; durationSec: number }> = [];
  for (const rawBlock of blocks) {
    const lines = rawBlock.split("\n").map(line => line.trimEnd()).filter(line => line.length > 0);
    if (!lines.length) continue;
    const head = lines[0].trim();
    if (head.startsWith("WEBVTT") || head.startsWith("NOTE") || head.startsWith("STYLE") || head.startsWith("REGION")) {
      continue;
    }
    const timeIdx = lines.findIndex(line => line.includes("-->"));
    if (timeIdx < 0) continue;
    const [startRaw, restRaw] = lines[timeIdx].split("-->");
    if (!startRaw || !restRaw) continue;
    const endRaw = restRaw.trim().split(/\s+/)[0];
    const startSec = parseTimestamp(startRaw);
    const endSec = parseTimestamp(endRaw);
    if (startSec === null || endSec === null || endSec <= startSec) continue;
    const cueText = lines.slice(timeIdx + 1).join("\n").trim();
    if (!cueText) continue;
    items.push({
      text: cueText,
      startTimeSec: startSec,
      durationSec: roundSec(Math.max(MIN_CLIP_DURATION_SEC, endSec - startSec)),
    });
  }
  return items;
}

export function importSubtitles(draft: VideoEditorDraft, content: string, linkToClipId?: string): VideoEditorDraft {
  const parsed = parseSubtitleFile(content);
  let current = draft;
  for (const cue of parsed) {
    current = addSubtitle(current, { ...cue, linkedClipId: linkToClipId });
  }
  return current;
}

export function detectReplaceableSources(doc: CanvasDocument, editorId: string): ConnectedEditorSource[] {
  const editor = doc.nodes.find(node => node.id === editorId && node.type === "videoEditorNode");
  if (!editor) return [];
  const draft = readEditorDraft(editor, doc);
  const sources = connectedEditorSources(doc, editorId);
  const replaceable: ConnectedEditorSource[] = [];
  for (const src of sources) {
    if (!src.ready || !src.url) continue;
    if (src.kind === "video") {
      const hasOutdated = draft.videoClips.some(clip =>
        clip.sourceNodeId === src.sourceNodeId
        && ((clip.adoptedOutputUrl && clip.adoptedOutputUrl !== src.url) || src.version > clip.adoptedVersion));
      if (hasOutdated) replaceable.push(src);
    } else {
      const hasOutdated = draft.audioClips.some(clip =>
        clip.sourceNodeId === src.sourceNodeId
        && ((clip.adoptedOutputUrl && clip.adoptedOutputUrl !== src.url)
          || (clip.adoptedVersion !== undefined && src.version > clip.adoptedVersion)));
      if (hasOutdated) replaceable.push(src);
    }
  }
  return replaceable;
}

export function adoptSourceVersion(draft: VideoEditorDraft, source: ConnectedEditorSource): VideoEditorDraft {
  if (!source.ready || !source.url) return draft;
  const newDuration = Math.max(MIN_CLIP_DURATION_SEC, roundSec(source.durationSec || DEFAULT_MEDIA_DURATION_SEC));
  if (source.kind === "video") {
    const nextClips = draft.videoClips.map(clip => {
      if (clip.sourceNodeId !== source.sourceNodeId) return clip;
      const usedFullLength = Math.abs(clip.trimEndSec - clip.sourceDurationSec) < 0.05;
      const nextTrimStart = clamp(clip.trimStartSec, 0, Math.max(0, newDuration - MIN_CLIP_DURATION_SEC));
      const nextTrimEnd = usedFullLength
        ? newDuration
        : clamp(clip.trimEndSec, Math.min(newDuration, nextTrimStart + MIN_CLIP_DURATION_SEC), newDuration);
      const { adoptedAssetId: _oldAssetId, ...rest } = clip;
      return {
        ...rest,
        adoptedVersion: Math.max(source.version, clip.adoptedVersion + (clip.adoptedOutputUrl !== source.url ? 1 : 0)),
        adoptedOutputUrl: source.url,
        ...(source.mimeType ? { adoptedMimeType: source.mimeType } : {}),
        ...(source.assetId ? { adoptedAssetId: source.assetId } : {}),
        sourceDurationSec: newDuration,
        trimStartSec: roundSec(nextTrimStart),
        trimEndSec: roundSec(nextTrimEnd),
      };
    });
    return syncLinkedTimes({ ...draft, videoClips: nextClips, draftInitialized: true });
  }
  const nextAudios = draft.audioClips.map(clip => {
    if (clip.sourceNodeId !== source.sourceNodeId) return clip;
    const { assetId: _oldAssetId, ...rest } = clip;
    return {
      ...rest,
      url: source.url,
      adoptedOutputUrl: source.url,
      adoptedVersion: Math.max(source.version, (clip.adoptedVersion ?? 1) + (clip.adoptedOutputUrl !== source.url ? 1 : 0)),
      ...(source.mimeType ? { mimeType: source.mimeType } : {}),
      ...(source.assetId ? { assetId: source.assetId } : {}),
      durationSec: newDuration,
      fadeInSec: Math.min(clip.fadeInSec, newDuration),
      fadeOutSec: Math.min(clip.fadeOutSec, newDuration),
    };
  });
  return syncLinkedTimes({ ...draft, audioClips: nextAudios, draftInitialized: true });
}

export function appendConnectedSourceToEditor(doc: CanvasDocument, editorId: string, sourceId: string): CanvasDocument {
  const editor = doc.nodes.find(node => node.id === editorId && node.type === "videoEditorNode");
  if (!editor) return doc;
  const source = connectedEditorSources(doc, editorId).find(item => item.sourceNodeId === sourceId);
  if (!source || !source.ready) return doc;
  const draft = readEditorDraft(editor, doc);
  const alreadyPresent = source.kind === "video"
    ? draft.videoClips.some(clip => clip.sourceNodeId === sourceId)
    : draft.audioClips.some(clip => clip.sourceNodeId === sourceId);
  if (alreadyPresent) return writeEditorDraft(doc, editorId, draft);
  return writeEditorDraft(doc, editorId, addClipFromSource(draft, source));
}

export function resolvePlaybackAt(draft: VideoEditorDraft, timeSec: number): PlaybackSnapshot {
  const t = Math.max(0, Number.isFinite(timeSec) ? timeSec : 0);
  const starts = computeClipStarts(draft.videoClips);

  let video: PlaybackVideoState | null = null;
  for (let i = 0; i < draft.videoClips.length; i++) {
    const clip = draft.videoClips[i];
    const start = starts.get(clip.id) ?? 0;
    const len = Math.max(MIN_CLIP_DURATION_SEC, clip.trimEndSec - clip.trimStartSec);
    const isLast = i === draft.videoClips.length - 1;
    if (t >= start && (t < start + len || (isLast && t <= start + len))) {
      const local = clamp(t - start, 0, len);
      video = {
        clip,
        clipStartSec: start,
        clipDurationSec: len,
        sourceTimeSec: roundSec(clip.trimStartSec + local),
        gain: clip.muted ? 0 : roundSec(clamp(clip.volume, 0, 100) / 100),
      };
      break;
    }
  }

  const audios: PlaybackAudioState[] = [];
  for (const clip of draft.audioClips) {
    const start = clip.startTimeSec;
    const end = start + clip.durationSec;
    if (t < start || t >= end) continue;
    const local = t - start;
    const remaining = end - t;
    const baseGain = clip.muted ? 0 : clamp(clip.volume, 0, 100) / 100;
    let fade = 1;
    if (clip.fadeInSec > 0 && local < clip.fadeInSec) {
      fade *= clamp(local / clip.fadeInSec, 0, 1);
    }
    if (clip.fadeOutSec > 0 && remaining < clip.fadeOutSec) {
      fade *= clamp(remaining / clip.fadeOutSec, 0, 1);
    }
    audios.push({
      clip,
      clipLocalTimeSec: roundSec(local),
      gain: roundSec(clamp(baseGain * fade, 0, 1)),
    });
  }

  const subtitles = draft.subtitles.filter(sub => t >= sub.startTimeSec && t < sub.startTimeSec + sub.durationSec);
  return { video, audios, subtitles };
}
