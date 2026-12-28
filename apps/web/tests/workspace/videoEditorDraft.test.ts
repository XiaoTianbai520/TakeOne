import { describe, expect, it, vi } from "vitest";
import type { CanvasDocument, CanvasNode } from "@/canvas/files";

vi.mock("plyr", () => ({ default: class {} }));
import {
  addAudioTrack,
  addClipFromSource,
  addSubtitle,
  adoptSourceVersion,
  computeClipStarts,
  computeDraftDuration,
  detectReplaceableSources,
  importSubtitles,
  linkAudioClip,
  linkSubtitle,
  moveVideoClip,
  parseSubtitleFile,
  readEditorDraft,
  removeAudioTrack,
  removeVideoClip,
  reorderVideoClip,
  resolvePlaybackAt,
  splitVideoClip,
  syncLinkedTimes,
  trimVideoClip,
  updateAudioClip,
  updateSubtitle,
  writeEditorDraft,
  type VideoEditorDraft,
} from "@/canvas/videoEditorDraft";

function makeDoc(nodes: CanvasNode[], edges: CanvasDocument["edges"] = []): CanvasDocument {
  return {
    toonflowCanvas: true,
    viewport: { x: 0, y: 0, zoom: 1 },
    nodes,
    edges,
  };
}

function videoNode(id: string, label: string, url: string, durationMs = 5000, extra?: Record<string, unknown>): CanvasNode {
  return {
    id,
    type: "videoGenerationNode",
    position: { x: 0, y: 0 },
    data: {
      label,
      outputs: { video: { dataType: "VIDEO", value: { url, mimeType: "video/mp4", durationMs } } },
      ...extra,
    },
  };
}

function audioNode(id: string, label: string, url: string, durationMs = 4000): CanvasNode {
  return {
    id,
    type: "audioGenerationNode",
    position: { x: 0, y: 200 },
    data: {
      label,
      outputs: { audio: { dataType: "AUDIO", value: { url, mimeType: "audio/mpeg", durationMs } } },
    },
  };
}

function editorNode(id = "editor-1", data: Record<string, unknown> = {}): CanvasNode {
  return {
    id,
    type: "videoEditorNode",
    position: { x: 500, y: 0 },
    data: { label: "第 1 集剪辑器", ...data },
  };
}

describe("videoEditorDraft 时间轴初始化与草稿读写", () => {
  it.each(["music", undefined])("接入音频时按类型选背景音乐轨，保留自定义轨道 %s 并避开同名配音轨", musicId => {
    const audioTracks = [{ id: "bgm", name: "对白", kind: "voice" }];
    if (musicId) audioTracks.push({ id: musicId, name: "配乐", kind: "bgm" });
    const ed = editorNode("ed", { audioTracks });
    const doc = makeDoc([ed, audioNode("a", "雨", "assets/rain.mp3")], [
      { id: "e", source: "a", target: "ed", sourceHandle: "audio", targetHandle: "in" },
    ]);
    const draft = readEditorDraft(ed, doc);
    const next = addClipFromSource(draft, {
      sourceNodeId: "b", label: "风", kind: "audio", ready: true, version: 1, url: "assets/wind.mp3", durationSec: 3,
    });
    const expected = musicId ?? "bgm-2";
    expect(next.audioTracks.filter(t => t.kind === "bgm").map(t => t.id)).toEqual([expected]);
    expect(next.audioClips.map(c => c.trackId)).toEqual([expected, expected]);
  });

  it("按接入连线顺序自动初始化已就绪视频到主视频轨，并跳过等待输入的节点", () => {
    const doc = makeDoc(
      [
        videoNode("v1", "镜头 1", "assets/v1.mp4", 4000),
        { id: "v-wait", type: "videoGenerationNode", position: { x: 0, y: 100 }, data: { label: "镜头 2（未生成）" } },
        videoNode("v3", "镜头 3", "assets/v3.mp4", 6000),
        audioNode("a1", "配乐", "assets/bgm.mp3", 12000),
        editorNode("ed"),
      ],
      [
        { id: "e1", source: "v3", target: "ed", sourceHandle: "video", targetHandle: "in" },
        { id: "e2", source: "v-wait", target: "ed", sourceHandle: "video", targetHandle: "in" },
        { id: "e3", source: "v1", target: "ed", sourceHandle: "video", targetHandle: "in" },
        { id: "e4", source: "a1", target: "ed", sourceHandle: "audio", targetHandle: "in" },
      ],
    );

    const draft = readEditorDraft(doc.nodes[4], doc);
    expect(draft.videoClips.map(c => c.sourceNodeId)).toEqual(["v3", "v1"]);
    expect(draft.videoClips[0].sourceDurationSec).toBe(6);
    expect(draft.videoClips[1].sourceDurationSec).toBe(4);
    expect(draft.audioClips).toHaveLength(1);
    expect(draft.audioClips[0].sourceNodeId).toBe("a1");
    expect(draft.exportSettings).toEqual({ resolution: "1080P", fps: 24, format: "mp4" });
  });

  it("写回草稿到节点 data 后可完整序列化重读，保持导出设置与片段状态", () => {
    const doc = makeDoc([editorNode("ed")]);
    const draft = readEditorDraft(doc.nodes[0], doc);
    draft.exportSettings = { resolution: "720P", fps: 30, format: "mp4" };
    const savedDoc = writeEditorDraft(doc, "ed", draft);
    const reloaded = readEditorDraft(savedDoc.nodes[0], savedDoc);
    expect(reloaded.exportSettings).toEqual({ resolution: "720P", fps: 30, format: "mp4" });
    expect(reloaded.draftInitialized).toBe(true);
  });
});

describe("videoEditorDraft 音画联动、重排与关联切换", () => {
  function buildLinkedDraft(): VideoEditorDraft {
    return syncLinkedTimes({
      draftInitialized: true,
      exportSettings: { resolution: "1080P", fps: 24, format: "mp4" },
      audioTracks: [
        { id: "voice", name: "A1 配音/对白", kind: "voice" },
        { id: "bgm", name: "A2 背景音乐", kind: "bgm" },
        { id: "sfx", name: "A3 音效", kind: "sfx" },
      ],
      videoClips: [
        { id: "clip-a", sourceNodeId: "va", sourceName: "镜头 A", adoptedVersion: 1, adoptedOutputUrl: "assets/a.mp4", trimStartSec: 0, trimEndSec: 8, sourceDurationSec: 8, volume: 80, muted: false },
        { id: "clip-b", sourceNodeId: "vb", sourceName: "镜头 B", adoptedVersion: 1, adoptedOutputUrl: "assets/b.mp4", trimStartSec: 0, trimEndSec: 5, sourceDurationSec: 5, volume: 75, muted: false },
        { id: "clip-c", sourceNodeId: "vc", sourceName: "镜头 C", adoptedVersion: 1, adoptedOutputUrl: "assets/c.mp4", trimStartSec: 0, trimEndSec: 4, sourceDurationSec: 4, volume: 90, muted: false },
      ],
      audioClips: [
        { id: "voice-1", trackId: "voice", sourceNodeId: "av1", name: "对白 B", url: "assets/voice.mp3", linkedClipId: "clip-b", offsetFromLinkedSec: 1, startTimeSec: 9, durationSec: 2.5, volume: 100, fadeInSec: 0, fadeOutSec: 0, muted: false },
        { id: "sfx-1", trackId: "sfx", sourceNodeId: "as1", name: "雷声", url: "assets/sfx.mp3", linkedClipId: "clip-b", offsetFromLinkedSec: 1.5, startTimeSec: 9.5, durationSec: 1, volume: 85, fadeInSec: 0.1, fadeOutSec: 0.2, muted: false },
        { id: "bgm-1", trackId: "bgm", sourceNodeId: "ab1", name: "雨夜钢琴", url: "assets/bgm.mp3", linkedClipId: undefined, offsetFromLinkedSec: 0, startTimeSec: 2, durationSec: 15, volume: 40, fadeInSec: 1, fadeOutSec: 1.5, muted: false },
      ],
      subtitles: [
        { id: "sub-1", text: "雨声渐大，她推开了门。", linkedClipId: "clip-b", offsetFromLinkedSec: 1, startTimeSec: 9, durationSec: 2.5 },
      ],
    });
  }

  it("镜头由第 8 秒移到第 12 秒时，原声随镜头移动，关联对白、关联音效及关联字幕由第 9 秒移至第 13 秒，背景音乐保持原位", () => {
    const initial = buildLinkedDraft();
    expect(computeClipStarts(initial.videoClips).get("clip-b")).toBe(8);
    expect(initial.audioClips.find(a => a.id === "voice-1")?.startTimeSec).toBe(9);
    expect(initial.audioClips.find(a => a.id === "sfx-1")?.startTimeSec).toBe(9.5);
    expect(initial.audioClips.find(a => a.id === "bgm-1")?.startTimeSec).toBe(2);
    expect(initial.subtitles[0].startTimeSec).toBe(9);

    // 将镜头 B 后移一位（到镜头 C 之后：8 + 4 = 12s）
    const moved = moveVideoClip(initial, "clip-b", 1);
    const starts = computeClipStarts(moved.videoClips);
    expect(starts.get("clip-b")).toBe(12);
    // 关联对白、关联音效与字幕均平移 +4s
    expect(moved.audioClips.find(a => a.id === "voice-1")?.startTimeSec).toBe(13);
    expect(moved.audioClips.find(a => a.id === "sfx-1")?.startTimeSec).toBe(13.5);
    expect(moved.subtitles[0].startTimeSec).toBe(13);
    // 原声跟随镜头 B（在 12s~17s 生效）
    expect(resolvePlaybackAt(moved, 12.5).video?.clip.id).toBe("clip-b");
    expect(resolvePlaybackAt(moved, 12.5).video?.gain).toBeCloseTo(0.75, 4);
    // 未关联的背景音乐固定在 2s 不动
    expect(moved.audioClips.find(a => a.id === "bgm-1")?.startTimeSec).toBe(2);
  });

  it("支持解除关联、重新关联以及独立放置音效", () => {
    const initial = buildLinkedDraft();
    // 解除音效关联
    const unlinked = linkAudioClip(initial, "sfx-1", undefined);
    expect(unlinked.audioClips.find(a => a.id === "sfx-1")?.linkedClipId).toBeUndefined();
    expect(unlinked.audioClips.find(a => a.id === "sfx-1")?.startTimeSec).toBe(9.5);

    // 移动镜头 B 到 12s，此时已解除关联的音效保持在 9.5s，对白移到 13s
    const afterMove = reorderVideoClip(unlinked, "clip-b", 2);
    expect(afterMove.audioClips.find(a => a.id === "sfx-1")?.startTimeSec).toBe(9.5);
    expect(afterMove.audioClips.find(a => a.id === "voice-1")?.startTimeSec).toBe(13);

    // 重新关联音效到镜头 B，并再次前移镜头 B 回 8s -> 音效随镜头 B 平移 -4s 到 5.5s
    const relinked = linkAudioClip(afterMove, "sfx-1", "clip-b");
    expect(relinked.audioClips.find(a => a.id === "sfx-1")?.offsetFromLinkedSec).toBe(-2.5);
    const movedBack = moveVideoClip(relinked, "clip-b", -1);
    expect(computeClipStarts(movedBack.videoClips).get("clip-b")).toBe(8);
    expect(movedBack.audioClips.find(a => a.id === "sfx-1")?.startTimeSec).toBe(5.5);

    // 字幕同样支持解除关联与重新关联
    const subUnlinked = linkSubtitle(movedBack, "sub-1", undefined);
    expect(subUnlinked.subtitles[0].linkedClipId).toBeUndefined();
    const subMoved = moveVideoClip(subUnlinked, "clip-b", 1);
    expect(subMoved.subtitles[0].startTimeSec).toBe(9);
  });
});

describe("videoEditorDraft 裁剪、分割、同源复用与单次移除", () => {
  it("支持裁剪区间、在播放头分割、同源片头片尾复用以及仅移除一次使用不影响另一段", () => {
    const base = readEditorDraft(editorNode("ed"));
    const src = {
      sourceNodeId: "v1",
      label: "海边远景",
      kind: "video" as const,
      ready: true,
      version: 1,
      url: "assets/sea.mp4",
      mimeType: "video/mp4",
      durationSec: 10,
    };
    let draft = addClipFromSource(base, src, { name: "片头" });
    draft = addClipFromSource(draft, src, { name: "片尾" });
    expect(draft.videoClips).toHaveLength(2);
    const introId = draft.videoClips[0].id;
    const outroId = draft.videoClips[1].id;

    // 片头裁剪 0..3s，片尾裁剪 6..10s
    draft = trimVideoClip(draft, introId, 0, 3);
    draft = trimVideoClip(draft, outroId, 6, 10);
    expect(computeDraftDuration(draft)).toBe(7);

    // 在时间轴 5s（即片尾的 2s 处，源素材 8s 处）分割片尾
    draft = splitVideoClip(draft, outroId, 5);
    expect(draft.videoClips).toHaveLength(3);
    expect(draft.videoClips[1].trimStartSec).toBe(6);
    expect(draft.videoClips[1].trimEndSec).toBe(8);
    expect(draft.videoClips[2].trimStartSec).toBe(8);
    expect(draft.videoClips[2].trimEndSec).toBe(10);

    // 仅移除片头，片尾两段不受影响
    draft = removeVideoClip(draft, introId);
    expect(draft.videoClips).toHaveLength(2);
    expect(draft.videoClips.every(c => c.sourceNodeId === "v1")).toBe(true);
    expect(draft.videoClips[0].trimStartSec).toBe(6);
  });

  it("支持多音轨添加/删除及音量、静音、起点、淡入淡出调节", () => {
    let draft = readEditorDraft(editorNode("ed"));
    draft = addAudioTrack(draft, "A4 环境音", "sfx");
    const customTrack = draft.audioTracks.find(t => t.name === "A4 环境音")!;
    expect(customTrack).toBeTruthy();

    draft = addClipFromSource(draft, {
      sourceNodeId: "a-env",
      label: "海浪",
      kind: "audio",
      ready: true,
      version: 1,
      url: "assets/wave.mp3",
      mimeType: "audio/mpeg",
      durationSec: 10,
    }, { trackId: customTrack.id, startTimeSec: 1 });
    const audioId = draft.audioClips[0].id;

    draft = updateAudioClip(draft, audioId, { startTimeSec: 2, volume: 60, fadeInSec: 2, fadeOutSec: 2, muted: false });
    // 在 3s（距起点 1s，fadeIn=2s => 0.5 * 0.6 = 0.3）
    expect(resolvePlaybackAt(draft, 3).audios[0].gain).toBeCloseTo(0.3, 4);
    // 在 6s（稳定区 => 0.6）
    expect(resolvePlaybackAt(draft, 6).audios[0].gain).toBeCloseTo(0.6, 4);
    // 在 11s（距终点 1s，fadeOut=2s => 0.5 * 0.6 = 0.3）
    expect(resolvePlaybackAt(draft, 11).audios[0].gain).toBeCloseTo(0.3, 4);

    // 静音时增益为 0
    draft = updateAudioClip(draft, audioId, { muted: true });
    expect(resolvePlaybackAt(draft, 6).audios[0].gain).toBe(0);

    // 删除自定义音轨会清理该轨上的片段
    draft = removeAudioTrack(draft, customTrack.id);
    expect(draft.audioTracks.some(t => t.id === customTrack.id)).toBe(false);
    expect(draft.audioClips).toHaveLength(0);
  });
});

describe("videoEditorDraft 字幕导入（SRT/VTT）与版本采用", () => {
  it("解析 SRT 与 WebVTT 字幕文件并支持新增与编辑", () => {
    const srt = `1
00:00:01,500 --> 00:00:04,000
第一句台词
第二行

2
00:00:05,000 --> 00:00:07,200
最后一句台词
`;
    const parsedSrt = parseSubtitleFile(srt);
    expect(parsedSrt).toHaveLength(2);
    expect(parsedSrt[0]).toEqual({ text: "第一句台词\n第二行", startTimeSec: 1.5, durationSec: 2.5 });
    expect(parsedSrt[1]).toEqual({ text: "最后一句台词", startTimeSec: 5, durationSec: 2.2 });

    const vtt = `WEBVTT

NOTE 测试说明

00:02.000 --> 00:05.500
海风吹过灯塔
`;
    const parsedVtt = parseSubtitleFile(vtt);
    expect(parsedVtt).toEqual([{ text: "海风吹过灯塔", startTimeSec: 2, durationSec: 3.5 }]);

    let draft = readEditorDraft(editorNode("ed"));
    draft = importSubtitles(draft, vtt);
    expect(draft.subtitles).toHaveLength(1);
    draft = updateSubtitle(draft, draft.subtitles[0].id, { text: "修改后的字幕", startTimeSec: 3, durationSec: 2 });
    expect(resolvePlaybackAt(draft, 4).subtitles[0]?.text).toBe("修改后的字幕");
    draft = addSubtitle(draft, { text: "手动新增", startTimeSec: 6, durationSec: 1.5 });
    expect(draft.subtitles).toHaveLength(2);
  });

  it("上游从 5 秒候选切到 8 秒候选时保留当前 5 秒采用版本并检测可替换，显式采用后才更新为 8 秒", () => {
    const cand5s = { url: "assets/v1-5s.mp4", mimeType: "video/mp4", durationMs: 5000 };
    const cand8s = { url: "assets/v1-8s.mp4", mimeType: "video/mp4", durationMs: 8000 };
    const doc = makeDoc(
      [
        videoNode("v1", "镜头 1", cand8s.url, 8000, {
          selectedCandidateIndex: 1,
          candidates: [cand5s, cand8s],
        }),
        editorNode("ed", {
          draftInitialized: true,
          videoClips: [{
            id: "c1",
            sourceNodeId: "v1",
            sourceName: "镜头 1",
            adoptedVersion: 1,
            adoptedOutputUrl: cand5s.url,
            adoptedMimeType: "video/mp4",
            trimStartSec: 0,
            trimEndSec: 5,
            sourceDurationSec: 5,
            volume: 80,
            muted: false,
          }],
        }),
      ],
      [{ id: "e1", source: "v1", target: "ed", sourceHandle: "video", targetHandle: "in" }],
    );

    // 未显式采用时，草稿仍然使用 5 秒旧版本
    const draftBefore = readEditorDraft(doc.nodes[1], doc);
    expect(draftBefore.videoClips[0].adoptedOutputUrl).toBe(cand5s.url);
    expect(draftBefore.videoClips[0].trimEndSec).toBe(5);
    expect(draftBefore.videoClips[0].adoptedVersion).toBe(1);

    // 检测到上游可替换
    const replaceable = detectReplaceableSources(doc, "ed");
    expect(replaceable).toHaveLength(1);
    expect(replaceable[0].sourceNodeId).toBe("v1");
    expect(replaceable[0].durationSec).toBe(8);
    expect(replaceable[0].url).toBe(cand8s.url);

    // 用户显式点击「采用新版本」后更新为 8 秒
    const draftAfter = adoptSourceVersion(draftBefore, replaceable[0]);
    expect(draftAfter.videoClips[0].adoptedOutputUrl).toBe(cand8s.url);
    expect(draftAfter.videoClips[0].sourceDurationSec).toBe(8);
    expect(draftAfter.videoClips[0].trimEndSec).toBe(8);
    expect(draftAfter.videoClips[0].adoptedVersion).toBe(replaceable[0].version);
  });

  it("背景音乐（bgm）轨道始终独立不可关联镜头，将已关联音轨移至 bgm 时自动清除 linkedClipId（117-timeline.md）", () => {
    const base = readEditorDraft(editorNode("ed"));
    let draft = addClipFromSource(base, {
      sourceNodeId: "v1", label: "镜头 1", kind: "video", ready: true, version: 1,
      url: "assets/v1.mp4", mimeType: "video/mp4", durationSec: 5,
    });
    const vidId = draft.videoClips[0].id;
    draft = addClipFromSource(draft, {
      sourceNodeId: "a-bgm", label: "配乐", kind: "audio", ready: true, version: 1,
      url: "assets/bgm.mp3", mimeType: "audio/mpeg", durationSec: 10,
    }, { trackId: "bgm", startTimeSec: 1, linkedClipId: vidId });
    const bgmClipId = draft.audioClips[0].id;
    expect(draft.audioClips[0].linkedClipId).toBeUndefined();

    // linkAudioClip 对 bgm 轨道拒绝关联并返回原草稿
    const attempted = linkAudioClip(draft, bgmClipId, vidId);
    expect(attempted).toBe(draft);
    expect(attempted.audioClips[0].linkedClipId).toBeUndefined();

    // 将配音轨上的已关联片段改移到 bgm 轨道时，自动解除 linkedClipId 和 offsetFromLinkedSec
    draft = addClipFromSource(draft, {
      sourceNodeId: "a-voice", label: "对白", kind: "audio", ready: true, version: 1,
      url: "assets/voice.mp3", mimeType: "audio/mpeg", durationSec: 2,
    }, { trackId: "voice", startTimeSec: 1.5, linkedClipId: vidId });
    const voiceId = draft.audioClips[1].id;
    expect(draft.audioClips[1].linkedClipId).toBe(vidId);

    const movedToBgm = updateAudioClip(draft, voiceId, { trackId: "bgm" });
    const bgmVoice = movedToBgm.audioClips.find(c => c.id === voiceId)!;
    expect(bgmVoice.trackId).toBe("bgm");
    expect(bgmVoice.linkedClipId).toBeUndefined();
    expect(bgmVoice.offsetFromLinkedSec).toBe(0);
  });

  it("adoptSourceVersion 切换至画布持有媒体（无 assetId）时清除旧的 adoptedAssetId / assetId（117-timeline.md）", () => {
    const draft: VideoEditorDraft = {
      draftInitialized: true,
      exportSettings: { resolution: "1080P", fps: 24, format: "mp4" },
      audioTracks: [
        { id: "voice", name: "A1 配音", kind: "voice" },
        { id: "bgm", name: "A2 背景音乐", kind: "bgm" },
        { id: "sfx", name: "A3 音效", kind: "sfx" },
      ],
      videoClips: [{
        id: "vc-1",
        sourceNodeId: "v1",
        sourceName: "镜头 1",
        adoptedVersion: 1,
        adoptedOutputUrl: "assets/gen-v1.mp4",
        adoptedMimeType: "video/mp4",
        adoptedAssetId: "stale-video-asset-id",
        trimStartSec: 0,
        trimEndSec: 5,
        sourceDurationSec: 5,
        volume: 100,
        muted: false,
      }],
      audioClips: [{
        id: "ac-1",
        trackId: "voice",
        sourceNodeId: "a1",
        name: "对白 1",
        url: "assets/gen-a1.wav",
        adoptedOutputUrl: "assets/gen-a1.wav",
        mimeType: "audio/wav",
        assetId: "stale-audio-asset-id",
        adoptedVersion: 1,
        offsetFromLinkedSec: 0,
        startTimeSec: 0,
        durationSec: 8,
        volume: 100,
        fadeInSec: 3,
        fadeOutSec: 4,
        muted: false,
      }],
      subtitles: [],
    };

    const nextVideo = adoptSourceVersion(draft, {
      sourceNodeId: "v1",
      label: "镜头 1",
      kind: "video",
      ready: true,
      version: 2,
      url: "assets/canvas-media/new-video",
      mimeType: "video/mp4",
      durationSec: 6,
    });
    expect(nextVideo.videoClips[0].adoptedOutputUrl).toBe("assets/canvas-media/new-video");
    expect(nextVideo.videoClips[0].adoptedAssetId).toBeUndefined();
    expect("adoptedAssetId" in nextVideo.videoClips[0]).toBe(false);

    const nextAudio = adoptSourceVersion(nextVideo, {
      sourceNodeId: "a1",
      label: "对白 1",
      kind: "audio",
      ready: true,
      version: 2,
      url: "assets/canvas-media/new-audio",
      mimeType: "audio/wav",
      durationSec: 2,
    });
    expect(nextAudio.audioClips[0]).toMatchObject({ durationSec: 2, fadeInSec: 2, fadeOutSec: 2 });
    expect(nextAudio.audioClips[0].url).toBe("assets/canvas-media/new-audio");
    expect(nextAudio.audioClips[0].assetId).toBeUndefined();
    expect("assetId" in nextAudio.audioClips[0]).toBe(false);
  });
});
