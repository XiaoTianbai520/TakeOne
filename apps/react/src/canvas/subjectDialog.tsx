import { Button, Input, Label, ListBox, Modal, Select, TextArea, TextField } from "@heroui/react";
import { useInfiniteQuery } from "@tanstack/react-query";
import { ImagePlus, Settings2, X } from "lucide-react";
import { useState } from "react";
import { PlacementDialog, type SubjectEdit } from "../library/placement";
import { generationUrl, itemName, type MediaItem } from "../library/history";
import { assetUrl, uploadsKey, uploadsUrl } from "../library/upload";
import { errorText, request, useUser } from "../session";
import { assetNames, renameAsset } from "./assetActions";
import { useCanvas, useEditor } from "./editor";
import type { CanvasNode } from "./files";
import { MediaPreview } from "./mediaPreview";
import { label } from "./node";
import { applySubject, imageOf, subjectCategories, subjectNameError, subjectOf,
  type Subject, type SubjectImage } from "./subject";

type Choice = { key: string; title: string } & (
  { image: SubjectImage; preview: SubjectImage["file"] } | { upload: MediaItem }
);

function Thumbnail({ item, name }: { item: Choice; name: string }) {
  return <span className="grid h-20 w-full place-items-center overflow-hidden rounded-lg bg-background [&_img]:size-full [&_img]:min-h-0 [&_img]:object-contain">
    {"image" in item ? <MediaPreview file={item.preview} name={name} output="image" /> :
      <img loading="lazy" src={assetUrl(item.upload.id) + (item.upload.hasThumbnail ? "/thumbnail" : "/raw")} alt={name} />}
  </span>;
}

function ImagePicker({ selected, add }: { selected: Choice[]; add: (item: Choice) => void }) {
  const user = useUser();
  const nodes = useCanvas(state => state.document.nodes);
  const [source, choose] = useState("当前画布");
  const [filter, search] = useState("");
  const generated = source === "生成历史";
  const uploads = useInfiniteQuery({
    queryKey: [...(generated ? ["generationHistory"] : uploadsKey), user.id, "subject", "image"], gcTime: 0,
    enabled: source !== "当前画布",
    initialPageParam: 0,
    queryFn: ({ signal, pageParam }) => request<{items: MediaItem[]; total: number}>({
      url: generated ? generationUrl : uploadsUrl, signal, params: {mediaType: "image", page: pageParam, size: 36},
    }),
    getNextPageParam: (last, pages) => pages.length * 36 < last.total ? pages.length : undefined,
  });
  const choices: Choice[] = source === "当前画布" ? nodes.flatMap(node => {
    const item = imageOf(node);
    return item ? [{ key: node.id, title: label(node), ...item }] : [];
  }) : (uploads.data?.pages.flatMap(page => page.items) ?? []).map(upload => ({
    key: "upload:" + upload.id, title: itemName(upload), upload,
  }));
  const options = choices.filter(item => item.title.toLowerCase().includes(filter.trim().toLowerCase()));
  return <section className="grid min-h-0 grid-rows-[auto_1fr] gap-2 border-t border-border pt-3" aria-label="选择图片">
    <div className="flex items-center gap-1">
      {["当前画布", "我上传的", "生成历史"].map(value => <Button key={value} size="sm" aria-pressed={source === value}
        variant={source === value ? "secondary" : "ghost"} onPress={() => { choose(value); search(""); }}>{value}</Button>)}
      <TextField className="ml-auto w-48" value={filter} onChange={search} aria-label="筛选图片">
        <Input placeholder="按名称筛选图片" />
      </TextField>
    </div>
    <div className="nowheel min-h-0 overflow-auto p-1 text-sm">
      {source !== "当前画布" && uploads.isError && <p role="alert">{errorText(uploads.error)}</p>}
      <div className="grid grid-cols-4 gap-2">
        {options.map(item => <button key={item.key} title={item.title} aria-label={"添加 " + item.title}
          disabled={selected.length >= 4 || selected.some(choice => choice.key === item.key)}
          className="min-w-0 cursor-pointer rounded-xl p-1 hover:bg-default disabled:cursor-default disabled:opacity-45"
          onClick={() => add(item)}>
          <Thumbnail item={item} name={item.title} />
          <span className="mt-1 block truncate">{item.title}</span>
        </button>)}
      </div>
      {!options.length && <p className="py-6 text-center text-muted">
        {source !== "当前画布" && uploads.isPending ? "读取中…" : "暂无匹配图片"}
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
  const [images, stage] = useState<Choice[]>(() => subject.images.map(image => {
    const upstream = nodes.find(n => n.id === image.sourceId);
    return { key: image.sourceId, image, title: upstream ? label(upstream) : "图片", preview: image.file };
  }));
  const [plan, setPlan] = useState<{sources: MediaItem[]; edit: SubjectEdit}>();
  const problem = subjectNameError(name) || (assetNames(nodes, node.id).has(name.trim()) ? "画布已有同名资产，请另取名称"
    : [...description].length > 1000 ? "主体描述最多 1000 字" : "");

  function save() {
    if (problem) return;
    const sources: MediaItem[] = [];
    const existing: SubjectImage[] = [];
    const refs = images.map(item => {
      if ("upload" in item) return { placement: sources.push(item.upload) - 1 };
      existing.push(item.image);
      return item.image;
    });
    if (sources.length) {
      setPlan({ sources, edit: { targetId: node.id, label: name.trim(), subject: { category, description, images: refs } } });
      return;
    }
    editor.edit(current => applySubject(renameAsset(current, node.id, name.trim()), node.id,
      { category, description, images: existing }), true);
    close();
  }

  return <Modal.Backdrop isOpen variant="opaque" onOpenChange={open => !open && !plan && close()}>
    <Modal.Container placement="center">
      <Modal.Dialog aria-label="主体设置" className="nodrag nopan nowheel grid h-[min(640px,90vh)] w-[min(920px,94vw)] max-w-none grid-rows-[auto_minmax(0,1fr)_auto] gap-4">
        <Modal.Heading>主体设置</Modal.Heading>
        <div className="grid min-h-0 grid-cols-[280px_minmax(0,1fr)] gap-6">
          <section className="grid content-start gap-4 overflow-auto border-r border-border pr-5">
            <TextField value={name} onChange={rename} autoFocus>
              <Label>主体名称</Label><Input />
            </TextField>
            <Select value={category} onChange={value => classify(value as Subject["category"])}>
              <Label>主体类型</Label><Select.Trigger><Select.Value /><Select.Indicator /></Select.Trigger>
              <Select.Popover><ListBox>{subjectCategories.map(value =>
                <ListBox.Item key={value} id={value} textValue={value}>{value}</ListBox.Item>)}</ListBox></Select.Popover>
            </Select>
            <TextField value={description} onChange={describe}>
              <Label>主体描述</Label><TextArea rows={6} placeholder="选填，描述主体特征" />
            </TextField>
            <span className="text-right text-xs text-muted">{[...description].length} / 1000</span>
          </section>
          <div className="grid min-h-0 grid-rows-[auto_auto_minmax(0,1fr)] gap-3">
            <div className="flex justify-between text-sm"><h3>图片参考</h3>
              <span className="text-muted">1 张主图，最多 3 张辅助图 · {images.length} / 4</span></div>
            <div className="grid h-32 grid-cols-4 gap-2">
              {!images.length && <p className="col-span-4 grid place-items-center rounded-xl border border-dashed border-border text-sm text-muted">
                选择下方图片，第一张将作为主图
              </p>}
              {images.map((item, index) => <div key={item.key} className="relative min-w-0 text-center text-sm">
                <Thumbnail item={item} name={(index ? "辅助图 " : "主图 ") + item.title} />
                <Button isIconOnly size="sm" variant="secondary" className="absolute top-1 right-1" aria-label={"移除 " + item.title}
                  onPress={() => stage(images.filter(value => value !== item))}><X size={14} /></Button>
                {index ? <Button size="sm" variant="ghost" aria-label={"设为主图 " + item.title}
                  onPress={() => stage([item, ...images.filter(value => value !== item)])}>设为主图</Button>
                  : <span className="block py-2">主图</span>}
              </div>)}
            </div>
            <ImagePicker selected={images} add={item => stage([...images, item])} />
          </div>
        </div>
        <Modal.Footer>
          {problem ? <p role="alert" className="mr-auto text-sm text-danger">{problem}</p>
            : !images.length && <p className="mr-auto text-sm text-muted">请添加主图，草稿暂时无法引用。</p>}
          <Button variant="ghost" onPress={close}>取消</Button>
          {!images.length && !subject.images.length && <Button variant="secondary" isDisabled={!!problem} onPress={save}>保存草稿</Button>}
          <Button isDisabled={!!problem || !images.length} onPress={save}>保存</Button>
        </Modal.Footer>
        {plan && <PlacementDialog sources={plan.sources} subjectEdit={plan.edit} close={() => setPlan(undefined)} onAdded={close} />}
      </Modal.Dialog>
    </Modal.Container>
  </Modal.Backdrop>;
}

function MainImage({ image, name }: { image: SubjectImage; name: string }) {
  // 新选的生成图和截帧要等当前画布提交才获得只读媒体路径。在此之前仅预览同一个上游产物。
  const refreshing = useCanvas(state => state.status !== "saved" &&
    state.document.nodes.find(node => node.id === image.sourceId));
  const source = refreshing && imageOf(refreshing);
  const file = source && source.image.file.url === image.file.url ? source.preview : image.file;
  return <MediaPreview key={file.url} file={file} name={name} output="image" />;
}

export function SubjectBody({node}: {node: CanvasNode}) {
  const [open, show] = useState(false);
  const subject = subjectOf(node);
  if (!subject) return <p role="alert">主体资料无效</p>;
  const main = subject.images[0];
  return <>
    <div className="mx-2 grid min-h-28 place-items-center overflow-hidden rounded-xl bg-background px-3 py-2 text-sm text-muted">
      {main ? <MainImage image={main} name={label(node)} />
        : <p className="line-clamp-3 break-all">{subject.description || "拖入图片连线，或添加素材"}</p>}
    </div>
    <footer className="nodrag nopan flex items-center justify-between p-3 text-xs text-muted">
      <span>{subject.category} · {main ? subject.images.length + " 张图片" : "草稿"}</span>
      <Button variant="secondary" size="sm" onPress={() => show(true)}>
        {main ? <><Settings2 size={14} />主体设置</> : <><ImagePlus size={14} />添加素材</>}
      </Button>
    </footer>
    {open && <SubjectDialog node={node} subject={subject} close={() => show(false)} />}
  </>;
}
