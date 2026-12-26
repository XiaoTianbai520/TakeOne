export const frameLabels = { first: "首帧", current: "当前帧", last: "尾帧" };
export type FramePosition = keyof typeof frameLabels;
export type FrameHandler = (image: Blob, position: FramePosition, signal: AbortSignal) => Promise<void>;

function decode(video: HTMLVideoElement, src: string, time: number, signal: AbortSignal) {
  return new Promise<void>((resolve, reject) => {
    const cleanup = new AbortController();
    const options = { signal: cleanup.signal };
    function finish(error?: Error) {
      clearTimeout(timer);
      cleanup.abort();
      if (error) reject(error);
      else resolve();
    }
    const timer = setTimeout(() => finish(new Error("截帧超时，请重试")), 15000);
    signal.addEventListener("abort", () => finish(signal.reason), options);
    video.addEventListener("error", () => finish(new Error("视频解码失败")), options);
    // loadeddata 可能先于解码器提供实际像素，首帧也显式定位并等待 seeked。
    video.addEventListener("loadedmetadata", () => { video.currentTime = time; }, options);
    video.addEventListener("seeked", () => finish(), options);
    video.src = src;
  });
}

// 首尾帧独立解码。当前帧在点击时同步取像素，播放进度不变。
export async function captureFrame(video: HTMLVideoElement, position: FramePosition, signal: AbortSignal) {
  signal.throwIfAborted();
  const source = position === "current" ? video : document.createElement("video");
  try {
    if (source !== video) {
      const time = position === "first" ? 0 : Math.max(0, video.duration - 0.001);
      await decode(source, video.currentSrc, time, signal);
    }
    signal.throwIfAborted();
    const canvas = document.createElement("canvas");
    canvas.width = source.videoWidth;
    canvas.height = source.videoHeight;
    const context = canvas.getContext("2d");
    if (!context || !canvas.width || !canvas.height || source.seeking || source.readyState < 2) {
      throw new Error("视频帧尚未就绪");
    }
    context.drawImage(source, 0, 0);
    return await new Promise<Blob>((resolve, reject) => canvas.toBlob(
      blob => blob ? resolve(blob) : reject(new Error("生成截帧失败")), "image/png",
    ));
  } finally {
    if (source !== video) {
      source.removeAttribute("src");
      source.load();
    }
  }
}
