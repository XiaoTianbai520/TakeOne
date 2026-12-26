import { describe, expect, it } from "vitest";
import {
  FFMPEG_API_PATHS,
  FFMPEG_PHASE_LABELS,
  availableFfmpegSourceCount,
  canCancelFfmpegDownload,
  canPollFfmpegProgress,
  canStartFfmpegDownload,
  ffmpegDownloadPercentage,
  formatFfmpegBytes,
  groupFfmpegSources,
  initialFfmpegDownloadState,
  isFfmpegBusy,
  isFfmpegFullStatus,
  pickFfmpegSourceId,
  shouldRefreshFfmpegAfterPhase,
  type FfmpegSource,
  type FfmpegStatus,
} from "@/lib/ffmpegStatus";

function source(overrides: Partial<FfmpegSource> & Pick<FfmpegSource, "id">): FfmpegSource {
  return {
    label: overrides.id,
    description: "",
    available: true,
    homepage: `https://example.com/${overrides.id}`,
    ...overrides,
  };
}

function statusFixture(overrides: Partial<FfmpegStatus> = {}): FfmpegStatus {
  return {
    ready: false,
    platform: "win32",
    arch: "x64",
    target: "win32-x64",
    supported: true,
    directory: "C:\\TakeOne\\data\\ffmpeg\\win32-x64",
    version: "6.1.1",
    sources: [
      source({ id: "npmmirror", label: "阿里镜像（推荐）" }),
      source({ id: "github", label: "GitHub 上游" }),
      source({ id: "mirror", label: "备用线路" }),
    ],
    config: { mode: "auto", source: "npmmirror" },
    tools: {
      ffmpeg: { path: null, version: null, error: "未找到可用程序", origin: null },
      ffprobe: { path: null, version: null, error: "未找到可用程序", origin: null },
    },
    download: { phase: "idle", received: 0 },
    ...overrides,
  };
}

describe("切换后 FFmpeg 设置请求契约", () => {
  it("仅使用切换后保留的设置接口，不调用旧 /api/ffmpeg/execute", async () => {
    expect(Object.values(FFMPEG_API_PATHS)).toEqual([
      "/api/ffmpeg/status",
      "/api/ffmpeg/progress",
      "/api/ffmpeg/download",
      "/api/ffmpeg/cancel",
    ]);
    expect(JSON.stringify(FFMPEG_API_PATHS)).not.toContain("/api/ffmpeg/execute");

  });

  it("区分管理员完整状态与普通成员就绪响应", () => {
    expect(isFfmpegFullStatus({ ready: true })).toBe(false);
    expect(isFfmpegFullStatus(statusFixture())).toBe(true);
    expect(isFfmpegFullStatus(undefined)).toBe(false);
  });

  it("按可用性归组线路并选择默认/回落线路", () => {
    const partial = statusFixture({
      sources: [
        source({ id: "mirror", available: true }),
        source({ id: "npmmirror", available: false }),
      ],
      config: { mode: "auto", source: "npmmirror" },
    });
    expect(pickFfmpegSourceId(partial, "npmmirror")).toBe("mirror");
    expect(pickFfmpegSourceId(partial, "mirror")).toBe("mirror");
    expect(availableFfmpegSourceCount(partial.sources)).toBe(1);
    expect(groupFfmpegSources(partial.sources).map(group => group.label)).toEqual(["更多加速线路"]);

    const full = statusFixture();
    expect(pickFfmpegSourceId(full, "mirror")).toBe("mirror");
    expect(pickFfmpegSourceId(full, "missing")).toBe("npmmirror");
    expect(groupFfmpegSources(full.sources).map(group => [group.label, group.sources.map(item => item.id)])).toEqual([
      ["常用线路", ["npmmirror", "github"]],
      ["更多加速线路", ["mirror"]],
    ]);

    expect(pickFfmpegSourceId(statusFixture({
      sources: [source({ id: "mirror", available: false })],
      config: { mode: "system", source: "npmmirror" },
    }), "mirror")).toBe("");
  });

  it("busy 阶段持续轮询且仅非安装阶段可取消，终态刷新状态并可重新开始", () => {
    const base = statusFixture();
    const selected = base.sources[0]!;
    expect(initialFfmpegDownloadState()).toEqual({ phase: "idle", received: 0 });

    for (const phase of ["downloading", "verifying", "installing"] as const) {
      expect(isFfmpegBusy(phase)).toBe(true);
      expect(shouldRefreshFfmpegAfterPhase(phase)).toBe(false);
      expect(canPollFfmpegProgress({ manageable: true, visible: true, aborted: false, busy: true })).toBe(true);
      expect(canCancelFfmpegDownload({ manageable: true, busy: true, phase })).toBe(phase !== "installing");
    }
    for (const phase of ["idle", "completed", "error", "cancelled"] as const) {
      expect(isFfmpegBusy(phase)).toBe(false);
      expect(shouldRefreshFfmpegAfterPhase(phase)).toBe(true);
      expect(canCancelFfmpegDownload({ manageable: true, busy: false, phase })).toBe(false);
    }

    expect(canPollFfmpegProgress({ manageable: false, visible: true, aborted: false, busy: true })).toBe(false);
    expect(canPollFfmpegProgress({ manageable: true, visible: false, aborted: false, busy: true })).toBe(false);
    expect(canPollFfmpegProgress({ manageable: true, visible: true, aborted: true, busy: true })).toBe(false);
    expect(canPollFfmpegProgress({ manageable: true, visible: true, aborted: false, busy: false })).toBe(false);
    expect(canCancelFfmpegDownload({ manageable: false, busy: true, phase: "downloading" })).toBe(false);

    expect(canStartFfmpegDownload({
      manageable: true, status: base, selectedSource: selected, loading: false, busy: false, submitting: false,
    })).toBe(true);
    expect(canStartFfmpegDownload({
      manageable: false, status: base, selectedSource: selected, loading: false, busy: false, submitting: false,
    })).toBe(false);
    expect(canStartFfmpegDownload({
      manageable: true, status: { ...base, supported: false }, selectedSource: selected, loading: false, busy: false, submitting: false,
    })).toBe(false);
    expect(canStartFfmpegDownload({
      manageable: true, status: base, selectedSource: { ...selected, available: false }, loading: false, busy: false, submitting: false,
    })).toBe(false);
    expect(canStartFfmpegDownload({
      manageable: true, status: base, selectedSource: undefined, loading: false, busy: false, submitting: false,
    })).toBe(false);
    expect(canStartFfmpegDownload({
      manageable: true, status: base, selectedSource: selected, loading: true, busy: false, submitting: false,
    })).toBe(false);
    expect(canStartFfmpegDownload({
      manageable: true, status: base, selectedSource: selected, loading: false, busy: true, submitting: false,
    })).toBe(false);
    expect(canStartFfmpegDownload({
      manageable: true, status: base, selectedSource: selected, loading: false, busy: false, submitting: true,
    })).toBe(false);

    expect(ffmpegDownloadPercentage({ phase: "downloading", received: 512, total: 1024 })).toBe(50);
    expect(ffmpegDownloadPercentage({ phase: "completed", received: 0 })).toBe(100);
    expect(ffmpegDownloadPercentage({ phase: "downloading", received: 10 })).toBe(0);
    expect(ffmpegDownloadPercentage({ phase: "downloading", received: 2048, total: 1024 })).toBe(100);
    expect(formatFfmpegBytes(512)).toBe("0.5 KB");
    expect(formatFfmpegBytes(2 * 1024 * 1024)).toBe("2.0 MB");
    expect(FFMPEG_PHASE_LABELS.installing).toBe("正在安装");
    expect(FFMPEG_PHASE_LABELS.cancelled).toBe("已取消");
  });
});
