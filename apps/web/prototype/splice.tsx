import { useMemo, useRef, useState, useEffect, type ReactNode } from "react";
import { createPortal } from "react-dom";
import { Play, Pause, ChevronLeft, ChevronRight, X, GripVertical } from "lucide-react";
import { clips } from "./media";

export type Cut = {
  id: string;
  name: string;
  path: string;
  start: number;
  end: number;
  length: number;
  ratio: number;
  children?: Cut[];
  muted?: boolean;
};
export function Overlay({ title, close, children }: { title: string; close: () => void; children: ReactNode }) {
  const el = useRef<HTMLDialogElement>(null);
  useEffect(() => {
    const dialog = el.current!;
    dialog.showModal();
    return () => dialog.close();
  }, []);
  return createPortal(
    <dialog
      ref={el}
      aria-label={title}
      onCancel={close}
      onKeyDown={(e) => e.stopPropagation()}
      className="nc-modal nc"
      onClick={(e) => {
        if (e.target === el.current) close();
      }}>
      <div>
        <header>
          <strong>{title}</strong>
          <button onClick={close} aria-label="关闭窗口">
            <X size={18} />
          </button>
        </header>
        {children}
      </div>
    </dialog>,
    document.body,
  );
}
export function clock(sec: number) {
  return [Math.floor(sec / 60), Math.floor(sec % 60)].map((n) => String(n).padStart(2, "0")).join(":");
}
export function source(path: string) {
  return clips[path.split("/").pop()!] ?? path;
}
function flatten(c: Cut): Cut[] {
  if (!c.children) return [c];
  let time = 0;
  return c.children.flatMap((part) => {
    const cursor = time;
    time += part.end - part.start;
    if (cursor >= c.end || time <= c.start) return [];
    return flatten({
      ...part,
      id: c.id + "-" + part.id,
      muted: c.muted || part.muted,
      start: part.start + Math.max(0, c.start - cursor),
      end: part.end - Math.max(0, time - c.end),
    });
  });
}
export function Sequence({ cuts: items, ratio, mute }: { cuts: Cut[]; ratio: number; mute: boolean }) {
  const cuts = useMemo(() => items.flatMap(flatten), [items]);
  const [index, select] = useState(0),
    [playing, play] = useState(false),
    [time, tick] = useState(0);
  const ref = useRef<HTMLVideoElement>(null),
    pending = useRef(0);
  const cut = cuts[index] ?? cuts[0];
  const sum = (list: Cut[]) => list.reduce((n, c) => n + c.end - c.start, 0);
  const total = sum(cuts);
  useEffect(() => {
    const video = ref.current!;
    video.currentTime = cut.start + pending.current;
    tick(pending.current);
    pending.current = 0;
    if (playing)
      void video.play().catch(() => {
        if (ref.current === video) play(false);
      });
  }, [cut, index]);
  function next() {
    if (index + 1 < cuts.length) select(index + 1);
    else {
      play(false);
      ref.current?.pause();
      select(0);
      tick(0);
      ref.current!.currentTime = cuts[0].start;
    }
  }
  return (
    <div className="nc-sequence nodrag">
      <video
        key={cut.id}
        ref={ref}
        muted={mute || !!cut.muted}
        src={source(cut.path)}
        style={{ aspectRatio: ratio }}
        playsInline
        onTimeUpdate={(e) => {
          const v = e.currentTarget;
          if (v.currentTime >= cut.end && !v.ended && !v.paused) next();
          else tick(Math.max(0, v.currentTime - cut.start));
        }}
        onEnded={next}
      />
      <div className="nc-row">
        <button
          aria-label={playing ? "暂停预览" : "播放预览"}
          onClick={() => {
            const v = ref.current!;
            if (playing) v.pause();
            else void v.play().catch(() => play(false));
            play(!playing);
          }}>
          {playing ? <Pause size={16} /> : <Play size={16} />}
        </button>
        <input
          type="range"
          aria-label="预览进度"
          min={0}
          max={total}
          step={0.1}
          value={Math.min(total, sum(cuts.slice(0, index)) + time)}
          onChange={(e) => {
            let t = Number(e.target.value);
            let i = 0;
            while (i < cuts.length - 1 && t >= cuts[i].end - cuts[i].start) {
              t -= cuts[i].end - cuts[i].start;
              i++;
            }
            if (i !== index) {
              pending.current = t;
              select(i);
            } else if (ref.current) {
              ref.current.currentTime = cuts[i].start + t;
              tick(t);
            }
          }}
        />
        <small>
          {clock(sum(cuts.slice(0, index)) + time)} / {clock(total)}
        </small>
      </div>
    </div>
  );
}
export function Splice({
  initial,
  finish,
  close,
}: {
  initial: Cut[];
  finish: (list: Cut[], ratio: number, mute: boolean) => void;
  close: () => void;
}) {
  const [list, update] = useState(initial),
    [frame, setFrame] = useState("auto"),
    [sound, setSound] = useState(true),
    [active, pick] = useState(initial[0].id);
  const cut = list.find((c) => c.id === active)!;
  const ratio = frame === "auto" ? list[0].ratio : Number(frame);
  function move(i: number, j: number) {
    if (i === j || i < 0 || j < 0 || j >= list.length) return;
    const next = list.slice();
    next.splice(j, 0, ...next.splice(i, 1));
    update(next);
  }
  return (
    <Overlay title="拼接视频" close={close}>
      <Sequence key={list.map((c) => c.id).join()} cuts={list} ratio={ratio} mute={!sound} />
      <div className="nc-row">
        <strong>视频片段 · {list.length}</strong>
        <small>拖动调整顺序</small>
      </div>
      <div className="nc-strip">
        {list.map((c, i) => (
          <div
            key={c.id}
            data-active={active === c.id}
            draggable
            onDragStart={(e) => e.dataTransfer.setData("text/plain", String(i))}
            onDragOver={(e) => e.preventDefault()}
            onDrop={(e) => {
              e.preventDefault();
              move(Number(e.dataTransfer.getData("text/plain")), i);
            }}>
            <button className="nc-shot" onClick={() => pick(c.id)}>
              <video muted preload="metadata" src={source(c.path) + "#t=" + c.start} />
              <span>
                <GripVertical size={13} />
                {c.name}
              </span>
            </button>
            <div className="nc-row">
              <button aria-label={"前移 " + c.name} disabled={!i} onClick={() => move(i, i - 1)}>
                <ChevronLeft size={14} />
              </button>
              <small>{+(c.end - c.start).toFixed(1)} 秒</small>
              <button aria-label={"后移 " + c.name} disabled={i === list.length - 1} onClick={() => move(i, i + 1)}>
                <ChevronRight size={14} />
              </button>
            </div>
          </div>
        ))}
      </div>
      <div className="nc-row nc-trim">
        <span>{cut.name}</span>
        {(["start", "end"] as const).map((k) => {
          const min = k === "start" ? 0 : cut.start + 0.2,
            max = k === "start" ? cut.end - 0.2 : cut.length;
          return (
            <label key={k}>
              {k === "start" ? "起点" : "终点"}{" "}
              <input
                type="number"
                min={min}
                max={max}
                step={0.1}
                value={cut[k]}
                onChange={(e) => {
                  let n = +e.target.value;
                  update(
                    list.map((item) => (item.id === active ? { ...item, [k]: +Math.min(max, Math.max(min, n)).toFixed(2) } : item)),
                  );
                }}
              />{" "}
              秒
            </label>
          );
        })}
      </div>
      <div className="nc-row">
        <label>
          <input type="checkbox" checked={sound} onChange={(e) => setSound(e.target.checked)} /> 保留原声
        </label>
        <label>
          画幅{" "}
          <select value={frame} onChange={(e) => setFrame(e.target.value)}>
            <option value="auto">跟随首个视频</option>
            <option value={16 / 9}>16:9</option>
            <option value={9 / 16}>9:16</option>
            <option value="1">1:1</option>
          </select>
        </label>
      </div>
      <footer className="nc-row">
        <small>1080P · 30 FPS · MP4　模拟拼接</small>
        <button onClick={close}>取消</button>
        <button className="nc-primary" onClick={() => finish(list, ratio, !sound)}>
          开始拼接
        </button>
      </footer>
    </Overlay>
  );
}
