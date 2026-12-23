import { beforeEach, describe, expect, it, vi } from "vitest";
import axios from "axios";
import {
  FFMPEG_API_PATHS,
  FFMPEG_PHASE_LABELS,
  availableFfmpegSourceCount,
  canCancelFfmpegDownload,
  canPollFfmpegProgress,
  canStartFfmpegDownload,
  cancelFfmpegDownload,
  fetchFfmpegProgress,
  fetchFfmpegStatus,
  ffmpegDownloadPercentage,
  ffmpegErrorMessage,
  formatFfmpegBytes,
  groupFfmpegSources,
  initialFfmpegDownloadState,
  isFfmpegBusy,
  isFfmpegFullStatus,
  pickFfmpegSourceId,
  shouldRefreshFfmpegAfterPhase,
  startFfmpegDownload,
  type FfmpegDownloadState,
  type FfmpegSource,
  type FfmpegStatus,
} from "@/components/settings/panels/pluginMarket/ffmpegApi";

vi.mock("axios", () => ({
  default: {
    get: vi.fn(),
    post: vi.fn(),
    isAxiosError: vi.fn((value: unknown) => Boolean(value && typeof value === "object" && "isAxiosError" in value)),
    interceptors: { response: { use: vi.fn() } },
  },
}));

vi.mock("@/lib/http", () => ({
  workspaceHeaders: { "x-takeone-workspace": "1" },
}));

const HEADERS = { headers: { "x-takeone-workspace": "1" } };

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
  beforeEach(() => {
    vi.clearAllMocks();
  });

  it("仅使用切换后保留的设置接口，不调用旧 /api/ffmpeg/execute", async () => {
    expect(Object.values(FFMPEG_API_PATHS)).toEqual([
      "/api/ffmpeg/status",
      "/api/ffmpeg/progress",
      "/api/ffmpeg/download",
      "/api/ffmpeg/cancel",
    ]);
    expect(JSON.stringify(FFMPEG_API_PATHS)).not.toContain("/api/ffmpeg/execute");

    const signal = new AbortController().signal;
    const full = statusFixture();
    vi.mocked(axios.get).mockResolvedValueOnce({ data: { code: 200, data: full } });
    await expect(fetchFfmpegStatus(signal)).resolves.toEqual(full);
    expect(axios.get).toHaveBeenCalledWith("/api/ffmpeg/status", { ...HEADERS, signal });

    const downloading: FfmpegDownloadState = { phase: "downloading", file: "ffmpeg", received: 512, total: 1024 };
    vi.mocked(axios.get).mockResolvedValueOnce({ data: { code: 200, data: downloading } });
    await expect(fetchFfmpegProgress(signal)).resolves.toEqual(downloading);
    expect(axios.get).toHaveBeenCalledWith("/api/ffmpeg/progress", { ...HEADERS, signal });

    vi.mocked(axios.post).mockResolvedValueOnce({
      data: { code: 200, data: downloading, message: "已开始下载 FFmpeg" },
    });
    await expect(startFfmpegDownload("npmmirror")).resolves.toEqual(downloading);
    expect(axios.post).toHaveBeenCalledWith("/api/ffmpeg/download", { source: "npmmirror" }, HEADERS);

    const cancelled: FfmpegDownloadState = { phase: "cancelled", received: 0 };
    vi.mocked(axios.post).mockResolvedValueOnce({
      data: { code: 200, data: cancelled, message: "已取消下载" },
    });
    await expect(cancelFfmpegDownload()).resolves.toEqual(cancelled);
    expect(axios.post).toHaveBeenCalledWith("/api/ffmpeg/cancel", {}, HEADERS);

    const allowed: string[] = Object.values(FFMPEG_API_PATHS);
    const urls = [...vi.mocked(axios.get).mock.calls, ...vi.mocked(axios.post).mock.calls].map(call => String(call[0]));
    expect(urls.every(url => allowed.includes(url))).toBe(true);
    expect(urls).not.toContain("/api/ffmpeg/execute");
  });

  it("解析管理员完整状态与普通成员就绪响应，并优先透出服务端错误原因", async () => {
    vi.mocked(axios.get).mockResolvedValueOnce({ data: { code: 200, data: { ready: true } } });
    const readiness = await fetchFfmpegStatus();
    expect(readiness).toEqual({ ready: true });
    expect(isFfmpegFullStatus(readiness)).toBe(false);
    expect(isFfmpegFullStatus(statusFixture())).toBe(true);
    expect(isFfmpegFullStatus(undefined)).toBe(false);

    vi.mocked(axios.get).mockResolvedValueOnce({ data: { code: 403, data: null, message: "需要系统管理员权限" } });
    await expect(fetchFfmpegProgress()).rejects.toThrow("需要系统管理员权限");
    vi.mocked(axios.get).mockResolvedValueOnce({ data: { code: 500, data: null } });
    await expect(fetchFfmpegStatus()).rejects.toThrow("读取 FFmpeg 状态失败");
    vi.mocked(axios.get).mockResolvedValueOnce({ data: { code: 500, data: null } });
    await expect(fetchFfmpegProgress()).rejects.toThrow("读取下载进度失败");
    vi.mocked(axios.post).mockResolvedValueOnce({
      data: { code: 400, data: null, message: "此下载源暂不可用，请选择其他下载源" },
    });
    await expect(startFfmpegDownload("missing")).rejects.toThrow("此下载源暂不可用，请选择其他下载源");
    vi.mocked(axios.post).mockResolvedValueOnce({ data: { code: 403, data: null, message: "需要系统管理员权限" } });
    await expect(cancelFfmpegDownload()).rejects.toThrow("需要系统管理员权限");
    vi.mocked(axios.post).mockResolvedValueOnce({ data: { code: 500, data: null } });
    await expect(cancelFfmpegDownload()).rejects.toThrow("操作失败");

    expect(ffmpegErrorMessage({
      isAxiosError: true,
      message: "Request failed with status code 403",
      response: { status: 403, data: { message: "需要系统管理员权限" } },
    })).toBe("需要系统管理员权限");
    expect(ffmpegErrorMessage({ isAxiosError: true, message: "Network Error" })).toBe("Network Error");
    expect(ffmpegErrorMessage(new Error("连接中断"))).toBe("连接中断");
    expect(ffmpegErrorMessage({})).toBe("操作失败");
  });
});

describe("安装、进度与取消状态机", () => {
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
