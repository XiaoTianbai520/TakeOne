import { Button } from "@heroui/react";
import WavesurferPlayer from "@wavesurfer/react";
import { Bookmark, Download, Film, ImagePlus, Library, Maximize2, Pause, Play } from "lucide-react";
import { useEffect, useRef, useState } from "react";
import type { NodeMediaValue } from "@/nodes/nodeCore/values";
import { useLibraryMedia } from "../library/queries";
import { itemName, type MediaItem } from "../library/history";
import { mediaCoverUrl, uploadExternalMedia } from "../library/upload";
import { MediaPlayer } from "../media/player";
import { frameLabels, type FrameHandler } from "../media/frame";
import { PlacementDialog, type PlacementSource } from "../library/placement";
import { savedUrl } from "../library/personal";
import { useProjects } from "../projects";
import { errorText, queryClient, request, useUser } from "../session";
import { useEditor } from "./editor";
import { clock, Overlay } from "./overlay";
import type { CanvasNode } from "./files";
import { kind, label } from "./nodeTypes";
import { adjacentPosition } from "./attachMedia";
import { addContent } from "./tools";

export function useNodeUrl(file?: NodeMediaValue) {
  const { files } = useEditor();
  const [source, setSource] = useState<{ path: string; url: string }>();
  useEffect(() => {
    if (!file) return;
    let active = true;
    const media = files.acquireUrl(file.url, file.mimeType);
    const load = (url: string) => { if (active) setSource({ path: file.url, url }); };
    media.url.then(load, () => load(""));
    return () => { active = false; media.release(); };
  }, [files, file?.url, file?.mimeType]);
  return file && source?.path === file.url ? source.url : undefined;
}

export function MediaChoice({ node }: { node: CanvasNode }) {
  const [open, show] = useState(false);
  const [selected, choose] = useState<MediaItem>();
  const [scope, change] = useState("本项目");
  const trigger = useRef<HTMLButtonElement>(null);
  const choice = useRef<Pick<HTMLElement, "focus">>(null);
  function close() {
    choose(undefined);
    show(false);
    requestAnimationFrame(() => trigger.current?.focus({ preventScroll: true }));
  }
  return <>
    <Button ref={trigger} variant="ghost" onClick={() => show(true)}><Library size={15} />素材库</Button>
    {open && <Overlay title="素材库" close={close}>
      <div inert={!!selected}>
        <Picker mediaType={kind(node)!.output} scope={scope} change={change}
          choose={(item, button) => { choice.current = button; choose(item); }} />
      </div>
      {selected && <PlacementDialog inline targetNodeId={node.id} sources={[selected]}
        onAdded={() => show(false)} close={() => {
          choose(undefined);
          requestAnimationFrame(() => choice.current?.focus({ preventScroll: true }));
        }} />}
    </Overlay>}
  </>;
}

function Picker({ mediaType, choose, scope, change }: {
  mediaType: string; choose: (item: MediaItem, button: Pick<HTMLElement, "focus">) => void; scope: string; change: (scope: string) => void;
}) {
  const user = useUser();
  const { files } = useEditor();
  const projects = useProjects();
  const personal = scope === "我保存的";
  const history = useLibraryMedia({
    userId: user.id, membership: projects.data?.map(p => p.id).sort().join(",") ?? "",
    source: scope === "本项目" ? files.projectId : undefined, folder: "all", mediaType, origin: "",
    generated: !personal && scope !== "我上传的", saved: personal,
  });
  const items = history.data?.pages.flatMap(page => page.items).filter(item => item.mediaType === mediaType) ?? [];
  return <>
    <p className="mb-2 text-xs text-muted">选用后直接放入此节点，项目成员可见。</p>
    <nav aria-label="素材来源" className="flex gap-2">
      {["本项目", "全项目", "我保存的", "我上传的"].map(tab => <Button variant="ghost" key={tab}
        className={scope === tab ? "nc-primary !ml-0" : undefined} aria-pressed={scope === tab}
        onClick={() => change(tab)}>{tab}</Button>)}
    </nav>
    <section key={scope} className="h-[min(46vh,360px)] overflow-auto">
      {history.isError && <p role="alert">{errorText(history.error)} <Button variant="ghost" onClick={() => void history.refetch()}>重试</Button></p>}
      {history.isPending && <p role="status">正在读取素材…</p>}
      {history.isSuccess && !items.length && <p>暂无可选素材</p>}
      <div className="nc-picker !max-h-none p-1">
        {items.map(item => {
          const title = itemName(item);
          return <Button variant="ghost" key={item.id} aria-label={"选用 " + title} onClick={event => choose(item, event.currentTarget)}>
            {mediaType === "audio" ? <span>{title}</span>
              : mediaType === "video" && !item.hasThumbnail ? <video muted preload="metadata" src={mediaCoverUrl(item)} />
              : <img alt="" src={mediaCoverUrl(item)} />}
          </Button>;
        })}
      </div>
      {history.hasNextPage && <Button variant="ghost" isDisabled={history.isFetching} onClick={() => void history.fetchNextPage()}>加载更多</Button>}
    </section>
  </>;
}

function Sound({ url, duration }: { url: string; duration: number }) {
  const [audio, attach] = useState<HTMLAudioElement | null>(null);
  const [playing, play] = useState(false);
  const [time, seek] = useState(0);
  const [error, report] = useState("");
  return <div className="nc-sound nc-row nodrag" aria-label="音频播放器">
    <audio ref={attach} src={url} onTimeUpdate={e => seek(e.currentTarget.currentTime)}
      onPlay={() => play(true)} onPause={() => play(false)} />
    <Button variant="ghost" aria-label={playing ? "暂停音频" : "播放音频"}
      onClick={() => playing ? audio?.pause() : void audio?.play().catch(() => report("音频播放失败"))}>
      {playing ? <Pause size={17} /> : <Play size={17} />}
    </Button>
    {error ? <span role="alert">{error}</span> :
      <div aria-label="音频波形" role="slider" tabIndex={0} className="min-w-0 flex-1 cursor-pointer"
        aria-valuemin={0} aria-valuemax={duration} aria-valuenow={time}
        onKeyDown={e => {
          if (!audio || !["ArrowRight", "ArrowLeft", "Home", "End"].includes(e.key)) return;
          e.preventDefault();
          e.stopPropagation();
          audio.currentTime = e.key === "Home" ? 0 : e.key === "End" ? duration
            : Math.max(0, Math.min(duration, time + (e.key === "ArrowRight" ? 1 : -1)));
        }}>
        {audio && <WavesurferPlayer media={audio} url={url} height={46} barWidth={3} barGap={2} barRadius={3}
          normalize waveColor="#828282" progressColor="#5196d3" onError={() => report("波形读取失败")} />}
      </div>}
    <small>{clock(time || duration)}</small>
  </div>;
}

export function Artwork({ node, file, url }: { node: CanvasNode; file: NodeMediaValue; url?: string }) {
  if (url === undefined) return <p role="status" className="nc-blank">加载中…</p>;
  if (!url) return <p role="alert" className="nc-blank">媒体读取失败，请检查访问权限</p>;
  const title = label(node);
  if (node.type === "imageNode") return <img draggable={false} src={url} alt={title} />;
  if (node.type === "audioNode") return <Sound key={url} url={url} duration={file.durationMs! / 1000} />;
  return <video className="nodrag" aria-label={title + " · " + clock(file.durationMs! / 1000)} src={url} controls playsInline />;
}

export function WorkActions({ node, file, url }: { node: CanvasNode; file: NodeMediaValue; url?: string }) {
  const editor = useEditor();
  const [show, preview] = useState(false);
  const [status, setStatus] = useState<"ready" | "saving" | "saved">("ready");
  const [message, report] = useState("");
  const pending = useRef<object>(undefined);

  const [frame, setFrame] = useState<PlacementSource>();
  const capture: FrameHandler = async (image, position, signal) => {
    const name = label(node) + " · " + frameLabels[position] + ".png";
    const upload = new File([image], name, { type: "image/png" });
    const { id, version } = await uploadExternalMedia(editor.files.projectId, upload, crypto.randomUUID(), signal);
    signal.throwIfAborted();
    preview(false);
    setFrame({ id, version });
  };

  async function save() {
    if (status !== "ready") return;
    setStatus("saving");
    report("");
    try {
      if (!await editor.flush()) throw new Error("请先处理画布保存问题");
      pending.current ??= {
        canvas: editor.identity(), nodeId: node.id, resultId: file.resultId,
        version: file.version, idempotencyKey: crypto.randomUUID(),
      };
      await request({ method: "POST", url: savedUrl + "/from-canvas", data: pending.current });
      void queryClient.invalidateQueries({ queryKey: [savedUrl] });
      setStatus("saved");
    } catch (error) {
      report(errorText(error));
      setStatus("ready");
    }
  }
  function branch(type: "imageNode" | "videoNode") {
    const { document, view } = editor.store.getState();
    addContent(editor, type, adjacentPosition(document.nodes, node, view?.measure).position, node.id);
  }
  return <>
    <Button variant="ghost" isDisabled={!url} onClick={() => preview(true)}><Maximize2 size={14} />放大</Button>
    {url && <a href={url} download={label(node)}><Download size={14} />下载</a>}
    <Button variant="ghost" isDisabled={status !== "ready"} onClick={() => void save()}>
      <Bookmark size={14} />{status === "saved" ? "已保存" : status === "saving" ? "保存中…" : "保存"}
    </Button>
    {node.type === "imageNode" && <>
      <Button variant="ghost" onClick={() => branch("imageNode")}><ImagePlus size={15} />创作图片</Button>
      <Button variant="ghost" onClick={() => branch("videoNode")}><Film size={15} />生成视频</Button>
    </>}
    {message && <span className="wrap-anywhere" role="alert">{message}</span>}
    {show && url && <Overlay title={label(node)} close={() => preview(false)}>
      {node.type === "videoNode"
        ? <div className="h-[60vh]"><MediaPlayer expanded src={url} name={label(node)} output="video" onFrame={capture} /></div>
        : <Artwork node={node} file={file} url={url} />}
    </Overlay>}
    {frame && <PlacementDialog sources={[frame]} close={() => setFrame(undefined)} />}
  </>;
}
