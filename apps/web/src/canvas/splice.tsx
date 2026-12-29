import { Button, Input, Select, ListBox } from "@heroui/react";
import { useState } from "react";
import { ChevronLeft, ChevronRight, GripVertical } from "lucide-react";
import type { NodeMediaValue } from "@/nodes/nodeCore/values";
import "./splice.css";
import { Sequence } from "./spliceSequence";
import { Overlay } from "./overlay";
import type { useSpliceJob } from "./useSpliceJob";
import { useNodeUrl } from "./nodeMedia";
import type { CompositionExportPayload } from "./videoEditorExport";

export type Cut = CompositionExportPayload["clips"][number] & { name: string; file: NodeMediaValue };

function Shot({ cut, pick, measure }: { cut: Cut; pick: () => void; measure: (ratio: number) => void }) {
  const url = useNodeUrl(cut.file);
  return <Button variant="ghost" className="nc-shot" onClick={pick}>
    <video onLoadedMetadata={e => measure(e.currentTarget.videoWidth / e.currentTarget.videoHeight)} muted preload="metadata" src={url && url + "#t=" + cut.startMs / 1000} />
    <span><GripVertical size={13} /><span className="truncate" title={cut.name}>{cut.name}</span></span>
  </Button>;
}

export function Splice({ initial, close, job }: { initial: Cut[]; close: () => void; job: ReturnType<typeof useSpliceJob> }) {
  const [list, update] = useState(initial);
  const [active, pick] = useState(initial[0].nodeId);
  const [ratios, measure] = useState<Record<string, number>>({});
  const [sound, setSound] = useState(true);
  const [frame, setFrame] = useState<CompositionExportPayload["aspectRatio"]>("first");
  const [container, mount] = useState<HTMLDivElement | null>(null);
  const cut = list.find(c => c.nodeId === active)!;
  const ratio = frame === "first" ? ratios[list[0].nodeId] : { "16:9":16/9, "9:16":9/16, "1:1":1 }[frame];
  function move(i: number, j: number) {
    if (job.busy || i === j || i < 0 || j < 0 || j >= list.length) return;
    const next = list.slice();
    next.splice(j, 0, ...next.splice(i, 1));
    update(next);
  }
  return <Overlay title="拼接视频" close={close}>
    <Sequence key={JSON.stringify(list.map(c => [c.nodeId,c.startMs,c.endMs]))} cuts={list} ratio={ratio} mute={!sound} />
    <div className="nc-row">
      <strong>视频片段 · {list.length}</strong>
      <small>拖动调整顺序</small>
    </div>
    <div className="nc-strip">
      {list.map((c, i) => (
        <div key={c.nodeId} data-active={active === c.nodeId}
          draggable={!job.busy}
          onDragStart={e => e.dataTransfer.setData("application/x-takeone-clip", c.nodeId)}
          onDragOver={e => e.preventDefault()}
          onDrop={e => {
            e.preventDefault();
            move(list.findIndex(item => item.nodeId === e.dataTransfer.getData("application/x-takeone-clip")), i);
          }}>
          <Shot cut={c} measure={value => measure(prev => ({...prev,[c.nodeId]:value}))} pick={() => pick(c.nodeId)} />
          <div className="nc-row">
            <Button variant="ghost" aria-label={"前移 " + c.name} isDisabled={job.busy || !i} onClick={() => move(i, i - 1)}>
              <ChevronLeft size={14} />
            </Button>
            <small>{(c.endMs - c.startMs) / 1000} 秒</small>
            <Button variant="ghost" aria-label={"后移 " + c.name} isDisabled={job.busy || i === list.length - 1} onClick={() => move(i, i + 1)}>
              <ChevronRight size={14} />
            </Button>
          </div>
        </div>
      ))}
    </div>
    <div className="nc-row nc-trim">
      <span title={cut.name}>{cut.name}</span>
      {(["startMs","endMs"] as const).map(k => (
        <label key={k}>
          {k === "startMs" ? "起点" : "终点"}{" "}
          <Input disabled={job.busy} type="number" step={0.1} className="!h-auto !text-[13px]"
            value={cut[k] / 1000}
            onChange={e => {
              const n = Math.round(Number(e.target.value)*1000);
              if (k === "startMs" ? n >= 0 && n < cut.endMs : n > cut.startMs && n <= cut.file.durationMs!) {
                update(list.map(item => item.nodeId === active ? {...item,[k]:n} : item));
              }
            }} /> 秒
        </label>
      ))}
    </div>
    <div className="nc-row" ref={mount}>
      <label>
        <Input className="nc-sound-toggle" type="checkbox" disabled={job.busy} checked={sound}
          onChange={e => setSound(e.target.checked)} /> 保留原声
      </label>
      <div className="nc-row !gap-1">画幅
        <Select isDisabled={job.busy} aria-label="画幅" value={frame} onChange={key => setFrame(key as typeof frame)}>
          <Select.Trigger className="nc-frame"><Select.Value /><Select.Indicator className="!static !translate-y-0 !size-[13px] !text-foreground" /></Select.Trigger>
          <Select.Popover UNSTABLE_portalContainer={container ?? undefined}>
            <ListBox>
              {["first","16:9","9:16","1:1"].map(value =>
                <ListBox.Item key={value} id={value}>{value === "first" ? "跟随首个视频" : value}</ListBox.Item>)}
            </ListBox>
          </Select.Popover>
        </Select>
      </div>
    </div>
    <footer className="nc-row">
      {job.error ? <span role="alert" className="wrap-anywhere">{job.error}</span> :
        <small role="status">{job.message || "1080P · 30 FPS · MP4"}</small>}
      {job.cancel ? <Button variant="ghost" onClick={job.cancel}>取消拼接</Button>
        : job.retry ? <Button variant="ghost" onClick={job.retry}>重试拼接</Button>
        : <Button variant="ghost" onClick={close}>{job.busy ? "关闭" : "取消"}</Button>}
      <Button variant="ghost" className="nc-primary" isDisabled={job.busy} onClick={() => void job.submit({
        clips:list.map(({nodeId,resultId,version,startMs,endMs}) => ({nodeId,resultId,version,startMs,endMs})),
        keepOriginalAudio:sound, aspectRatio:frame,
      })}>开始拼接</Button>
    </footer>
  </Overlay>;
}
