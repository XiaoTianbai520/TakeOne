/**
 * 音视频播放入口：`<video>/<audio>` 不能携带 API 鉴权之外的 302 → 预签名直链由浏览器直接跟随。
 * 先发一个单字节 Range 请求跟随 302 并用 `response.url` 拿到最终预签名地址；
 * 若未发生跳转（同源兜底），则读取 blob 生成本地对象地址，保证登录态下仍能播放。
 */

export interface PlaybackFetchResponse {
  ok: boolean;
  status: number;
  url: string;
  blob(): Promise<Blob>;
}

export type PlaybackFetcher = (
  input: string,
  init: { headers: Record<string, string>; credentials: "same-origin" },
) => Promise<PlaybackFetchResponse>;

export interface PlaybackSource {
  url: string;
  objectUrl: boolean;
}

export async function resolvePlaybackSource(
  contentUrl: string,
  fetcher: PlaybackFetcher = fetch as unknown as PlaybackFetcher,
  createObjectUrl: (blob: Blob) => string = blob => URL.createObjectURL(blob),
): Promise<PlaybackSource> {
  const response = await fetcher(contentUrl, {
    headers: { Range: "bytes=0-0" },
    credentials: "same-origin",
  });
  if (!response.ok) throw new Error("无法加载播放地址");
  if (response.url && response.url !== contentUrl) {
    return { url: response.url, objectUrl: false };
  }
  const blob = await response.blob();
  return { url: createObjectUrl(blob), objectUrl: true };
}

/** 原件下载链接：同源 GET 302 到带 attachment 的预签名地址，由浏览器原生下载。 */
export function buildDownloadLink(asset: { id: string; name: string }): { href: string; download: string } {
  return {
    href: `/api/asset-library/assets/${encodeURIComponent(asset.id)}/content?download=1`,
    download: asset.name,
  };
}

/** 触发浏览器下载原件（同源链接携带登录态 Cookie，302 后由浏览器跟随到预签名地址）。 */
export function triggerDownload(asset: { id: string; name: string }): void {
  const { href, download } = buildDownloadLink(asset);
  const anchor = document.createElement("a");
  anchor.href = href;
  anchor.download = download;
  anchor.rel = "noopener";
  anchor.style.display = "none";
  document.body.appendChild(anchor);
  anchor.click();
  anchor.remove();
}
