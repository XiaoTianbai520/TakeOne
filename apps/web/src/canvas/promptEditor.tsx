import { Button, Label, ListBox, Select, Modal } from "@heroui/react";
import { useLayoutEffect, useRef, useState } from "react";
import { isPendingUpstream } from "./connections";
import { useCanvas, useEditor } from "./editor";
import type { CanvasNode } from "./files";
import { MediaPreview } from "./mediaPreview";
import { available, connectReference, disconnect, fileInputs, promptOf, replaceSubject, setPrompt, splicePrompt } from "./mentions";
import { label, Preview } from "./node";
import { completeSubject } from "./subject";

type Target = { target: CanvasNode; close: () => void; closeEditor: () => void };

function Detail({ node, target, close, closeEditor }: Target & { node: CanvasNode }) {
  const { edit, locate } = useEditor();
  const nodes = useCanvas(state => state.document.nodes);
  const [replacement, select] = useState("");
  const subject = completeSubject(node);
  const alternatives = subject ? nodes.filter(item => item.id !== node.id && completeSubject(item)) : [];
  const candidate = alternatives.find(item => item.id === replacement);
  const preview = candidate ?? node;
  const shown = completeSubject(preview);
  const speaking = Array.isArray(target.data?.speakers) && target.data.speakers.includes(node.id);
  const missingVoice = speaking && !shown?.voice;
  return <Modal.Backdrop isOpen variant="opaque" onOpenChange={open => !open && close()}>
    <Modal.Container placement="center">
      <Modal.Dialog aria-label="提及详情" className="grid max-h-[80vh] gap-3 overflow-auto">
        <Modal.CloseTrigger aria-label="关闭详情" />
        <Modal.Heading className="break-all pr-10">{label(node)}</Modal.Heading>
        {subject && <section className="grid gap-2 text-sm">
          {alternatives.length ? <Select fullWidth value={replacement ? "node:" + replacement : "current"}
            onChange={key => select(key === "current" ? "" : String(key).slice(5))}>
            <Label>更换主体</Label>
            <Select.Trigger><Select.Value className="truncate" /><Select.Indicator /></Select.Trigger>
            <Select.Popover><ListBox>
              <ListBox.Item id="current" textValue="保留当前主体">保留当前主体</ListBox.Item>
              {alternatives.map(item => <ListBox.Item key={item.id} id={"node:" + item.id} textValue={label(item)}>{label(item)}</ListBox.Item>)}
            </ListBox></Select.Popover>
          </Select> : <p>当前画布没有其他完整主体</p>}
          {candidate ? <>
            <p className="break-all text-muted">仅将这个镜头中所有绑定的「{label(node)}」换成「{label(candidate)}」。
              {missingVoice ? "新主体没有音色，请先取消原角色发声。" : speaking ? "发声音色随主体更换。" : null}</p>
            <div className="flex justify-end gap-2">
              <Button size="sm" variant="secondary" onPress={close}>取消更换</Button>
              <Button size="sm" isDisabled={missingVoice} onPress={() => {
                edit(current => replaceSubject(current, target.id, node.id, candidate.id), true);
                close();
              }}>确认更换</Button>
            </div>
          </> : <>
            <p className="text-xs text-muted">编辑画布副本会影响引用它的其他未提交镜头。</p>
            <Button size="sm" variant="secondary" onPress={() => { locate(node.id); closeEditor(); }}>回到画布查看主体</Button>
          </>}
        </section>}
        <div className="grid gap-3 whitespace-pre-wrap break-all">
          {shown ? <>
            <p>{shown.category}{shown.description && " · " + shown.description}</p>
            {shown.video && <MediaPreview file={shown.video.file} output="video" name="独立视频" />}
            {shown.images.map(({file}, i) => <MediaPreview key={file.url + i} file={file} output="image" name={i ? "辅助图 " + i : "主图"} />)}
            {shown.voice && <MediaPreview file={shown.voice.file} output="audio" name="音色" />}
          </> : <Preview node={node} />}
        </div>
      </Modal.Dialog>
    </Modal.Container>
  </Modal.Backdrop>;
}

export function PromptEditor({ node, placeholder, closeEditor }: {node: CanvasNode; placeholder: string; closeEditor: () => void}) {
  const { edit, undo } = useEditor();
  const nodes = useCanvas(s => s.document.nodes);
  const [detail, show] = useState<string>();
  const selected = nodes.find(n => n.id === detail);
  const input = promptOf(node);
  const { prompt, mentions } = input;
  const edges = useCanvas(state => state.document.edges);
  const files = fileInputs(node);
  const unbound = edges.filter(edge => edge.target === node.id && !files.some(item => item.sourceId === edge.source) && !mentions.some(item => item.sourceId === edge.source));
  const field = useRef<HTMLTextAreaElement>(null);
  const mirror = useRef<HTMLDivElement>(null);
  const cursor = useRef<number>(undefined);
  const before = useRef<number>(undefined);
  const [search, open] = useState<{ start: number; end: number }>();
  const term = search ? prompt.slice(search.start + 1, search.end).toLowerCase() : "";
  const options = search ? nodes.filter(n => available(n, node) && label(n).toLowerCase().includes(term)) : [];

  // beforeinput 先记下原选区，避免相邻同名提及、选区替换时按公共前缀误判编辑位置。
  useLayoutEffect(() => {
    const element = field.current!;
    const capture = () => { before.current = element.selectionStart; };
    element.addEventListener("beforeinput", capture);
    return () => element.removeEventListener("beforeinput", capture);
  }, []);

  useLayoutEffect(() => {
    if (field.current && mirror.current) mirror.current.style.width = field.current.clientWidth + "px";
    if (cursor.current === undefined || !field.current) return;
    field.current.focus();
    field.current.setSelectionRange(cursor.current, cursor.current);
    cursor.current = undefined;
  });

  function replace(start: number, end: number, text: string, action?: string, source?: CanvasNode) {
    const next = splicePrompt(input, start, end, text, source?.id);
    // 只有本次手动输入的 @ 开始搜索。粘贴、拖放以及打开已有草稿均不会扫描原文。
    if (action === "insertText" && text === "@") open({ start: next.cursor - 1, end: next.cursor });
    else if (search && action && !source && start > search.start && end <= search.end && !text.includes("\n")) {
      open({ start: search.start, end: next.cursor });
    } else open(undefined);
    if (action !== "insertCompositionText") cursor.current = next.cursor;
    edit(doc => setPrompt(doc, node.id, next.input), true);
  }

  function choose(source: CanvasNode) {
    if (search) replace(search.start, search.end, "@" + label(source), undefined, source);
  }

  return <div className="grid gap-2">
    {files.map(item => {
      const source = nodes.find(n => n.id === item.sourceId);
      const edge = edges.find(e => e.source === item.sourceId && e.target === node.id);
      return source && edge && <div key={item.sourceId} className="flex items-center gap-2">
        <span className="min-w-0 flex-1 truncate">{item.role} · {label(source)}</span>
        {isPendingUpstream(source) && <span className="shrink-0 rounded border border-dashed border-border px-1.5 py-0.5 text-xs text-muted">等待输入</span>}
        <Button size="sm" variant="ghost" onPress={() => edit(doc => disconnect(doc, edge.id), true)}>断开连线</Button>
      </div>;
    })}
    {unbound.length > 0 && <section aria-label="核对未绑定连线" className="grid gap-2 rounded-xl bg-background p-3">
      <p>以下连线尚未绑定到提示词，请核对后再生成。</p>
      {unbound.map(edge => {
        const source = nodes.find(item => item.id === edge.source)!;
        return <div className="flex items-center gap-2" key={edge.id}>
          <span className="min-w-0 flex-1 truncate">{label(source)}</span>
          {available(source, node) && <Button size="sm" onPress={() => edit(doc => connectReference(doc, source.id, node.id), true)}>
            添加提及
          </Button>}
          <Button size="sm" variant="ghost" onPress={() => edit(doc => disconnect(doc, edge.id), true)}>断开连线</Button>
        </div>;
      })}
    </section>}
    <div className="flex justify-between">原始提示词<span className="text-xs text-muted">@ 引用画布资产</span></div>
    <div className="relative grid rounded-xl border border-border bg-background focus-within:border-foreground">
      <div aria-hidden ref={mirror} className="pointer-events-none absolute inset-0 overflow-hidden p-2 leading-6 whitespace-pre-wrap text-transparent [overflow-wrap:break-word]">
        {mentions.map((item, index) => <span key={item.start}>
          {prompt.slice(mentions[index - 1]?.end ?? 0, item.start)}
          <span className="rounded bg-foreground/15">{prompt.slice(item.start, item.end)}</span>
        </span>)}
        {prompt.slice(mentions.at(-1)?.end ?? 0)}{"\n"}
      </div>
      <textarea ref={field} value={prompt} rows={5} aria-label="原始提示词" placeholder={placeholder}
        className="relative w-full resize-none bg-transparent p-2 leading-6 outline-none"
        onScroll={e => { if (mirror.current) mirror.current.scrollTop = e.currentTarget.scrollTop; }}
        onClick={e => {
          open(undefined);
          const {selectionStart, selectionEnd} = e.currentTarget;
          const item = mentions.find(item => item.start <= selectionStart && selectionStart < item.end);
          if (item && selectionStart === selectionEnd) show(item.sourceId);
        }}
        onPaste={e => {
          e.preventDefault();
          const {selectionStart,selectionEnd} = e.currentTarget;
          if (!e.clipboardData.types.includes("text/plain")) return;
          replace(selectionStart, selectionEnd, e.clipboardData.getData("text/plain").replace(/\r\n?/g, "\n"));
        }}
        onKeyDown={e => {
          if (e.nativeEvent.isComposing) return;
          if (search && ["Home","End","ArrowLeft","ArrowRight"].includes(e.key)) open(undefined);
          if (search && e.key === "Escape") { e.stopPropagation(); e.preventDefault(); open(undefined); }
          if (search && e.key === "Enter" && options.length) { e.preventDefault(); choose(options[0]); }
          if ((e.ctrlKey || e.metaKey) && e.key.toLowerCase() === "z") {
            e.preventDefault(); open(undefined); void undo();
          }
        }}
        onChange={e => {
          const event = e.nativeEvent as InputEvent;
          const { value, selectionEnd: cursorAfter } = e.target;
          const end = prompt.length - (value.length - cursorAfter);
          let start = Math.min(before.current ?? end, end, cursorAfter);
          before.current = undefined;
          if (event.data && value.slice(0, cursorAfter).endsWith(event.data)) start = Math.min(start, cursorAfter - event.data.length);
          if (value.slice(0, start) !== prompt.slice(0, start)) {
            start = 0;
            while (start < Math.min(end, cursorAfter) && value[start] === prompt[start]) start++;
          }
          replace(start, end, value.slice(start, cursorAfter), event.inputType);
        }} />
    </div>
    {search && <div className="grid max-h-36 overflow-auto rounded-xl border border-border p-1">
      {options.map(item => <Button size="sm" variant="ghost" key={item.id} aria-label={"提及 " + label(item)}
        className="justify-between" onPress={() => choose(item)}>
        <span className="truncate">{label(item)}</span>
        {isPendingUpstream(item) && <span className="text-xs text-muted">等待输入</span>}
      </Button>)}
      {!options.length && <p className="p-2 text-muted">当前画布没有匹配的资产</p>}
    </div>}
    {mentions.length > 0 && <div className="flex flex-wrap gap-1">
      {mentions.map(item => {
        const text = prompt.slice(item.start, item.end);
        return <Button key={item.start} size="sm" variant="secondary" aria-label={"查看提及 " + text.slice(1)}
          className="max-w-full" onPress={() => show(item.sourceId)}><span className="truncate">{text}</span></Button>;
      })}
    </div>}
    {selected && <Detail node={selected} target={node} closeEditor={closeEditor} close={() => show(undefined)} />}
  </div>;
}
