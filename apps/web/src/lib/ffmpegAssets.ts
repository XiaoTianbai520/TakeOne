import { EventSourceParserStream } from "eventsource-parser/stream";
import type { AssetItemVO } from "./assetsApi";
import { guardedFetch, workspaceHeaders } from "./http";

export async function concatenateVideos(projectId: number, inputAssetIds: string[], signal: AbortSignal, onProgress: (progress: number) => void) {
  const response = await guardedFetch("/api/ffmpeg/execute", {
    method: "POST", headers: { "Content-Type": "application/json", ...workspaceHeaders }, signal,
    body: JSON.stringify({
      projectId, inputAssetIds, requestId: crypto.randomUUID(), outputName: "成片合成", outputExtension: "mp4",
      calls: [], operation: { method: "concat", args: [] },
    }),
  });
  if (response.status === 424) throw new Error("服务器尚未配置 FFmpeg");
  if (!response.ok || !response.body || !response.headers.get("Content-Type")?.includes("text/event-stream")) throw new Error("无法启动成片合成");
  const reader = response.body.pipeThrough(new TextDecoderStream()).pipeThrough(new EventSourceParserStream()).getReader();
  try {
    while (true) {
      const { done, value } = await reader.read();
      if (done) break;
      const event = JSON.parse(value.data) as {
        event: string; args?: { percent?: number; outputAsset?: AssetItemVO }[]; outputAsset?: AssetItemVO;
      };
      if (event.event === "progress") {
        const percent = event.args?.[0]?.percent;
        if (typeof percent === "number" && Number.isFinite(percent)) onProgress(Math.min(99, Math.max(0, Math.round(percent))));
      } else if (event.event === "end") {
        const output = event.outputAsset ?? event.args?.find(item => item?.outputAsset)?.outputAsset;
        if (output?.id) return output;
        break;
      } else if (event.event === "error") {
        throw new Error("合成失败，请检查所选视频的分辨率、帧率和音轨是否一致");
      }
    }
    throw new Error("服务端尚未返回入库成片");
  } finally {
    await reader.cancel().catch(() => undefined);
  }
}
