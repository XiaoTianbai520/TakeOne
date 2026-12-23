import { describe, expect, it, vi } from "vitest";
import {
  buildDownloadLink,
  resolvePlaybackSource,
  type PlaybackFetchResponse,
} from "@/components/assetLibrary/playback";

function response(partial: Partial<PlaybackFetchResponse>): PlaybackFetchResponse {
  return {
    ok: true,
    status: 206,
    url: "/api/asset-library/assets/1/content",
    blob: async () => new Blob(["x"]),
    ...partial,
  };
}

describe("playback", () => {
  it("跟随 302 取最终预签名直链，不下载大文件", async () => {
    const fetcher = vi.fn(async () =>
      response({ url: "http://192.168.1.102:9000/takeone-assets/obj?X-Amz-Signature=abc" }),
    );
    const result = await resolvePlaybackSource("/api/asset-library/assets/1/content", fetcher);
    expect(result).toEqual({
      url: "http://192.168.1.102:9000/takeone-assets/obj?X-Amz-Signature=abc",
      objectUrl: false,
    });
    expect(fetcher).toHaveBeenCalledWith("/api/asset-library/assets/1/content", {
      headers: { Range: "bytes=0-0" },
      credentials: "same-origin",
    });
  });

  it("同源兜底时转成 blob 地址", async () => {
    const blob = new Blob(["hello"]);
    const fetcher = vi.fn(async () =>
      response({ url: "/api/asset-library/assets/1/content", blob: async () => blob }),
    );
    const createObjectUrl = vi.fn(() => "blob:fake-url");
    const result = await resolvePlaybackSource(
      "/api/asset-library/assets/1/content",
      fetcher,
      createObjectUrl,
    );
    expect(result).toEqual({ url: "blob:fake-url", objectUrl: true });
    expect(createObjectUrl).toHaveBeenCalledWith(blob);
  });

  it("鉴权或网络失败时抛出可读错误", async () => {
    const fetcher = vi.fn(async () => response({ ok: false, status: 403, url: "" }));
    await expect(
      resolvePlaybackSource("/api/asset-library/assets/1/content", fetcher),
    ).rejects.toThrow("无法加载播放地址");
  });

  it("构造原件下载链接", () => {
    expect(buildDownloadLink({ id: "5", name: "成片 01.mp4" })).toEqual({
      href: "/api/asset-library/assets/5/content?download=1",
      download: "成片 01.mp4",
    });
  });
});
