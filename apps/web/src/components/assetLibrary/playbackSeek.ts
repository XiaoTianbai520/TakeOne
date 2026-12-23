/**
 * #38 成片回放定位的纯逻辑：时间点解析、时长夹取与显示格式化（不依赖 DOM，便于单测）。
 * 只计算目标时间点，不读取或修改播放器状态；真正设置 media.currentTime 由组件完成。
 */

export type TimecodeParseResult =
  | { ok: true; seconds: number }
  | { ok: false; reason: "empty" | "negative" | "format" };

const INTEGER_RE = /^\d+$/;
const DECIMAL_RE = /^\d+(?:\.\d+)?$/;

/** 解析 "ss"、"ss.s"、"mm:ss(.s)"、"hh:mm:ss(.s)" 时间点到相对秒数；不合法时给出可读原因。 */
export function parseTimecode(raw: string | null | undefined): TimecodeParseResult {
  const trimmed = (raw ?? "").trim();
  if (!trimmed) return { ok: false, reason: "empty" };
  if (trimmed.startsWith("-")) return { ok: false, reason: "negative" };
  const parts = trimmed.split(":");
  if (parts.length > 3) return { ok: false, reason: "format" };

  if (parts.length === 1) {
    if (!DECIMAL_RE.test(parts[0])) return { ok: false, reason: "format" };
    return { ok: true, seconds: Number(parts[0]) };
  }

  const last = parts[parts.length - 1];
  if (!DECIMAL_RE.test(last)) return { ok: false, reason: "format" };
  const lastInt = last.split(".")[0];
  if (lastInt.length > 2) return { ok: false, reason: "format" };
  const seconds = Number(last);
  if (seconds >= 60) return { ok: false, reason: "format" };

  if (parts.length === 2) {
    if (!INTEGER_RE.test(parts[0])) return { ok: false, reason: "format" };
    return { ok: true, seconds: Number(parts[0]) * 60 + seconds };
  }

  if (!INTEGER_RE.test(parts[0])) return { ok: false, reason: "format" };
  const minutePart = parts[1];
  if (!INTEGER_RE.test(minutePart) || minutePart.length > 2) return { ok: false, reason: "format" };
  const minutes = Number(minutePart);
  if (minutes >= 60) return { ok: false, reason: "format" };
  return { ok: true, seconds: Number(parts[0]) * 3600 + minutes * 60 + seconds };
}

/** 把目标秒数夹取到 [0, durationSeconds]；时长未知（缺失/非正/非有限）时只保证非负。 */
export function clampSeekSeconds(seconds: number, durationSeconds?: number | null): number {
  if (!Number.isFinite(seconds)) return 0;
  const nonNegative = Math.max(0, seconds);
  if (typeof durationSeconds === "number" && Number.isFinite(durationSeconds) && durationSeconds > 0) {
    return Math.min(nonNegative, durationSeconds);
  }
  return nonNegative;
}

function pad2(value: number): string {
  return String(value).padStart(2, "0");
}

/** 播放秒数 → "m:ss" 或 "h:mm:ss"；非整秒按十分位截断并追加 ".d"。 */
export function formatPlaybackTime(seconds: number | null | undefined): string {
  if (typeof seconds !== "number" || !Number.isFinite(seconds) || seconds <= 0) return "0:00";
  const totalTenths = Math.floor(seconds * 10 + 1e-6);
  const totalSeconds = Math.floor(totalTenths / 10);
  const tenth = totalTenths % 10;
  const hours = Math.floor(totalSeconds / 3600);
  const minutes = Math.floor((totalSeconds % 3600) / 60);
  const secs = totalSeconds % 60;
  const base = hours > 0 ? `${hours}:${pad2(minutes)}:${pad2(secs)}` : `${minutes}:${pad2(secs)}`;
  return tenth > 0 ? `${base}.${tenth}` : base;
}
