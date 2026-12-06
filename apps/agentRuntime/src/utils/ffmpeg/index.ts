import { join } from "node:path";
import { createFfmpeg, getToolStatus, target } from "@toonflow/ffmpeg";
import type { FfmpegMode } from "@toonflow/ffmpeg";
import { translateError } from "@/lib/messages";

// FFmpeg 为服务器级共享二进制（data/ffmpeg），所有用户共用同一份运行环境。
const directory = join(process.env.TOONFLOW_DATA_DIR ?? join(import.meta.dirname, "../../../../../data"), "ffmpeg", target);

// 与 Java 使用同一部署配置，所有账号按相同策略查找工具。
const configuredMode = process.env.TAKEONE_FFMPEG_MODE;
const mode: FfmpegMode = configuredMode === "download" || configuredMode === "system" ? configuredMode : "auto";

export async function createWorkspaceFfmpeg(cwd: string, signal?: AbortSignal) {
  signal?.throwIfAborted();
  const tools = await getToolStatus(directory, mode, translateError);
  signal?.throwIfAborted();
  if (!tools.ffmpeg.path || tools.ffmpeg.error || !tools.ffprobe.path || tools.ffprobe.error) {
    throw Object.assign(new Error("当前操作需要 FFmpeg，请联系系统管理员配置服务器环境后重试。"), {
      name: "FfmpegRequiredError", code: "FFMPEG_REQUIRED", status: 424,
    });
  }
  const ffmpeg = createFfmpeg(cwd);
  ffmpeg.setFfmpegPath(tools.ffmpeg.path);
  ffmpeg.setFfprobePath(tools.ffprobe.path);
  return ffmpeg;
}

// 估价探测只需要 ffprobe 且不允许触发安装提示：缺工具时静默降级为不探测。
export async function getProbePath() {
  const tools = await getToolStatus(directory, mode, translateError);
  return tools.ffprobe.error ? null : tools.ffprobe.path;
}
