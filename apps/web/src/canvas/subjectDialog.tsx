import { SubjectHistory } from "../library/dialog";
import { SubjectUpdates } from "./subjectUpdates";
import { Button, Input, Label, ListBox, Modal, Select, TextArea, TextField } from "@heroui/react";
import { useInfiniteQuery } from "@tanstack/react-query";
import { AudioLines, ImagePlus, Settings2, X } from "lucide-react";
import { useState } from "react";
import { SubjectLibraryAction } from "../library/subjects";
import { savedUrl } from "../library/personal";
import { PlacementDialog, type SubjectEdit } from "../library/placement";
import { generationUrl, itemName, type MediaItem } from "../library/history";
import { assetUrl, uploadsKey, uploadsUrl } from "../library/upload";
import { MediaPlayer } from "../media/player";
import { errorText, request, useUser } from "../session";
import { assetNames, renameAsset } from "./assetActions";
import { useCanvas, useEditor } from "./editor";
import type { CanvasNode } from "./files";
import { MediaPreview } from "./mediaPreview";
import { label } from "./node";
import { accepts, applySubject, mapMembers, referenceOf, subjectCategories, subjectNameError, subjectOf, validDuration,
  type Members, type Subject, type SubjectKind, type SubjectReference } from "./subject";

const titles = { image: "图片", audio: "音色", video: "独立视频" };
type Choice = { key: string; title: string; kind: SubjectKind; durationMs?: number | null } & (
  { ref: SubjectReference; preview: SubjectReference["file"] } | { upload: MediaItem }
);

function Thumbnail({ item, name }: { item: Choice; name: string }) {
  return <span className="grid h-20 w-full place-items-center overflow-hidden rounded-lg bg-background [&_img]:size-full [&_img]:min-h-0 [&_img]:object-contain">
    {item.kind === "audio" ? <AudioLines size={28} /> : "ref" in item ?
      <MediaPreview file={item.preview} name={name} output={item.kind} thumbnail /> :
      item.kind === "video" ? <video className="size-full object-contain" aria-label={name} muted preload="metadata"
        src={assetUrl(item.upload.id) + "/raw"} /> :
        <img loading="lazy" src={assetUrl(item.upload.id) + (item.upload.hasThumbnail ? "/thumbnail" : "/raw")} alt={name} />}
  </span>;
}

function Playback({ item, remove }: { item: Choice; remove: () => void }) {
  return <div className="grid min-w-0 grid-cols-[1fr_auto] items-center gap-3 rounded-xl bg-background p-2">
    {"ref" in item ? <MediaPreview file={item.preview} name={item.title} output={item.kind} />
      : <MediaPlayer src={assetUrl(item.upload.id) + "/raw"} name={item.title} output={item.kind} />}
    <Button size="sm" variant="secondary" onPress={remove}>{item.kind === "audio" ? "移除音色" : "移除视频"}</Button>
  </div>;
}

function Picker({ selected, kind, add }: { selected: Members<Choice>; kind: SubjectKind; add: (item: Choice) => void }) {
  const user = useUser();
  const nodes = useCanvas(state => state.document.nodes);
  const [source, choose] = useState("当前画布");
  const [filter, search] = useState("");
  const generated = source === "生成历史";
  const personal = source === "我保存的";
  const uploads = useInfiniteQuery({
    queryKey: [...(personal ? [savedUrl] : generated ? ["generationHistory"] : uploadsKey), user.id, "subject", kind], gcTime: 0,
    enabled: source !== "当前画布",
    initialPageParam: 0,
    queryFn: ({ signal, pageParam }) => request<{items: MediaItem[]; total: number}>({
      url: personal ? savedUrl : generated ? generationUrl : uploadsUrl, signal, params: {mediaType: kind, page: pageParam, size: 36},
    }),
    getNextPageParam: (last, pages) => pages.length * 36 < last.total ? pages.length : undefined,
  });
  const choices: Choice[] = source === "当前画布" ? nodes.flatMap(node => {
    const item = referenceOf(node);
    return item?.kind === kind ? [{ key: node.id, title: label(node), ...item }] : [];
  }) : (uploads.data?.pages.flatMap(page => page.items) ?? []).map(upload => ({
    key: "upload:" + upload.id, title: itemName(upload), upload, kind, durationMs: upload.durationMs,
  }));
  const title = titles[kind];
  const options = choices.filter(item => item.title.toLowerCase().includes(filter.trim().toLowerCase()));
  return <section className="grid min-h-0 grid-rows-[auto_1fr] gap-2 border-t border-border pt-3" aria-label={"选择" + title}>
    <div className="flex items-center gap-1">
      {["当前画布", "我上传的", "我保存的", "生成历史"].map(value => <Button key={value} size="sm" aria-pressed={source === value}
        variant={source === value ? "secondary" : "ghost"} onPress={() => { choose(value); search(""); }}>{value}</Button>)}
      <TextField className="ml-auto w-48" value={filter} onChange={search} aria-label={"筛选" + title}>
        <Input placeholder={"按名称筛选" + title} />
      </TextField>
    </div>
    <div className="nowheel min-h-0 overflow-auto p-1 text-sm">
      {source !== "当前画布" && uploads.isError && <p role="alert">{errorText(uploads.error)}</p>}
      <div className="grid grid-cols-4 gap-2">
        {options.map(item => <Button variant="ghost" key={item.key} aria-label={"添加 " + item.title}
          isDisabled={!accepts(selected, kind) || !validDuration(kind, item.durationMs) ||
            selected.images.some(choice => choice.key === item.key)}
          className="block h-auto min-w-0 whitespace-normal cursor-pointer rounded-xl p-1 hover:bg-default disabled:cursor-default disabled:opacity-45"
          onPress={() => add(item)}>
          <Thumbnail item={item} name={item.title} />
          <span title={item.title} className="mt-1 block truncate">{item.title}</span>
          {kind !== "image" && <span className="text-xs">{item.durationMs == null ? "时长未知" : item.durationMs / 1000 + " 秒"}</span>}
        </Button>)}
      </div>
      {!options.length && <p className="py-6 text-center text-muted">
        {source !== "当前画布" && uploads.isPending ? "读取中…" : "暂无匹配" + title}
      </p>}
      {source !== "当前画布" && uploads.hasNextPage && <Button size="sm" variant="ghost" isDisabled={uploads.isFetching}
        onPress={() => void uploads.fetchNextPage()}>加载更多</Button>}
    </div>
  </section>;
}

function SubjectDialog({ node, subject, close }: { node: CanvasNode; subject: Subject; close: () => void }) {
  const editor = useEditor();
  const nodes = useCanvas(state => state.document.nodes);
  const [name, rename] = useState(label(node));
  const [description, describe] = useState(subject.description);
  const [category, classify] = useState(subject.category);
  const [selection, stage] = useState(() => mapMembers<SubjectReference, Choice>(subject, ref => {
    const upstream = nodes.find(n => n.id === ref.sourceId);
    const kind = ref.file.mimeType.split("/")[0] as SubjectKind;
    return { key: ref.sourceId ?? ref.file.url, kind, ref, title: upstream ? label(upstream) : titles[kind], preview: ref.file };
  }));
  const { images, voice, video } = selection;
  const [kind, choose] = useState<SubjectKind>("image");
  const [picking, setPicking] = useState(false);
  function add(item: Choice) {
    if (!accepts(selection, item.kind) || !validDuration(item.kind, item.durationMs)) return;
    if (item.kind === "image") stage({ ...selection, images: [...images, item] });
    else if (item.kind === "video") stage({ images: [], video: item });
    else stage({ ...selection, voice: item });
    setPicking(false);
    choose("image");
  }

  const [plan, setPlan] = useState<{sources: MediaItem[]; edit: SubjectEdit}>();
  const problem = (voice && !images.length ? "请补充主图以保留音色，或移除音色后改用视频。" : "") ||
    subjectNameError(name) || (assetNames(nodes, node.id).has(name.trim()) ? "画布已有同名资产，请另取名称"
    : [...description].length > 1000 ? "主体描述最多 1000 字" : "");

  function save() {
    if (problem) return;
    const sources: MediaItem[] = [];
    const refs = mapMembers(selection, item => "upload" in item ? { placement: sources.push(item.upload) - 1 } : item.ref);
    if (sources.length) {
      setPlan({ sources, edit: { targetId: node.id, label: name.trim(), subject: { category, description, ...refs } } });
      return;
    }
    const existing = mapMembers(selection, item => {
      if ("upload" in item) throw new Error("素材尚未放入画布");
      return item.ref;
    });
    editor.edit(current => applySubject(renameAsset(current, node.id, name.trim()), node.id,
      { category, description, ...existing }), true);
    close();
  }

  return <Modal.Backdrop isOpen variant="opaque" onOpenChange={open => !open && !plan && (picking ? setPicking(false) : close())}>
    <Modal.Container className="ws-container" placement="center">
      <Modal.Dialog aria-label="主体设置" className="ws-subject nodrag nopan nowheel">
        <header><Modal.Heading>{picking ? "选择" + titles[kind] : "主体设置"}</Modal.Heading>
          <Button isIconOnly variant="ghost" aria-label="关闭" onPress={() => picking ? setPicking(false) : close()}><X size={16} /></Button>
        </header>
        {picking ? <>
          <Picker selected={selection} kind={kind} add={add} />
          <p className="px-6 pb-4 text-xs text-muted">本机素材请先在画布左侧点「上传到画布」，再从「当前画布」选择。</p>
        </> : <>
        <div className="ws-subject-body">
          <section className="ws-subject-fields">
            <TextField value={name} onChange={rename} autoFocus>
              <Label>主体名称</Label><Input />
            </TextField>
            <Select value={category} onChange={value => classify(value as Subject["category"])}>
              <Label>主体类型</Label><Select.Trigger><Select.Value /><Select.Indicator /></Select.Trigger>
              <Select.Popover><ListBox>{subjectCategories.map(value =>
                <ListBox.Item key={value} id={value} textValue={value}>{value}</ListBox.Item>)}</ListBox></Select.Popover>
            </Select>
          </section>
          <div className="grid gap-3">
            <div className="flex items-center gap-1">
              {(["image", "audio", "video"] as const).map(value => <Button size="sm" key={value}
                variant={value === (video ? "video" : kind) ? "secondary" : "ghost"} aria-pressed={value === (video ? "video" : kind)}
                isDisabled={!accepts(selection, value)}
                onPress={() => { choose(value); setPicking(true); }}>+ {titles[value]}</Button>)}
              <span className="ml-auto text-xs text-muted">
                {video || kind === "video" ? "仅 1 段视频 · 2–15 秒" : kind === "audio" ? "可选 1 段音色 · 2–5 秒"
                  : "1 张主图，最多 3 张辅助图 · " + images.length + " / 4"}
              </span>
            </div>
            {video ? <Playback item={video} remove={() => stage({images: []})} /> : <>
              <div className="grid gap-1">
                <div className="grid grid-cols-4 gap-2">
                  {!images.length && <p className="col-span-4 grid h-20 place-items-center rounded-xl border border-dashed border-border text-sm text-muted">
                    {voice ? "请选择新的主图" : kind === "video" ? "选择一段独立视频" : "第一张图片将作为主图，也可选择独立视频"}
                  </p>}
                  {images.map((item, index) => <div key={item.key} className="relative min-w-0 text-center text-sm">
                    <Thumbnail item={item} name={(index ? "辅助图 " : "主图 ") + item.title} />
                    <Button isIconOnly size="sm" variant="secondary" className="absolute top-1 right-1" aria-label={"移除 " + item.title}
                      onPress={() => { stage({ ...selection, images: images.filter(value => value !== item) }); choose("image"); }}><X size={14} /></Button>
                    {index ? <Button size="sm" variant="ghost" aria-label={"设为主图 " + item.title}
                      onPress={() => stage({ ...selection, images: [item, ...images.filter(value => value !== item)] })}>设为主图</Button>
                      : <span className="block py-2">主图</span>}
                  </div>)}
                </div>
                {voice && <Playback item={voice} remove={() => stage({images})} />}
              </div>
              </>}
          </div>
          <TextField value={description} onChange={describe}>
            <Label>主体描述</Label><TextArea rows={4} placeholder="选填，描述主体特征" />
            <span className="text-right text-xs text-muted">{[...description].length} / 1000</span>
          </TextField>
        </div>
        <Modal.Footer className="ws-subject-footer">
          {problem ? <p role="alert" className="mr-auto text-sm text-danger">{problem}</p>
            : !images.length && !video && <p className="mr-auto text-sm text-muted">请添加主图或独立视频，草稿暂时无法引用。</p>}
          <Button variant="ghost" onPress={close}>取消</Button>
          {!images.length && !voice && !video && !subject.images.length && !subject.video && <Button variant="secondary" isDisabled={!!problem} onPress={save}>保存草稿</Button>}
          <Button isDisabled={!!problem || (!images.length && !video)} onPress={save}>保存</Button>
        </Modal.Footer></>}
        {plan && <PlacementDialog sources={plan.sources} subjectEdit={plan.edit} close={() => setPlan(undefined)} onAdded={close} />}
      </Modal.Dialog>
    </Modal.Container>
  </Modal.Backdrop>;
}

function MainReference({ member, name }: { member: SubjectReference; name: string }) {
  // 新选的生成产物和截帧要等当前画布提交才获得只读媒体路径。在此之前仅预览同一个上游产物。
  const refreshing = useCanvas(state => state.status !== "saved" &&
    state.document.nodes.find(node => node.id === member.sourceId));
  const source = refreshing && referenceOf(refreshing);
  const file = source && source.ref.file.url === member.file.url ? source.preview : member.file;
  return <MediaPreview key={file.url} file={file} name={name} output={file.mimeType.split("/")[0]} />;
}

function Usage({ node }: { node: CanvasNode }) {
  const editor = useEditor();
  const projectId = editor.files.projectId;
  const [fileId, inspect] = useState<string>();
  const [error, report] = useState("");
  async function open() {
    report("");
    if (!await editor.flush()) return;
    try {
      const file = await editor.files.stat(editor.path);
      if (![file.revision, file.sha256].filter(Boolean).includes(editor.revision())) throw new Error("画布已变更，请重新打开");
      inspect(file.id);
    } catch (reason) { report(errorText(reason)); }
  }
  return <>
    <Button variant="ghost" className="block h-auto min-w-0 whitespace-normal p-0 ml-auto cursor-pointer underline" aria-label={label(node) + "使用记录"}
      onPress={() => void open()}>使用记录</Button>
    {error && <span role="alert">{error}</span>}
    {fileId && <SubjectHistory name={label(node)} projectId={projectId}
      usage={{canvasFileId: fileId, subjectId: node.id}} close={() => inspect(undefined)} />}
  </>;
}

export function SubjectBody({node}: {node: CanvasNode}) {
  const [open, show] = useState(false);
  const subject = subjectOf(node);
  if (!subject) return <p role="alert">主体资料无效</p>;
  const main = subject.video ?? subject.images[0];
  const voice = subject.voice ? " · 含音色" : node.data?.voicePending === true ? " · 音色待补" : "";
  return <>
    <div className="mx-2 grid min-h-28 place-items-center overflow-hidden rounded-xl bg-background px-3 py-2 text-sm text-muted">
      {main ? <MainReference member={main} name={label(node)} />
        : <p className="line-clamp-3 break-all">{subject.description || "连接图片或视频，或添加素材"}</p>}
    </div>
    <SubjectUpdates id={node.id} subject={subject} />
    <footer className="nodrag nopan flex flex-wrap items-center justify-between gap-1 p-3 text-xs text-muted">
      <span className="flex w-full gap-1">{subject.category} · {subject.video ? "独立视频" : main ? subject.images.length + " 张图片" + voice : "草稿"}<Usage node={node} /></span>
      <SubjectLibraryAction node={node} name={label(node)} full={!!main} />
      <Button variant="secondary" size="sm" onPress={() => show(true)}>
        {main ? <><Settings2 size={14} />主体设置</> : <><ImagePlus size={14} />添加素材</>}
      </Button>
    </footer>
    {open && <SubjectDialog node={node} subject={subject} close={() => show(false)} />}
  </>;
}
