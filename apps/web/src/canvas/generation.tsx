import { mediaNames as titles } from "@/components/assetLibrary/assetFormat";
import { ModelIcon } from "../modelIcon";
import { Button, Checkbox, Label, ListBox, Select, Modal } from "@heroui/react";
import { AudioLines, Check, Image, SlidersHorizontal, Video, X } from "lucide-react";
import { useEffect, useRef, useState } from "react";
import { isNodeOutput } from "@/nodes/nodeCore/values";
import { useMediaModels, type MediaModel, type MediaType } from "../mediaModels";
import { activeCandidateIndex, waitingInputs } from "./connections";
import { useCanvas } from "./editor";
import type { CanvasNode } from "./files";
import { candidatesOf, useGenerationTask } from "./generationTask";
import { MediaUpload } from "./mediaUpload";
import { MediaPreview } from "./mediaPreview";
import { useReferenceInput } from "./referenceInput";
import { promptOf } from "./mentions";
import { completeSubject } from "./subject";
import { PromptEditor } from "./promptEditor";
import { CancelTask } from "../comfyQueue";
import { modelParameters } from "./modelParameters";

const modelKey = (model: MediaModel) => JSON.stringify([model.providerId, model.modelId]);
const asText = (value: unknown) => typeof value === "string" ? value : "";

function Gallery({ node, type, select }: { node: CanvasNode; type: MediaType; select: Job["select"] }) {
  const candidates = candidatesOf(node, type);
  const Icon = { image: Image, video: Video, audio: AudioLines }[type];
  const outputs = node.data?.outputs;
  const result = outputs && typeof outputs === "object" && Reflect.get(outputs, type);
  const file = isNodeOutput(result) && typeof result.value === "object" ? result.value : undefined;
  return <section className="flex min-h-0 flex-col gap-3" aria-label="生成结果">
    <div className="grid min-h-0 flex-1 place-items-center overflow-auto rounded-2xl bg-background p-3">
      {file ? <MediaPreview nodeId={node.id} key={file.url} file={file} name="当前结果" output={type} /> :
        <div className="grid justify-items-center gap-3 text-sm text-muted"><Icon size={32} strokeWidth={1.3} />生成结果会显示在这里</div>}
    </div>
    {candidates.length > 1 && <div className="flex gap-2 overflow-x-auto p-1">
      {candidates.map((item, index) => {
        const chosen = item.url === file?.url;
        return <Button variant="ghost" type="button" key={item.url} aria-label={"选择候选 " + (index + 1)}
          onPress={() => select(item)} aria-pressed={chosen}
          className="relative grid size-16 min-w-0 p-0 shrink-0 cursor-pointer place-items-center overflow-hidden rounded-lg border border-border bg-background aria-pressed:border-foreground [&_img]:size-full">
          <MediaPreview thumbnail file={item} name={"候选 " + (index + 1)} output={type} />
          {chosen && <span className="absolute right-1 bottom-1 grid size-5 place-items-center rounded-full bg-foreground p-1 text-background"><Check size={12} /></span>}
        </Button>;
      })}
    </div>}
  </section>;
}

type Job = ReturnType<typeof useGenerationTask>;
type Props = { node: CanvasNode; type: MediaType; onOpenChange?: (open: boolean) => void };

function Speakers({ node, model, job }: { node: CanvasNode; model?: MediaModel; job: Job }) {
  const nodes = useCanvas(state => state.document.nodes);
  const { mentions } = promptOf(node);
  const selected = Array.isArray(node.data?.speakers) ? node.data.speakers.filter(id => typeof id === "string") : [];
  const subjects = nodes.filter(source => mentions.some(item => item.sourceId === source.id) && completeSubject(source)?.voice);
  const enabled = model && (model.audio === true || model.audio === "optional" && node.data?.generateAudio === true);
  const available = model?.mode.some(mode => Array.isArray(mode) && mode.some(item => item.startsWith("voiceReference:")));
  if ((!enabled || !subjects.length) && !selected.length) return null;
  return <fieldset className="grid gap-2">
    <legend>角色发声</legend>
    {!enabled ? <p className="text-xs text-muted">已保留发声选择，启用音轨后生效。</p> : !available && <p className="text-xs text-muted">此模型不支持专属音色。普通音频参考无法保证音色一致。</p>}
    {[...new Set([...subjects.map(source => source.id), ...selected])].map(id => {
      const source = subjects.find(item => item.id === id);
      const active = selected.includes(id);
      return <Checkbox key={id} isSelected={active} isDisabled={!active && (!enabled || !source || !available)}
        onChange={() => job.patch({speakers:active ? selected.filter(item => item !== id) : [...selected, id]})}>
        <Checkbox.Content>
          <Checkbox.Control><Checkbox.Indicator /></Checkbox.Control>
          <Label>{source ? asText(source.data?.label) + "发声" : "失效的音色，请取消选择"}</Label>
        </Checkbox.Content>
      </Checkbox>;
    })}
  </fieldset>;
}

function Editor({ node, type, job, close }: Props & { job: Job; close: () => void }) {
  const status = useRef<HTMLDivElement>(null);
  const catalog = useMediaModels();
  const models = catalog.data?.filter(item => item.type === type) ?? [];
  const data = node.data ?? {};
  const prompt = asText(data.prompt);
  const key = asText(data.model);
  const model = models.find(item => modelKey(item) === key);
  // 只有已确认的参数参与保存和服务端解析，取消、关闭或再次换模型会放弃本次暂存。
  const [draft, setDraft] = useState<Record<string, unknown>>();
  function adjust(change: Record<string, unknown>) {
    if (saved.problems.length || draft) setDraft({ ...draft, ...change });
    else job.patch(change);
  }
  const saved = modelParameters(type, model, data, adjust);
  const form = draft ? modelParameters(type, model, { ...data, ...draft }, adjust) : saved;
  const parameters = saved.values;
  const refs = useReferenceInput(node, model, parameters);
  const [review, setReview] = useState<{ preview: typeof refs; accepted: boolean }>();
  const accepted = review?.preview === refs ? review.accepted : undefined;
  const saveError = useCanvas(state => state.error);
  const document = useCanvas(state => state.document);
  const waiting = waitingInputs(document, node.id);
  const details = useRef<HTMLDetailsElement>(null);
  const [expanded, setExpanded] = useState(false);
  useEffect(() => {
    if (details.current?.open && (refs.images.length || refs.videos.length || refs.audios.length)) details.current.scrollIntoView({block:"nearest"});
  }, [refs.images.length, refs.videos.length, refs.audios.length]);

  function invalid() {
    if (catalog.isError) return "模型读取失败，请重新打开";
    if (catalog.isPending) return "正在读取模型…";
    if (!model) return key ? "此模型不可用，请重新选择" : models.length ? "请选择生成模型" : "请先在设置中配置可用的" + titles[type] + "模型";
    if (waiting.waiting) return waiting.reason;
    if (draft) return "请确认或取消参数调整";
    if (refs.problem) return refs.problem;
    if (refs.frames.length && !accepted) return "请在模型输入预览中确认使用关键帧，或切换到支持视频参考的模型";
    if (model.protocol !== "comfyui" && refs.fields.mode === "text" && !model.mode.includes("text")) return "此模型需要提供参考，请选择支持纯文字的模型";
    if (!prompt.trim() || prompt.length > 100000) return "请填写 1 到 100000 字的提示词";
    if (saved.problems.length) return "请调整不兼容的参数，或更换模型";
    if (saved.invalidCount) return "请求张数应为 1 到 100 的整数";
    return "";
  }
  const problem = invalid();
  const input = { providerId: model?.providerId, modelId: model?.modelId, ...refs.fields,
    ...(refs.frames.length && accepted ? {confirmedFrames:refs.frames.map(({sourceId,sha256}) => ({sourceId,sha256}))} : {}),
    ...parameters };

  return <div className="grid min-h-0 grid-rows-[1fr_auto] gap-3">
    <div className="flex flex-col gap-4 overflow-y-auto px-1 pb-1 text-sm">
      <Select fullWidth value={key || "empty"} isDisabled={catalog.isPending}
        onChange={value => {
          const choice = models.find(item => modelKey(item) === value);
          if (!choice) return;
          setDraft(undefined);
          // 试选其他模型时，它独有的默认值只用于展示和请求，不写成原稿的显式参数。
          job.patch({
            model: modelKey(choice), modelLabel: choice.workflowScope === "personal" ? choice.modelId : choice.label,
            ...(!key ? modelParameters(type, choice, data, adjust).values : {}),
          });
        }}>
        <Label>生成模型</Label>
        <Select.Trigger>
          <Select.Value className="flex min-w-0 items-center gap-2 truncate" /><Select.Indicator />
        </Select.Trigger>
        <Select.Popover><ListBox>
          <ListBox.Item id="empty" textValue="选择模型" isDisabled>
            {!key && asText(data.modelLabel) ? asText(data.modelLabel) + "不可用" : "选择模型"}
          </ListBox.Item>
          {key && !model && <ListBox.Item isDisabled id={key} textValue={asText(data.modelLabel) || "原模型"}>
            {catalog.isPending ? "正在读取模型…" : (asText(data.modelLabel) || "原模型") + "不可用"}
          </ListBox.Item>}
          {models.map(item => <ListBox.Item key={modelKey(item)} id={modelKey(item)} textValue={item.label + " · " + item.providerLabel}>
            <ModelIcon id={item.modelId} /><span className="truncate">{item.label} · {item.providerLabel}</span>
          </ListBox.Item>)}
        </ListBox></Select.Popover>
      </Select>
      <MediaUpload node={node} />
      <PromptEditor node={node} closeEditor={close} placeholder={type === "audio" ? "填写台词或描述想要生成的声音" : "描述想要生成的画面"} />
      <fieldset className="grid min-w-0 gap-3" disabled={!model}>
        {form.fields}
      </fieldset>
      {model && (draft || saved.problems.length > 0) && <section aria-label="参数冲突" className="grid gap-2 rounded-xl bg-background p-3">
        <strong className="font-medium">调整参数或更换模型</strong>
        <ul className="grid gap-1 text-xs text-muted">
          {saved.problems.map(problem => <li className="break-all" key={String(problem)}>{problem}</li>)}
        </ul>
        {draft && <div className="flex justify-end gap-2">
          <Button size="sm" variant="secondary" onPress={() => setDraft(undefined)}>取消调整</Button>
          <Button size="sm" isDisabled={!!form.problems.length || form.invalidCount}
            onPress={() => { job.patch(form.values); setDraft(undefined); }}>确认调整</Button>
        </div>}
      </section>}
      {type === "video" && <Speakers node={node} model={model} job={job} />}
      <details ref={details} className="rounded-xl bg-background px-3 py-2" onToggle={event => {
        setExpanded(event.currentTarget.open);
        if (event.currentTarget.open) event.currentTarget.scrollIntoView({block: "nearest"});
      }}>
        <summary className="cursor-pointer">模型输入预览</summary>
        {refs.problem ? <p role="alert" className="mt-2">{refs.problem}</p> :
          <p aria-label="模型收到的文字" className="mt-2 leading-6 whitespace-pre-wrap break-all">{refs.text || (model?.protocol === "comfyui" ? "此工作流未绑定可预览的提示词" : "")}</p>}
          {refs.images.map(({sourceId, name, file, role}, index) => {
            const title = "图 " + (index + 1) + " · " + name + " · " + role;
            const frame = refs.frames.find(item => item.sourceId === sourceId);
            if (frame) return accepted === false ? null : <figure key={sourceId} className="mt-2 grid gap-2">
              <img alt={title} src={"data:image/jpeg;base64," + frame.jpeg} className="max-h-44 w-full rounded-lg object-contain" />
              <figcaption className="break-all text-xs">{title}</figcaption>
            </figure>;
            return <figure key={sourceId + ":" + index} className="mt-2 flex items-center gap-3">
              <div className="grid size-16 shrink-0 place-items-center overflow-hidden rounded-lg bg-surface">
                <MediaPreview thumbnail file={file} output="image" name={title} />
              </div>
              <figcaption className="break-all text-xs">{title}</figcaption>
            </figure>;
          })}
          {(["video", "audio"] as const).map(kind => (kind === "video" ? refs.videos : refs.audios)
            .map(({sourceId, name, file, role}, index) => {
              const title = titles[kind] + " " + (index + 1) + " · " + name + " · " + role;
              return <figure key={sourceId} className="mt-2 grid gap-2">
                <figcaption className="break-all text-xs">{title}</figcaption>
                <MediaPreview file={file} output={kind} name={title} />
              </figure>;
            }))}
          {!!refs.frames.length && <section className="mt-3 grid gap-2">
            <p className="text-xs text-muted">此模型仅接收图片。关键帧仅用于本次生图，保留主体原片，不新增素材。</p>
            <div className="flex items-center gap-2">
              {accepted === false ? <Button size="sm" variant="secondary" onPress={() => setReview(undefined)}>重新查看关键帧</Button> : <>
                {accepted ? <span>已确认关键帧</span> :
                  <Button size="sm" onPress={() => setReview({preview: refs, accepted:true})}>确认使用关键帧</Button>}
                <Button size="sm" variant="secondary" onPress={() => setReview({preview: refs, accepted:false})}>放弃提帧</Button>
              </>}
            </div>
          </section>}
      </details>
    </div>
    <footer className="flex items-center justify-between gap-3">
      <div ref={status} tabIndex={-1} className="max-h-24 overflow-auto text-xs break-all text-muted" role="status">
        {saveError || job.message || job.status}
        {problem && !job.busy && !saveError && <p>{expanded && problem === refs.problem && (refs.images.length || refs.videos.length || refs.audios.length)
          ? "请更换模型或修改参考。点击原文中的主体可查看或更换。"
          : problem}</p>}
      </div>
      {job.task?.workflowVersionNumber && job.task.canCancel ? <CancelTask key={job.task.id} task={job.task} /> :
      <Button isDisabled={job.busy || !!problem || !!saveError} onPress={() => {
        // 生成按钮随即禁用，把焦点留在弹窗内，方便按 Esc 返回画布。
        status.current?.focus();
        void job.submit(input);
      }}>
        {job.retry ? "重试生成" : "生成" + titles[type]}
      </Button>}
    </footer>
  </div>;
}

export function Generation({ node, type, onOpenChange }: Props) {
  const [open, setOpenState] = useState(false);
  const document = useCanvas(state => state.document);
  const job = useGenerationTask(node, type);
  const title = titles[type] + "生成";
  const candidates = candidatesOf(node, type);
  const count = candidates.length;
  const activeIdx = activeCandidateIndex(node, type);
  const waiting = waitingInputs(document, node.id);
  function setOpen(next: boolean) {
    setOpenState(next);
    onOpenChange?.(next);
  }
  return <div className="nodrag nopan grid gap-2 px-3 pb-3">
    {count > 1 && <div className="flex items-center justify-between gap-1 rounded-xl bg-background px-2 py-1 text-xs" aria-label="候选切换">
      <span className="shrink-0 text-muted">候选 {activeIdx + 1}/{count}</span>
      <div className="flex flex-wrap justify-end gap-1">
        {candidates.map((item, index) => {
          const chosen = index === activeIdx;
          return <Button
            key={item.url}
            size="sm"
            variant={chosen ? "primary" : "ghost"}
            className="h-6 min-w-6 px-1.5 text-xs"
            aria-label={`切换至候选 ${index + 1}`}
            aria-pressed={chosen}
            onPress={() => job.select(item)}
          >
            {index + 1}
          </Button>;
        })}
      </div>
    </div>}
    <div className="flex items-center justify-between gap-2">
      <span className="truncate text-xs text-muted">{job.status || (waiting.waiting ? "等待输入" : count ? count + " 个结果" : "待生成")}</span>
      <MediaUpload node={node} compact />
      <Button size="sm" variant="secondary" onPress={() => setOpen(true)}><SlidersHorizontal size={14} />编辑{title}</Button>
    </div>
    {open && <Modal.Backdrop isOpen onOpenChange={setOpen} variant="opaque">
      <Modal.Container placement="center">
        <Modal.Dialog aria-label={title} className="grid h-[min(640px,88vh)] w-[min(940px,90vw)] max-w-none grid-rows-[auto_minmax(0,1fr)] gap-4">
          <header className="flex items-center justify-between">
            <Modal.Heading>{asText(node.data?.label) || title}</Modal.Heading>
            <Button isIconOnly variant="ghost" aria-label="关闭编辑" onPress={() => setOpen(false)}><X size={18} /></Button>
          </header>
          <div className="grid min-h-0 grid-cols-2 gap-6">
            <Gallery node={node} type={type} select={job.select} />
            <Editor node={node} type={type} job={job} close={() => setOpen(false)} />
          </div>
        </Modal.Dialog>
      </Modal.Container>
    </Modal.Backdrop>}
  </div>;
}
