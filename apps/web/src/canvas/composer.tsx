import { Button, ListBox, Select } from "@heroui/react";
import { useLayoutEffect, useRef, useState } from "react";
import { ArrowUp, Plus, SlidersHorizontal, X } from "lucide-react";
import { useTextModels } from "../assistant/modelPicker";
import { useMediaModels } from "../mediaModels";
import { useEditor, useCanvas } from "./editor";
import type { CanvasNode } from "./files";
import { available, disconnect, promptOf, setPrompt, splicePrompt } from "./mentions";
import { kind, label, nodeLabels } from "./nodeTypes";
import { getNodeOutputMedia, hasNodeOutput } from "./connections";
import { useGenerationRecovery } from "./generationRecovery";
import type { useGenerationTask } from "./generationTask";
import { modelParameters } from "./modelParameters";
import { ModelInputPreview } from "./modelInputPreview";
import { useReferenceInput } from "./referenceInput";
import { useNodeUrl } from "./nodeMedia";
import { useWritingPreview, type WritingInputState } from "./writing/usePreview";
import { WritingPreview } from "./writing/Preview";

function ReferencePhoto({ node }: { node: CanvasNode }) {
  const url = useNodeUrl(getNodeOutputMedia(node));
  return url ? <img alt="" src={url} /> : null;
}

function nameOf(node: CanvasNode) {
  return nodeLabels[node.type as keyof typeof nodeLabels];
}

export function Composer({ node: rendered, task, writing, children }: {
  children?: React.ReactNode;
  node: CanvasNode; task?: ReturnType<typeof useGenerationTask>; writing?: WritingInputState;
}) {
  const editor = useEditor();
  const doc = useCanvas(s => s.document);
  // React Flow 的卡片属性会晚于本次输入更新。受控文本框必须直接采用当前画布值。
  const node = doc.nodes.find(n => n.id === rendered.id) ?? rendered;
  const [open, pick] = useState(false);
  const [more, toggle] = useState(false);
  const [active, highlight] = useState(0);
  const ref = useRef<HTMLTextAreaElement>(null);
  const previewTitle = useRef<HTMLElement>(null);
  function recheck(action: () => void): React.ComponentProps<typeof Button>["onClick"] {
    return event => {
      // 核对时按钮会禁用或卸载。同步移交焦点，回执不能抢走用户已移开的焦点。
      if (event.currentTarget === document.activeElement) {
        const title = previewTitle.current;
        const target = title?.closest("details")?.open ? title : ref.current;
        target?.focus({ preventScroll:true });
      }
      action();
    };
  }
  const k = kind(node)!.output;
  const input = promptOf(node);
  const prompt = input.prompt;
  const selection = useRef<{start:number; end:number}>(undefined);
  useLayoutEffect(() => {
    const el = ref.current!;
    // 原生 beforeinput 覆盖粘贴、退格和 Delete，记录修改前的真实选区。
    function record() {
      selection.current = {start:el.selectionStart,end:el.selectionEnd};
    }
    el.addEventListener("beforeinput",record);
    return () => el.removeEventListener("beforeinput",record);
  }, []);
  const cursorAfterEdit = useRef<number>(undefined);
  useLayoutEffect(() => {
    const offset = cursorAfterEdit.current;
    if (offset === undefined) return;
    cursorAfterEdit.current = undefined;
    ref.current?.setSelectionRange(offset, offset);
  }, [input.prompt, node.data]);
  const sources = Array.from(new Set(input.mentions.map(m => m.sourceId)))
    .map(id => doc.nodes.find(n => n.id === id)).filter(n => n !== undefined);
  const choices = doc.nodes.filter(a => available(a, node));
  const text = useTextModels("writing");
  const media = useMediaModels();
  const models = k === "text" ? text : media.data?.filter(model => model.type === k) ?? [];
  const index = models.findIndex(model => model.modelId === node.data?.modelId && model.providerId === node.data.providerId);
  const model = index < 0 ? undefined : models[index];
  const parameters = node.data?.parameters as Record<string, unknown>;
  function patch(changes: Record<string, unknown>) {
    editor.edit(doc => ({ ...doc, nodes: doc.nodes.map(n =>
      n.id === node.id ? { ...n, data: { ...n.data, ...changes } } : n) }), true);
  }
  function selectModel(i: number) {
    const next = models[i];
    const { providerId, modelId } = next;
    const defaults = "type" in next ? modelParameters(next.type, next, parameters, () => {}).values : {};
    // 清空的选项在保存时会省略，切换时也不能用 undefined 覆盖新模型的默认值。
    const kept = Object.fromEntries(Object.entries(parameters).filter(([,value]) => value !== undefined));
    patch({ providerId, modelId, parameters: { ...defaults, ...kept } });
  }
  const selected = model && "type" in model ? model : undefined;
  const form = selected ? modelParameters(selected.type, selected, parameters, change =>
    patch({ parameters: { ...parameters, ...change } })) : undefined;
  const refs = useReferenceInput(node, selected, parameters);
  const unavailable = model || !node.data?.modelId ? "" : "当前模型不可用，请更换模型。";
  const checked = useWritingPreview(writing, sources, prompt, !!node.data?.modelId, text[index]);
  const problem = k === "text" ? checked.problem
    : form?.problems.length ? form.problems.join("。") + "。请调整参数或切换模型。"
    : selected ? refs.problem : unavailable;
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
    cursorAfterEdit.current = cursor;
    editor.edit((d) => setPrompt(d, node.id, next), true);
    pick(false);
    el.focus();
  }
  const inputFields = selected && refs.fields.revision ? {
    mediaType: selected.type, providerId: selected.providerId, modelId: selected.modelId, ...parameters, ...refs.fields,
  } : undefined;
  const submit = inputFields && task ? () => void task.submit(inputFields) : checked.submit;
  const {retry,withdraw,warning} = useGenerationRecovery(node.id,task?.recovery,problem || refs.pending ? undefined : inputFields);
  const locked = !submit || !!problem || !model || sources.some(n => !hasNodeOutput(n)) || !!task?.busy;
  const button = k === "text" ? "写作" : hasNodeOutput(node) ? "重新生成" : "生成";
  return (
    <section
      className="ws-prompt nc nc-composer nodrag nopan nowheel"
      data-reserve-alert={writing && !model && !problem ? "" : undefined}
      aria-label={label(node) + " " + nameOf(node) + "提示词面板"}
      onKeyDown={(e) => {
        if (e.key === "Escape") {
          if (open) pick(false);
          else if (more) toggle(false);
          else {
            editor.store.getState().view?.select([]);
            document.querySelector<HTMLElement>(".canvasStage")?.focus({ preventScroll: true });
          }
        }
        if (e.key === "Enter" && (e.ctrlKey || e.metaKey) && !locked && prompt.trim() && !e.nativeEvent.isComposing) { e.preventDefault(); submit(); }
      }}>
      <div className="nc-row nc-refs">
        <Button variant="ghost" aria-label="添加参考" onClick={() => { highlight(0); pick(!open); }}>
          <Plus size={16} />
        </Button>
        {sources.map((a) => (
          <Button variant="ghost"
            key={a.id}
            onClick={() => {
              const edge = doc.edges.find((edge) => edge.source === a.id && edge.target === node.id);
              if (edge) editor.edit((d) => disconnect(d, edge.id), true);
            }}
            aria-label={"移除参考 " + label(a)}>
            {a.type === "imageNode" && <ReferencePhoto node={a} />}
            <span>
              {label(a)}
              {!hasNodeOutput(a) ? " · 等待输入" : ""}
            </span>
            <X size={13} />
          </Button>
        ))}
      </div>
      {open && <div className="nc-options" role="group" aria-label="画布参考">
        {choices.length ? choices.map((a, i) => (
          <Button variant="ghost" key={a.id} aria-pressed={i === active} onClick={() => insert(a)}>
            {nameOf(a)} · {label(a)}
          </Button>
        )) : "当前画布暂无可用参考"}
      </div>}
      {children}
      <textarea
        aria-label="创作提示词"
        placeholder={k === "text" ? "输入写作要求，选中正文可局部修改…" : "描述你想创作的" + nameOf(node) + "，输入 @ 引用素材…"}
        value={prompt}
        ref={ref}
        onKeyDown={event => {
          if (!open || !choices.length || event.nativeEvent.isComposing || event.ctrlKey || event.metaKey) return;
          if (event.key === "Enter") {
            event.preventDefault();
            insert(choices[active] ?? choices[0]);
          }
          if (event.key === "ArrowDown" || event.key === "ArrowUp") {
            event.preventDefault();
            const next = (active + (event.key === "ArrowDown" ? 1 : -1) + choices.length) % choices.length;
            highlight(next);
            event.currentTarget.parentElement?.querySelectorAll('.nc-options button')[next]?.scrollIntoView({ block: "nearest" });
          }
        }}
        onInput={(e) => {
          const {value:next, selectionStart:cursor} = e.currentTarget;
          const before = selection.current;
          selection.current = undefined;
          // 相邻同名文字不能用最长公共前缀定位。前后缀不得跨过原选区或新光标。
          const prefix = Math.min(before?.start ?? prompt.length, cursor);
          const suffix = Math.min(prompt.length - (before?.end ?? 0), next.length - cursor);
          let start = 0,
            end = 0;
          while (start < prefix && prompt[start] === next[start]) start++;
          while (end < Math.min(suffix,prompt.length - start) && prompt[prompt.length - 1 - end] === next[next.length - 1 - end])
            end++;
          const result = splicePrompt(input, start, prompt.length - end, next.slice(start, next.length - end));
          // 局部删除提及会扩展到整个绑定，光标也要跟随实际修改区间。
          if (result.input.prompt !== next) cursorAfterEdit.current = result.cursor;
          editor.edit((d) => setPrompt(d, node.id, result.input), true);
          highlight(0);
          pick(result.input.prompt[result.cursor - 1] === "@");
        }}
      />
      <div className="nc-row nc-fields">
        <Choice index={index} models={models} change={selectModel}
          placeholder={node.data?.modelId ? "模型不可用" : "选择模型"} />
        {form?.main}
        <Button variant="ghost" aria-label="更多设置" aria-expanded={more} onClick={() => toggle(!more)}>
          <SlidersHorizontal size={16} />
        </Button>
        {task?.cancel && <Button variant="ghost" isDisabled={task.cancelling} onClick={task.cancel}>取消任务</Button>}
        {retry && <Button variant="ghost" onClick={retry}>按原请求重试</Button>}
        {withdraw && !refs.pending && <Button variant="ghost" onClick={withdraw}>撤回未受理请求</Button>}
        <Button variant="ghost" className="nc-primary" isDisabled={locked || !prompt.trim()} onClick={submit}>
          {button}<ArrowUp size={16} />
        </Button>
      </div>
      {form?.required}
      {(problem || task?.message || warning) && <p role="alert">{problem || task?.message || warning}</p>}
      {checked.retry && <Button size="sm" className="justify-self-start" variant="ghost"
        onClick={recheck(checked.retry)}>重新核对输入</Button>}
      {more && <div className="nc-more">
        {form?.fields}
        <details>
          <summary ref={previewTitle} onClick={event => {
            if (!event.currentTarget.closest("details")?.open) checked.refresh?.();
          }}>模型输入预览</summary>
          {writing ? <WritingPreview preview={checked.preview} selected={!!writing.source?.range}
            pending={checked.pending} hint={checked.hint} /> : selected && prompt.trim() ? refs.pending ? <p role="status">正在核对模型输入…</p> :
            !problem && <ModelInputPreview refs={refs} model={selected} /> :
            <p>{prompt || "暂无提示词"}</p>}
          {checked.refresh && !checked.retry && <Button size="sm" variant="ghost" className="mt-2"
            isDisabled={checked.pending} onClick={recheck(checked.refresh)}>重新核对输入</Button>}
        </details>
      </div>}
    </section>
  );
}

function Choice({ models, index, change, placeholder }: {
  models: ({ label: string } | ReturnType<typeof useTextModels>[number])[];
  index: number; change: (index: number) => void; placeholder: string;
}) {
  return <Select aria-label="模型" value={index >= 0 ? String(index) : null} onChange={key => change(Number(key))}
    isDisabled={!models.length} placeholder={placeholder}>
    <Select.Trigger className="max-w-40">
      <Select.Value className="truncate">{() => models[index]?.label ?? placeholder}</Select.Value><Select.Indicator />
    </Select.Trigger>
    <Select.Popover><ListBox>
      {models.map((item, i) => {
        const description = "writingInputs" in item && item.provider + " · " +
          (item.writingInputs.map(input => input === "image" ? "图片" : "视频").join("、") || "仅文字");
        return <ListBox.Item key={i} id={String(i)} textValue={item.label} aria-label={item.label}
          aria-description={description || undefined}>
          {description ? <span className="grid max-w-80 min-w-0 wrap-anywhere whitespace-normal">
            {item.label}<span className="text-xs text-muted">{description}</span>
          </span> : item.label}
        </ListBox.Item>;
      })}
    </ListBox></Select.Popover>
  </Select>;
}
