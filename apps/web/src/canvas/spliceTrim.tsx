import { Button, Input } from "@heroui/react";
import { useId, useState } from "react";
import { clock } from "./overlay";

type Trim = { startMs: number; endMs: number };
type Draft = { startMs: string; endMs: string; error?: string; invalidField?: keyof Trim };

export function trimDuration(totalMs: number) {
  const fraction = totalMs % 1000;
  return clock(totalMs / 1000) + (fraction ? "." + String(fraction).padStart(3, "0") : "");
}

// 先检查文本精度，不能把非整毫秒的输入舍入成合法区间。
function milliseconds(value: string) {
  if (!/^-?(?:\d+|\d*\.\d{1,3})$/.test(value)) return NaN;
  const [seconds, fraction = ""] = value.split(".");
  const ms = Number(seconds + fraction.padEnd(3, "0"));
  return Number.isSafeInteger(ms) ? ms : NaN;
}

// 原生 number 会把粘贴的「3..45」过滤为「3.45」。保留原文再校验，步进只对整毫秒生效。
function TrimField({ name, value, disabled, errorId, change }: {
  name: string; value: string; disabled: boolean; errorId?: string; change: (value: string) => void;
}) {
  const id = useId();
  const ms = milliseconds(value);
  function step(delta: number) {
    if (Number.isSafeInteger(ms + delta)) change(String((ms + delta) / 1000));
  }
  return <div className="flex items-center gap-1">
    <label htmlFor={id}>{name}</label>
    <div className="relative group">
      <Input id={id} disabled={disabled} type="text" inputMode="decimal" role="spinbutton"
        aria-label={name + " 秒"} aria-valuenow={Number.isFinite(ms) ? ms / 1000 : undefined}
        aria-invalid={!!errorId} aria-describedby={errorId}
        className="!h-[31px] !w-[94px] !bg-surface !rounded-[9px] !pl-[9px] !pr-[24px] !text-[13px] !shadow-none"
        value={value} onChange={e => change(e.target.value)}
        onKeyDown={event => {
          if (event.key === "ArrowUp" || event.key === "ArrowDown") {
            event.preventDefault();
            step(event.key === "ArrowUp" ? 100 : -100);
          }
        }} />
      <div className="absolute top-0 right-1 grid opacity-0 group-hover:opacity-100 group-focus-within:opacity-100">
        {[100,-100].map(delta => (
          <Button key={delta} variant="ghost" excludeFromTabOrder isDisabled={disabled || !Number.isFinite(ms)}
            className="!min-h-0 !h-[15px] !w-5 !min-w-0 !p-0 !bg-transparent !rounded-sm"
            aria-label={(delta > 0 ? "增加" : "减少") + name + " 0.1 秒"}
            onClick={() => step(delta)}>{delta > 0 ? "▴" : "▾"}</Button>
        ))}
      </div>
    </div>
    秒
  </div>;
}

export function useSpliceTrim(
  ids: string[], active: string, cut: Trim, durationMs: number, change: (trim: Trim) => void, disabled = false,
) {
  const errorId = useId();
  // 按片段保留未改完的输入。只把两个端点都合法的区间交给播放器和提交逻辑。
  const [drafts, setDrafts] = useState(new Map<string, Draft>());
  const draft: Draft = drafts.get(active) ?? { startMs: String(cut.startMs / 1000), endMs: String(cut.endMs / 1000) };
  const invalid = draft.error ? active : ids.find(id => drafts.get(id)?.error);
  function edit(key: keyof Trim, value: string) {
    const next = { ...draft, [key]: value };
    const startMs = milliseconds(next.startMs);
    const endMs = milliseconds(next.endMs);
    if (!Number.isFinite(startMs) || !Number.isFinite(endMs)) {
      next.invalidField = !Number.isFinite(startMs) ? "startMs" : "endMs";
      next.error = "请输入秒数，最多保留三位小数";
    } else if (startMs < 0 || endMs > durationMs || startMs >= endMs) {
      next.invalidField = startMs < 0 ? "startMs" : endMs > durationMs ? "endMs" : key;
      next.error = `请满足 0 ≤ 起点 < 终点 ≤ ${durationMs / 1000} 秒`;
    } else {
      next.invalidField = undefined;
      next.error = undefined;
      change({ startMs, endMs });
    }
    setDrafts(new Map(drafts).set(active, next));
  }
  const fields = (["startMs", "endMs"] as const).map(key => (
    <TrimField key={key} name={key === "startMs" ? "起点" : "终点"} disabled={disabled}
      value={draft[key]} errorId={draft.invalidField === key ? errorId : undefined} change={value => edit(key,value)} />
  ));
  const error = invalid && <small id={errorId} role="alert">
    第 {ids.indexOf(invalid) + 1} 段 · {drafts.get(invalid)?.error}
  </small>;
  return { fields, error };
}
