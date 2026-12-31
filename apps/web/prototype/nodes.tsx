// 统一原型的离线创作交互，复用工作台的选区、画布、文档与引用。
import { scene } from "./navigation";
import { useRef, useState, useEffect } from "react";
import { Handle, Position, useReactFlow, useStore, type NodeProps } from "@xyflow/react";
import {
  Download,
  Maximize2,
  Play,
  Pause,
  Upload,
  Library,
  ArrowUp,
  Plus,
  SlidersHorizontal,
  Bookmark,
  Film,
  ImagePlus,
  NotebookPen,
  X,
  Scissors,
} from "lucide-react";
import { useQuery } from "@tanstack/react-query";
import { previewKey } from "@/markdown/draft";
import { queryClient } from "@/session";
import { useEditor, useCanvas, type CanvasEditor } from "@/canvas/editor";
import type { CanvasNode } from "@/canvas/files";
import { AssetActions, nextAssetName } from "@/canvas/assetActions";
import { available, connectReference, disconnect, promptOf, setPrompt, splicePrompt } from "@/canvas/mentions";
import { LocateCard, kind, kinds, label, type FlowNode } from "@/canvas/node";
import { PromptToolbar } from "@/canvas/promptToolbar";
import { Overlay, Sequence, Splice, source, clock, type Cut } from "./splice";
import { availableMedia, recordResult } from "./library";
import { projectStore } from "./canvas";
import "./nodes.css";

const types = { text: "textNode", image: "imageNode", video: "videoNode", audio: "audioNode" } as const;
type Kind = keyof typeof types;
const names = { text: "文本", image: "图片", video: "视频", audio: "音频" };
const samples = {
  image: ["scene1.jpg", "scene0.jpg", "scene4.jpg", "scene5.jpg"],
  video: ["clip2.mp4", "clip5.mp4", "clip4.mp4"],
  audio: ["sea.wav", "line.wav"],
  text: [],
};
const media = (node: CanvasNode) => kind(node)!.output as Kind;
function pathOf(n: CanvasNode) {
  const out = n.data?.outputs as Record<string, { value?: { url?: string } }> | undefined;
  return out?.[media(n)]?.value?.url ?? "";
}
const dimensions = new Map<string, { length: number; ratio: number }>();
function ready(node: CanvasNode) {
  return !!(pathOf(node) || node.data?.textPath || node.data?.cuts);
}
function vacant(editor: CanvasEditor, x: number, y: number) {
  const { document, view } = editor.store.getState();
  for (const n of [...document.nodes].sort((a, b) => a.position.x - b.position.x)) {
    const { width = 360, height = 240 } = view?.measure?.(n.id) ?? {};
    if (y < n.position.y + height + 50 && y + 290 > n.position.y && x + 390 > n.position.x && x < n.position.x + width + 40)
      x = n.position.x + width + 70;
  }
  return { x, y };
}
function add(editor: CanvasEditor, k: Kind, position: { x: number; y: number }, parent?: string, extra?: Record<string, unknown>) {
  const id = crypto.randomUUID();
  editor.edit((doc) => {
    const name = nextAssetName(doc.nodes, extra?.cuts ? "拼接成片" : names[k]);
    const next = { ...doc, nodes: [...doc.nodes, { id, type: types[k], position, data: { label: name, ...extra } }] };
    return parent ? connectReference(next, parent, id) : next;
  }, true);
  editor.reveal(id);
  return editor.store.getState().document.nodes.find((n) => n.id === id)!;
}
type Drop = { id: string; x: number; y: number };
export function CanvasActions({ drop, close }: { drop?: Drop; close: () => void }) {
  const editor = useEditor(),
    flow = useReactFlow(),
    doc = useCanvas((s) => s.document),
    sel = useCanvas((s) => s.selected);
  const [cuts, open] = useState<Cut[]>();
  const stageWidth = useStore(s => s.width);
  const previousWidth = useRef(stageWidth);
  useEffect(() => {
    const shrank = stageWidth > 0 && stageWidth < previousWidth.current;
    previousWidth.current = stageWidth;
    if (!shrank) return;
    const selected = editor.store.getState().selected;
    if (selected?.size === 1) editor.reveal([...selected][0]);
  }, [stageWidth, editor]);
  useEffect(() => {
    const { pending } = projectStore(editor.files.projectId);
    const ids = pending.get(editor.path);
    if (!ids || !ids.every(id => doc.nodes.some(n => n.id === id))) return;
    pending.delete(editor.path);
    if (ids.length === 1) editor.locate(ids[0]);
  }, [doc.nodes, editor]);
  useEffect(() => {
    function modifier(event: KeyboardEvent) {
      document.documentElement.classList.toggle("nc-selecting", event.ctrlKey || event.metaKey || event.shiftKey);
    }
    function clear() {
      document.documentElement.classList.remove("nc-selecting");
    }
    window.addEventListener("keydown", modifier);
    window.addEventListener("keyup", modifier);
    window.addEventListener("blur", clear);
    return () => {
      clear();
      window.removeEventListener("keydown", modifier);
      window.removeEventListener("keyup", modifier);
      window.removeEventListener("blur", clear);
    };
  }, []);
  const nodes = doc.nodes.filter((n) => sel?.has(n.id));
  const parent = doc.nodes.find((n) => n.id === drop?.id);
  const pos = (n: CanvasNode) => flow.getInternalNode(n.id)?.internals.positionAbsolute ?? n.position;
  useEffect(() => {
    if (!drop) return;
    function exit(e: KeyboardEvent) {
      if (e.key === "Escape") close();
    }
    window.addEventListener("keydown", exit);
    return () => window.removeEventListener("keydown", exit);
  }, [drop]);
  return (
    <>
      {drop && parent && (
        <div className="nc-scrim" onPointerDown={close}>
          <div
            className="nc nc-menu"
            role="menu"
            style={{ left: Math.min(drop.x, innerWidth - 190), top: Math.min(drop.y, innerHeight - 220) }}
            onPointerDown={(e) => e.stopPropagation()}>
            <small>基于此素材创作</small>
            {(Object.keys(types) as Kind[])
              .filter((k) => kinds[types[k]].inputs.includes(media(parent)))
              .map((k) => (
                <button
                  key={k}
                  onClick={() => {
                    add(editor, k, flow.screenToFlowPosition(drop), parent.id);
                    close();
                  }}>
                  {names[k]}
                </button>
              ))}
          </div>
        </div>
      )}
      {nodes.length >= 2 && nodes.every((n) => media(n) === "video" && ready(n)) && (
        <div className="canvasIsland nc nc-splice">
          <button
            onClick={() => {
              document.querySelectorAll<HTMLMediaElement>(".nc-card video,.nc-card audio").forEach((media) => media.pause());
              open(
                nodes
                  .sort((a, b) => pos(a).x - pos(b).x || pos(a).y - pos(b).y)
                  .flatMap((n) => {
                    const path = pathOf(n),
                      size = dimensions.get(path) ?? { length: 6, ratio: 16 / 9 };
                    if (n.data?.cuts) {
                      const children = n.data.cuts as Cut[],
                        length = children.reduce((s, c) => s + c.end - c.start, 0);
                      return [
                        {
                          id: n.id,
                          name: label(n),
                          path: children[0].path,
                          start: 0,
                          end: length,
                          length,
                          ratio: Number(n.data.ratio),
                          children,
                          muted: !!n.data.mute,
                        },
                      ];
                    }
                    return [{ id: n.id, name: label(n), path, start: 0, end: size.length, ...size }];
                  }),
              );
            }}>
            <Scissors size={16} />
            拼接视频
          </button>
        </div>
      )}
      {cuts && (
        <Splice
          initial={cuts}
          close={() => open(undefined)}
          finish={(list, ratio, mute) => {
            const n = add(
              editor,
              "video",
              vacant(
                editor,
                Math.max(...nodes.map((a) => pos(a).x + Number(a.data?.cardWidth ?? 360))) + 100,
                Math.min(...nodes.map((a) => pos(a).y)),
              ),
              undefined,
              { cuts: list, ratio, mute, origin: "composed" },
            );
            recordResult(editor.files.projectId, label(n), "video", list[0].path, "history", list, ratio, mute);
            open(undefined);
          }}
        />
      )}
    </>
  );
}
function Sound({ url }: { url: string }) {
  const ref = useRef<HTMLAudioElement>(null),
    [playing, play] = useState(false),
    [time, seek] = useState(0),
    [duration, dur] = useState(0);
  return (
    <div className="nc-sound nc-row nodrag">
      <audio
        ref={ref}
        src={url}
        onLoadedMetadata={(e) => dur(e.currentTarget.duration)}
        onTimeUpdate={(e) => seek(e.currentTarget.currentTime)}
        onPlay={() => play(true)}
        onPause={() => play(false)}
      />
      <button
        aria-label={playing ? "暂停音频" : "播放音频"}
        onClick={() => (playing ? ref.current?.pause() : void ref.current?.play())}>
        {playing ? <Pause size={17} /> : <Play size={17} />}
      </button>
      <button
        aria-label="音频波形"
        className="nc-wave"
        onClick={(e) => {
          const r = e.currentTarget.getBoundingClientRect();
          ref.current!.currentTime = (duration * (e.clientX - r.x)) / r.width;
        }}>
        {Array.from({ length: 46 }, (_, i) => (
          <i
            key={i}
            style={{ height: 8 + Math.abs(Math.sin(i * 4.25) * Math.cos(i / 6)) * 38, opacity: i / 46 < time / duration ? 1 : 0.45 }}
          />
        ))}
      </button>
      <small>{clock(time || duration)}</small>
    </div>
  );
}
export function CandidateCard({ data: { node: n }, selected }: NodeProps<FlowNode>) {
  const editor = useEditor(),
    flow = useReactFlow(),
    single = useCanvas((s) => s.selected?.size === 1 && s.selected.has(n.id)),
    doc = useCanvas((s) => s.document);
  const [popup, show] = useState(""),
    [busy, setBusy] = useState(false),
    [note, notice] = useState(""),
    [width, resize] = useState<number>(),
    [saved, save] = useState("");
  const file = useRef<HTMLInputElement>(null);
  const data = n.data ?? {},
    k = media(n),
    title = label(n),
    path = pathOf(n),
    url = source(path),
    Icon = kind(n)!.icon;
  const textPath = String(data.textPath ?? "");
  const body =
    useQuery({
      queryKey: previewKey(editor.files, textPath),
      queryFn: () => editor.files.readText(textPath, 10000000),
      enabled: !!textPath,
    }).data ?? "";
  const [proposal, suggest] = useState<{ before: string; after: string; partial: boolean }>(),
    range = useRef([0, 0]);
  useEffect(() => {
    if (!single) range.current = [0, 0];
  }, [single]);
  const sources = doc.nodes.filter((a) => doc.edges.some((edge) => edge.source === a.id && edge.target === n.id)),
    waiting = sources.some((a) => !ready(a));
  const cuts = data.cuts as Cut[] | undefined;
  // 离线场景只模拟状态变化，不保存请求或访问供应商。
  const input = JSON.stringify([data.prompt, data.mentions, data.options, path, sources.map(a => [a.id, pathOf(a)])]);
  const [original, reset] = useState(scene === "generation-retry" && n.id === "v" ? input : undefined);
  const retry = original !== undefined && input === original;
  const attempt = useRef(0);
  useEffect(() => { if (original && !retry) reset(undefined); }, [original, retry]);
  function cancel() {
    attempt.current++;
    setBusy(false);
    notice("生成已取消");
  }
  function patch(changes: Record<string, unknown>) {
    editor.edit((d) => ({ ...d, nodes: d.nodes.map((a) => (a.id === n.id ? { ...a, data: { ...a.data, ...changes } } : a)) }));
  }
  function load(p: string, generated = false) {
    patch({
      outputs: {
        [k]: {
          dataType: k.toUpperCase(),
          value: { url: p, mimeType: k === "image" ? "image/jpeg" : k === "video" ? "video/mp4" : "audio/wav" },
        },
      },
      cuts: undefined,
    });
    if (generated) recordResult(editor.files.projectId, title, k, p, "history");
    show("");
    notice("");
  }
  function upload(f?: File) {
    if (!f || busy) return;
    if (!f.type.startsWith(k + "/")) {
      notice("请选择" + names[k] + "文件");
      return;
    }
    load(URL.createObjectURL(f));
  }
  async function write(text: string) {
    try {
      await editor.createScript(n.id, text, new AbortController().signal);
      const p = editor.store.getState().document.nodes.find((a) => a.id === n.id)?.data?.textPath;
      if (p) queryClient.setQueryData(previewKey(editor.files, String(p)), text);
      suggest(undefined);
      notice("");
    } catch {
      notice("正文未保存，请重试");
    }
  }
  async function generate() {
    if (waiting || busy) return;
    const submitted = ++attempt.current;
    reset(undefined);
    setBusy(true);
    notice("");
    const [start, end] = range.current;
    range.current = [0, 0];
    await new Promise((r) => setTimeout(r, retry ? 3000 : 800));
    if (attempt.current !== submitted) return;
    setBusy(false);
    const current = editor.store.getState().document.nodes.find((a) => a.id === n.id);
    if (!current || pathOf(current) !== path || current.data?.cuts !== cuts) return;
    if (k === "text") {
      const paragraph = "最后一班列车穿过海雾。夏禾攥紧那封没有署名的信，听见身后有人轻轻喊她的名字。";
      if (!body) await write(paragraph);
      else suggest({ before: body, partial: end > start, after: end > start ? body.slice(0, start) + paragraph + body.slice(end) : paragraph });
    } else {
      const pool = samples[k];
      load(pool[(pool.indexOf(path) + 1) % pool.length], true);
    }
  }
  function branch(type: Kind) {
    const point = flow.getInternalNode(n.id);
    add(editor, type, vacant(editor, n.position.x + (point?.measured.width ?? 320) + 90, n.position.y), n.id);
  }
  const card = useRef<HTMLElement>(null);
  const locating = useCanvas(s => s.locateId === n.id);
  const w = width ?? Number(data.cardWidth ?? (k === "video" ? 358 : 304));
  const preview = cuts ? (
    <Sequence cuts={cuts} ratio={Number(data.ratio)} mute={!!data.mute} />
  ) : k === "image" ? (
    <img draggable={false} src={url} alt={title} />
  ) : k === "video" ? (
    <video
      className="nodrag"
      src={url}
      controls
      playsInline
      onLoadedMetadata={(e) => {
        const v = e.currentTarget;
        dimensions.set(path, { length: v.duration, ratio: v.videoWidth / v.videoHeight });
      }}
    />
  ) : (
    <Sound url={url} />
  );
  return (
    <article
      ref={card}
      className={"ws-node nc nc-card kind-" + k}
      data-selected={selected || undefined}
      style={{ width: w }}
      onDragOver={(e) => {
        e.stopPropagation();
        e.preventDefault();
      }}
      onDrop={(e) => {
        e.stopPropagation();
        e.preventDefault();
        if (k !== "text") upload(e.dataTransfer.files[0]);
      }}>
      {locating && <LocateCard id={n.id} card={card} />}
      <header className="group flex gap-1.5">
        <Icon />
        <h3 className="truncate" title={title}>
          {title}
        </h3>
        <AssetActions node={n} />
      </header>
      {k === "text" ? (
        <div className="nc-body" onDoubleClick={() => editor.openScript(n.id)}>
          <p
            className={single ? "nodrag" : ""}
            onMouseUp={(e) => {
              const s = window.getSelection();
              if (!s || !s.rangeCount || !e.currentTarget.contains(s.anchorNode)) return;
              const r = s.getRangeAt(0),
                before = r.cloneRange();
              before.selectNodeContents(e.currentTarget);
              before.setEnd(r.startContainer, r.startOffset);
              range.current = [before.toString().length, before.toString().length + r.toString().length];
            }}>
            {body || "双击编辑正文，或使用 AI 写作"}
          </p>
          <button className="nodrag" aria-label="编辑正文" onClick={() => editor.openScript(n.id)}>
            <NotebookPen size={15} />
          </button>
        </div>
      ) : ready(n) ? (
        <div
          className="nc-media"
          onClick={(e) => {
            if (!single && !e.ctrlKey && !e.metaKey && !e.shiftKey) editor.store.getState().view?.select([n.id]);
          }}>
          {preview}
        </div>
      ) : (
        <div className="nc-blank">
          <Icon size={34} />
          <div className="nc-row nodrag">
            <button disabled={busy} onClick={() => file.current?.click()}>
              <Upload size={15} />
              上传{names[k]}
            </button>
            <button disabled={busy} onClick={() => show("素材库")}>
              <Library size={15} />
              素材库
            </button>
          </div>
        </div>
      )}
      <input
        hidden
        ref={file}
        type="file"
        accept={k + "/*"}
        onChange={(e) => {
          upload(e.target.files?.[0]);
          e.target.value = "";
        }}
      />
      {(note || busy || waiting || retry) && (
        <span className="nc-status" role="status">
          {busy ? "生成中…" : note || (retry ? "请求未受理，可重试" : "等待输入")}
        </span>
      )}
      <Handle type="target" position={Position.Left} id="in" aria-label={title + "输入"} />
      <Handle type="source" position={Position.Right} id={k} aria-label={title + "输出"} />
      {single && (
        <>
          <button
            className="nc-resize nodrag"
            aria-label="调整节点大小"
            onKeyDown={(event) => {
              if (!["ArrowRight", "ArrowLeft"].includes(event.key)) return;
              event.preventDefault();
              event.stopPropagation();
              patch({ cardWidth: Math.max(240, Math.min(780, w + (event.key === "ArrowRight" ? 16 : -16))) });
            }}
            onPointerDown={(e) => {
              e.currentTarget.setPointerCapture(e.pointerId);
              const start = e.clientX;
              const el = e.currentTarget;
              let next = w;
              el.onpointermove = (event) => {
                next = Math.max(240, Math.min(780, w + (event.clientX - start) / flow.getZoom()));
                resize(next);
              };
              el.onlostpointercapture = () => {
                el.onpointermove = null;
                patch({ cardWidth: next });
                resize(undefined);
              };
            }}
          />
          <PromptToolbar actions={
            <div className="nc nc-tools nodrag">
              {k === "text" ? (
                <button onClick={() => editor.openScript(n.id)}>编辑正文</button>
              ) : ready(n) ? (
                <>
                  <button onClick={() => show("预览")}>
                    <Maximize2 size={14} />
                    放大
                  </button>
                  {path && (
                    <a href={url} download={title}>
                      <Download size={14} />
                      下载
                    </a>
                  )}
                  <button
                    disabled={saved === (path || "cuts")}
                    onClick={() => {
                      recordResult(
                        editor.files.projectId,
                        title,
                        k,
                        path || cuts![0].path,
                        "saved",
                        cuts,
                        Number(data.ratio),
                        !!data.mute,
                      );
                      save(path || "cuts");
                    }}>
                    <Bookmark size={14} />
                    {saved === (path || "cuts") ? "已保存" : "保存"}
                  </button>
                  {k === "image" && (
                    <>
                      <button onClick={() => branch("image")}>
                        <ImagePlus size={15} />
                        创作图片
                      </button>
                      <button onClick={() => branch("video")}>
                        <Film size={15} />
                        生成视频
                      </button>
                    </>
                  )}
                </>
              ) : (
                <span>添加{names[k]}</span>
              )}
            </div>
          }>
            <Composer node={n} sources={sources} patch={patch} retry={retry} cancel={busy && k !== "text" ? cancel : undefined} disabled={busy || waiting || !!proposal} generate={generate} />
          </PromptToolbar>
        </>
      )}
      {popup && (
        <Overlay title={popup === "预览" ? title : popup} close={() => show("")}>
          {popup === "预览" ? (
            preview
          ) : (
            <div className="nc-picker">
              <p className="col-span-full text-xs text-muted">选用后直接放入此节点，项目成员可见。</p>
              {availableMedia(k, editor.files.projectId).map((item) => {
                const p = item.url;
                return (
                  <button
                    key={item.id}
                    aria-label={"选用 " + item.displayName}
                    title={item.displayName}
                    onClick={() => {
                      if (item.cuts) {
                        patch({ cuts: item.cuts, ratio: item.ratio, mute: item.mute });
                        show("");
                      } else load(p);
                    }}>
                    {k === "image" ? (
                      <img src={source(p)} />
                    ) : k === "video" ? (
                      <video src={source(p)} />
                    ) : (
                      <span>{item.displayName}</span>
                    )}
                  </button>
                );
              })}
            </div>
          )}
        </Overlay>
      )}
      {proposal && (
        <Overlay title="修改建议" close={() => suggest(undefined)}>
          <p>{proposal.partial ? "接受后仅替换选中的文字。" : "未选择文字，接受后将替换全文。"}以下是修改后的正文预览。</p>
          <p className="nc-proposal">{proposal.after}</p>
          <footer className="nc-row">
            <small>{proposal.before !== body ? "原文已更改，请重新生成" : "模拟写作"}</small>
            <button onClick={() => suggest(undefined)}>放弃</button>
            <button className="nc-primary" disabled={proposal.before !== body} onClick={() => void write(proposal.after)}>
              接受
            </button>
          </footer>
        </Overlay>
      )}
    </article>
  );
}

const fields: Record<Kind, Record<string, string[]>> = {
  text: { 模型: ["DeepSeek V3", "Qwen Plus"] },
  image: { 模型: ["Seedream 4", "Flux"], 比例: ["16:9", "9:16", "1:1"], 分辨率: ["2K", "1K"] },
  video: { 模型: ["Seedance", "Kling"], 比例: ["16:9", "9:16", "1:1"], 时长: ["6 秒", "10 秒"] },
  audio: { 模型: ["Breeze TTS", "MiniMax"], 音色: ["清澈女声", "温柔男声"] },
};
function Composer({
  node,
  sources,
  patch,
  disabled,
  retry,
  cancel,
  generate,
}: {
  node: CanvasNode;
  sources: CanvasNode[];
  patch: (data: Record<string, unknown>) => void;
  disabled: boolean;
  retry: boolean;
  cancel?: () => void;
  generate: () => void;
}) {
  const editor = useEditor(),
    doc = useCanvas((s) => s.document);
  const [open, pick] = useState(false),
    [more, toggle] = useState(false),
    [active, highlight] = useState(0);
  const ref = useRef<HTMLTextAreaElement>(null);
  const k = media(node),
    input = promptOf(node),
    prompt = input.prompt;
  const options = (node.data?.options ?? {}) as Record<string, string>;
  const set = (key: string, value: string) => patch({ options: { ...options, [key]: value } });
  function insert(a: CanvasNode) {
    const el = ref.current!,
      pos = el.selectionStart;
    const { input: next, cursor } = splicePrompt(
      input,
      prompt[pos - 1] === "@" ? pos - 1 : pos,
      el.selectionEnd,
      "@" + label(a),
      a.id,
    );
    editor.edit((d) => setPrompt(d, node.id, next), true);
    pick(false);
    requestAnimationFrame(() => {
      el.focus();
      el.setSelectionRange(cursor, cursor);
    });
  }
  const choices = doc.nodes.filter((a) => available(a, node));
  const simple = options["模型"] === fields[k]["模型"][1];
  const incompatible = simple ? sources.filter((a) => media(a) !== "text" && !(k === "video" && media(a) === "image")) : [];
  const locked = disabled || incompatible.length > 0;
  const advanced = k === "audio" ? "语速" : k === "video" ? "分辨率" : k === "text" ? "创意程度" : "随机种子";
  const button = retry ? "重试" : k === "text" ? "写作" : ready(node) ? "重新生成" : "生成";
  return (
    <section
      className="ws-prompt nc nc-composer nodrag nopan nowheel"
      aria-label={label(node) + " " + names[k] + "提示词面板"}
      onKeyDown={(e) => {
        e.stopPropagation();
        if (e.key === "Escape") {
          if (open) pick(false);
          else if (more) toggle(false);
          else editor.store.getState().view?.select([]);
        }
        if (e.key === "Enter" && (e.ctrlKey || e.metaKey) && !locked && prompt.trim() && !e.nativeEvent.isComposing) void generate();
      }}>
      <div className="nc-row nc-refs">
        <button aria-label="添加参考" aria-expanded={open} onClick={() => { highlight(0); pick(!open); ref.current?.focus(); }}>
          <Plus size={16} />
        </button>
        {sources.map((a) => (
          <button
            key={a.id}
            onClick={() => {
              const edge = doc.edges.find((edge) => edge.source === a.id && edge.target === node.id);
              if (edge) editor.edit((d) => disconnect(d, edge.id), true);
            }}
            aria-label={"移除参考 " + label(a)}>
            {media(a) === "image" && pathOf(a) && <img src={source(pathOf(a))} />}
            <span>
              {label(a)}
              {!ready(a) ? " · 等待输入" : ""}
            </span>
            <X size={13} />
          </button>
        ))}
        <small title="原型使用固定示例，参数仅用于体验设置">
          {k === "video" ? "生成示例固定为 16:9 · 6 秒" : k === "image" ? "示例图片固定为横版" : "模拟创作"}
        </small>
      </div>
      {open && (
        <div className="nc-options">
          {choices.length
            ? choices.map((a, index) => (
                <button key={a.id} data-active={index === active} onClick={() => insert(a)}>
                  {names[media(a)]} · {label(a)}
                </button>
              ))
            : "当前画布暂无可用参考"}
        </div>
      )}
      <textarea
        aria-label="创作提示词"
        placeholder={k === "text" ? "输入写作要求，选中正文可局部修改…" : "描述你想创作的" + names[k] + "，输入 @ 引用素材…"}
        value={prompt}
        onKeyDown={(event) => {
          if (!open || !choices.length || event.nativeEvent.isComposing || event.ctrlKey || event.metaKey) return;
          if (event.key === "Enter") {
            event.preventDefault();
            insert(choices[active] ?? choices[0]);
          } else if (event.key === "ArrowDown" || event.key === "ArrowUp") {
            event.preventDefault();
            const next = (active + (event.key === "ArrowDown" ? 1 : -1) + choices.length) % choices.length;
            highlight(next);
            event.currentTarget.parentElement?.querySelectorAll(".nc-options button")[next]?.scrollIntoView({ block: "nearest" });
          }
        }}
        ref={ref}
        onChange={(e) => {
          const next = e.target.value;
          let start = 0,
            end = 0;
          while (start < Math.min(prompt.length, next.length) && prompt[start] === next[start]) start++;
          while (end < Math.min(prompt.length, next.length) - start && prompt[prompt.length - 1 - end] === next[next.length - 1 - end])
            end++;
          const result = splicePrompt(input, start, prompt.length - end, next.slice(start, next.length - end));
          editor.edit((d) => setPrompt(d, node.id, result.input));
          highlight(0);
          pick(next[e.target.selectionStart - 1] === "@");
        }}
      />
      <div className="nc-row nc-fields">
        {Object.entries(fields[k])
          .filter(([key]) => !simple || key === "模型" || key === "比例")
          .map(([key, values]) => (
            <select
              key={key}
              title={key}
              aria-label={key}
              value={options[key] || values[0]}
              onChange={(e) => set(key, e.target.value)}>
              {values.map((v) => (
                <option key={v}>{v}</option>
              ))}
            </select>
          ))}
        <button aria-label="更多设置" aria-expanded={more} onClick={() => toggle(!more)}>
          <SlidersHorizontal size={16} />
        </button>
        {cancel && <button onClick={cancel}>取消任务</button>}
        <button className="nc-primary" disabled={locked || !prompt.trim()} onClick={generate}>
          {button}
          <ArrowUp size={16} />
        </button>
      </div>
      {incompatible.length > 0 && (
        <p role="alert">示例模型不支持参考「{incompatible.map(label).join("、")}」，请切换模型或移除该参考。</p>
      )}
      {more && (
        <div className="nc-more">
          {!simple && (
            <label>
              {advanced}{" "}
              {k === "video" ? (
                <select aria-label={advanced} value={options[advanced] || "1080P"} onChange={(e) => set(advanced, e.target.value)}>
                  <option>1080P</option>
                  <option>720P</option>
                </select>
              ) : (
                <input
                  type="number"
                  step={k === "image" ? 1 : 0.1}
                  min={0}
                  placeholder="默认"
                  aria-label={advanced}
                  value={options[advanced] ?? ""}
                  onChange={(e) => set(advanced, e.target.value)}
                />
              )}
            </label>
          )}
          <details>
            <summary>模型输入预览</summary>
            <p>{prompt || "暂无提示词"}</p>
            {sources.map((a) => (
              <p key={a.id}>
                {names[media(a)]} · {label(a)}
              </p>
            ))}
          </details>
        </div>
      )}
    </section>
  );
}
