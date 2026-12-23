import { describe, expect, it } from "vitest";
import { clampSeekSeconds, formatPlaybackTime, parseTimecode } from "@/components/assetLibrary/playbackSeek";

describe("playbackSeek", () => {
  it("解析纯秒数、mm:ss 与 hh:mm:ss（带小数）时间点", () => {
    expect(parseTimecode("5")).toEqual({ ok: true, seconds: 5 });
    expect(parseTimecode(" 5.5 ")).toEqual({ ok: true, seconds: 5.5 });
    expect(parseTimecode("75")).toEqual({ ok: true, seconds: 75 });
    expect(parseTimecode("0:00")).toEqual({ ok: true, seconds: 0 });
    expect(parseTimecode("00:05")).toEqual({ ok: true, seconds: 5 });
    expect(parseTimecode("1:05.5")).toEqual({ ok: true, seconds: 65.5 });
    expect(parseTimecode("01:02:03")).toEqual({ ok: true, seconds: 3723 });
    expect(parseTimecode("1:00:00.25")).toEqual({ ok: true, seconds: 3600.25 });
  });

  it("空值、负值与非法格式分别给出可读原因", () => {
    expect(parseTimecode("")).toEqual({ ok: false, reason: "empty" });
    expect(parseTimecode("   ")).toEqual({ ok: false, reason: "empty" });
    expect(parseTimecode(null)).toEqual({ ok: false, reason: "empty" });
    expect(parseTimecode("-5")).toEqual({ ok: false, reason: "negative" });
    expect(parseTimecode("-00:01")).toEqual({ ok: false, reason: "negative" });
    for (const bad of ["abc", "5s", "1::2", "1:2:3:4", "0:65", "12:60", "1:60:00", "5.", ".5", "1:2.5.6", "1 2"]) {
      expect(parseTimecode(bad)).toEqual({ ok: false, reason: "format" });
    }
  });

  it("定位目标按已知时长夹取，缺失时长时不做上界夹取", () => {
    expect(clampSeekSeconds(7, 10)).toBe(7);
    expect(clampSeekSeconds(12, 10)).toBe(10);
    expect(clampSeekSeconds(-3, 10)).toBe(0);
    expect(clampSeekSeconds(7, null)).toBe(7);
    expect(clampSeekSeconds(7, undefined)).toBe(7);
    expect(clampSeekSeconds(7, 0)).toBe(7);
    expect(clampSeekSeconds(7, -1)).toBe(7);
    expect(clampSeekSeconds(Number.NaN, 10)).toBe(0);
    expect(clampSeekSeconds(Number.POSITIVE_INFINITY, 10)).toBe(0);
  });

  it("把当前播放秒数格式化为 m:ss 或 h:mm:ss，非整秒保留一位小数", () => {
    expect(formatPlaybackTime(0)).toBe("0:00");
    expect(formatPlaybackTime(5)).toBe("0:05");
    expect(formatPlaybackTime(5.5)).toBe("0:05.5");
    expect(formatPlaybackTime(65)).toBe("1:05");
    expect(formatPlaybackTime(3661.2)).toBe("1:01:01.2");
    expect(formatPlaybackTime(59.99)).toBe("0:59.9");
    expect(formatPlaybackTime(-3)).toBe("0:00");
    expect(formatPlaybackTime(Number.NaN)).toBe("0:00");
    expect(formatPlaybackTime(null)).toBe("0:00");
  });
});
