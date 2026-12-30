import { Button, Input } from "@heroui/react";
import { Pause, Play } from "lucide-react";
import { useEffect, useRef, useState } from "react";
import { clock } from "./overlay";
import { trimDuration } from "./spliceTrim";
import { useNodeUrl } from "./nodeMedia";
import type { Cut } from "./splice";

export const duration = (cuts: Cut[]) => cuts.reduce((n,c) => n + c.endMs - c.startMs, 0);

export function Sequence({ cuts, ratio, mute, disabled }: { cuts: Cut[]; ratio: number; mute: boolean; disabled: boolean }) {
  const [index, select] = useState(0);
  const [playing, play] = useState(false);
  const [time, tick] = useState(0);
  const [error, report] = useState("");
  const ref = useRef<HTMLVideoElement>(null);
  const pending = useRef(0);
  const cut = cuts[index];
  const url = useNodeUrl(cut.file);
  const total = duration(cuts);
  const current = Math.min(total, duration(cuts.slice(0, index)) + time);
  function seek(offset: number) {
    let i = 0;
    while (i < cuts.length - 1 && offset >= cuts[i].endMs - cuts[i].startMs) {
      offset -= cuts[i].endMs - cuts[i].startMs;
      i++;
    }
    if (i === index && ref.current?.readyState) ref.current.currentTime = (cut.startMs + offset) / 1000;
    else pending.current = offset;
    tick(offset);
    select(i);
  }
  useEffect(() => {
    const v = ref.current!;
    if (!playing || !url) return;
    let active = true;
    let frame: number;
    function advance() {
      if (!active) return;
      const elapsed = v.currentTime * 1000 - cut.startMs;
      if (!v.seeking && (v.ended || elapsed >= cut.endMs - cut.startMs)) {
        v.pause();
        if (index + 1 === cuts.length) {
          play(false);
          seek(0);
        } else {
          tick(0);
          select(index + 1);
        }
        return;
      }
      if (!v.seeking) tick(Math.max(0,elapsed));
      frame = requestAnimationFrame(advance);
    }
    void v.play().then(advance, () => {
      if (active) { play(false); report("无法播放预览，请检查片段后重试"); }
    });
    return () => {
      active = false;
      cancelAnimationFrame(frame);
      v.pause();
    };
  }, [url, cut, playing]);
  return <div className="nc-sequence nodrag">
    <video key={cut.nodeId} ref={ref} muted={mute} src={url} playsInline aria-label="拼接预览"
      style={{ aspectRatio: ratio }}
      onLoadedMetadata={e => {
        e.currentTarget.currentTime = (cut.startMs + pending.current) / 1000;
        pending.current = 0;
      }}
      onError={() => { play(false); report("无法读取视频，请检查格式或访问权限"); }} />
    <div className="nc-row">
      <Button variant="ghost" isDisabled={!url || disabled}
        aria-label={playing ? "暂停预览" : "播放预览"}
        onClick={() => { if (current >= total) seek(0); report(""); play(!playing); }}>
        {playing ? <Pause size={16} /> : <Play size={16} />}
      </Button>
      <Input type="range" aria-label="预览进度" className="!h-auto !bg-transparent !p-0 !shadow-none disabled:!opacity-100"
        disabled={disabled} min={0} max={total/1000} step={0.1} value={current/1000}
        onChange={e => seek(Number(e.target.value) * 1000)} />
      <small>{clock(current / 1000)} / {trimDuration(total)}</small>
    </div>
    {(url === "" || error) && <p role="alert">{error || "无法读取视频，请检查访问权限"}</p>}
  </div>;
}
