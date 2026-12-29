import { Button } from "@heroui/react";
import { useReactFlow, useViewport } from "@xyflow/react";
import { Scissors } from "lucide-react";
import { useLayoutEffect, useRef, useState, type ReactNode } from "react";
import type { CanvasNode } from "./files";
import { getNodeOutputMedia } from "./connections";
import { useSpliceJob } from "./useSpliceJob";
import { label } from "./nodeTypes";
import { Splice, type Cut } from "./splice";

// 默认保留原型的底部居中位置，仅在视频播放条与它相交时向上避让。
function SelectionToolbar({ children }: { children: ReactNode }) {
  const ref = useRef<HTMLDivElement>(null);
  const viewport = useViewport();
  useLayoutEffect(() => {
    const toolbar = ref.current!;
    const videos = Array.from(document.querySelectorAll<HTMLVideoElement>(".nc-card video"));
    function place() {
      toolbar.style.bottom = "";
      const box = toolbar.getBoundingClientRect();
      let y = box.y;
      for (const v of videos.map(v => v.getBoundingClientRect()).sort((a,b) => b.bottom - a.bottom)) {
        if (v.right > box.left && v.left < box.right && v.bottom > y && v.bottom - 80 < y + box.height) {
          y = v.bottom - 88 - box.height;
        }
      }
      if (y < box.y && y >= 72) toolbar.style.bottom = 80 + box.y - y + "px";
    }
    place();
    const observer = new ResizeObserver(place);
    videos.forEach(v => observer.observe(v));
    window.addEventListener("resize", place);
    return () => { observer.disconnect(); window.removeEventListener("resize", place); };
  }, [viewport, children]);
  return <div ref={ref} className="canvasIsland nc nc-splice" role="toolbar" aria-label="多选操作">{children}</div>;
}

export function SelectionActions({ nodes }: { nodes: CanvasNode[] }) {
  const flow = useReactFlow();
  const trigger = useRef<HTMLButtonElement>(null);
  const [cuts, open] = useState<Cut[]>();
  const job = useSpliceJob(() => open(undefined));
  const pos = (n: CanvasNode) => flow.getInternalNode(n.id)?.internals.positionAbsolute ?? n.position;
  const clips = nodes.flatMap(node => {
    const file = node.type === "videoNode" && getNodeOutputMedia(node);
    if (!file || !file.durationMs || !file.resultId || !file.version) return [];
    return [{ nodeId: node.id, name: label(node), file, position: pos(node),
      resultId: file.resultId, version: file.version, startMs: 0, endMs: file.durationMs }];
  });
  return <>
    {clips.length >= 2 && clips.length === nodes.length &&
      <SelectionToolbar>
        <Button ref={trigger} isDisabled={job.busy} variant="ghost" onClick={() => {
          document.querySelectorAll<HTMLMediaElement>(".nc-card video,.nc-card audio").forEach(media => media.pause());
          open(clips.sort((a,b) => a.position.x - b.position.x || a.position.y - b.position.y));
        }}>
          <Scissors size={16} />拼接视频
        </Button>
      </SelectionToolbar>}
    {!cuts && (job.message || job.error) &&
      <div className="canvasIsland top-20 left-1/2 -translate-x-1/2 p-2 text-sm" role={job.error ? "alert" : "status"}>
        {job.error || job.message}
        {job.cancel && <Button variant="ghost" onClick={job.cancel}>取消拼接</Button>}
        {job.retry && <Button variant="ghost" onClick={job.retry}>重试拼接</Button>}
        {job.error && !job.busy && <Button variant="ghost" onClick={job.dismiss}>关闭</Button>}
      </div>}
    {cuts && <Splice initial={cuts} job={job} close={() => {
      open(undefined);
      requestAnimationFrame(() => trigger.current?.focus());
    }} />}
  </>;
}
