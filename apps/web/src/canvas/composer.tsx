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
import { useNodeUrl } from "./nodeMedia";

function ReferencePhoto({ node }: { node: CanvasNode }) {
  const url = useNodeUrl(getNodeOutputMedia(node));
  return url ? <img alt="" src={url} /> : null;
}

function nameOf(node: CanvasNode) {
  return nodeLabels[node.type as keyof typeof nodeLabels];
}

export function Composer({ node: rendered, onSubmit }: { node: CanvasNode; onSubmit?: () => void }) {
  const editor = useEditor();
  const doc = useCanvas(s => s.document);
  // React Flow 的卡片属性会晚于本次输入更新。受控文本框必须直接采用当前画布值。
  const node = doc.nodes.find(n => n.id === rendered.id) ?? rendered;
  const [open, pick] = useState(false);
  const [more, toggle] = useState(false);
  const [active, highlight] = useState(0);
  const ref = useRef<HTMLTextAreaElement>(null);
  const k = kind(node)!.output;
  const input = promptOf(node);
  const prompt = input.prompt;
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
  const text = useTextModels();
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
    const { providerId, modelId } = models[i];
    patch({ providerId, modelId, parameters: {} });
  }
  const common = [];
  if (model && "type" in model) {
    const fields: [string, string, (number | string)[] | undefined][] = model.type === "image"
      ? [["ratio", "比例", model.imageRatios], ["size", "分辨率", model.imageSizes]]
      : model.type === "video"
        ? [["ratio", "比例", model.supportedRatios], ["duration", "时长", model.durationResolutionMap?.flatMap(d => d.duration)]]
        : [["voice", "音色", model.voices?.map(v => v.voice)]];
    for (const [key, name, options] of fields) {
      if (!options?.length) continue;
      const values = Array.from(new Set(options));
      common.push(<Choice key={key} name={name} index={values.indexOf((parameters[key] ?? values[0]) as string | number)}
        options={values.map(v => String(key === "duration" ? v + " 秒" :
          key === "voice" ? model.voices?.find(voice => voice.voice === v)?.title || v : v))}
        change={i => patch({ parameters: { ...parameters, [key]: values[i] } })} />);
    }
  }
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
  const locked = !onSubmit || !model || sources.some(n => !hasNodeOutput(n)) || !!node.data?.generation;
  const button = k === "text" ? "写作" : hasNodeOutput(node) ? "重新生成" : "生成";
  return (
    <section
      className="ws-prompt nc nc-composer nodrag nopan nowheel"
      aria-label={label(node) + " " + nameOf(node) + "提示词面板"}
      onKeyDown={(e) => {
        e.stopPropagation();
        if (e.key === "Escape") {
          if (open) pick(false);
          else if (more) toggle(false);
          else {
            editor.store.getState().view?.select([]);
            document.querySelector<HTMLElement>(".canvasStage")?.focus({ preventScroll: true });
          }
        }
        if (e.key === "Enter" && (e.ctrlKey || e.metaKey) && !locked && prompt.trim() && !e.nativeEvent.isComposing) onSubmit();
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
        onChange={(e) => {
          const next = e.target.value;
          let start = 0,
            end = 0;
          while (start < Math.min(prompt.length, next.length) && prompt[start] === next[start]) start++;
          while (end < Math.min(prompt.length, next.length) - start && prompt[prompt.length - 1 - end] === next[next.length - 1 - end])
            end++;
          const result = splicePrompt(input, start, prompt.length - end, next.slice(start, next.length - end));
          // 局部删除提及会扩展到整个绑定，光标也要跟随实际修改区间。
          if (result.input.prompt !== next) cursorAfterEdit.current = result.cursor;
          editor.edit((d) => setPrompt(d, node.id, result.input), true);
          highlight(0);
          pick(next[e.target.selectionStart - 1] === "@");
        }}
      />
      <div className="nc-row nc-fields">
        <Choice name="模型" index={index} options={models.map(item => item.label)} change={selectModel}
          placeholder={node.data?.modelId ? "模型不可用" : "选择模型"} />
        {common}
        <Button variant="ghost" aria-label="更多设置" aria-expanded={more} onClick={() => toggle(!more)}>
          <SlidersHorizontal size={16} />
        </Button>
        <Button variant="ghost" className="nc-primary" isDisabled={locked || !prompt.trim()} onClick={onSubmit}>
          {button}<ArrowUp size={16} />
        </Button>
      </div>
      {more && <div className="nc-more">
        <details>
          <summary>模型输入预览</summary>
          <p>{prompt || "暂无提示词"}</p>
          {sources.map(n => <p key={n.id}>{nameOf(n)} · {label(n)}</p>)}
        </details>
      </div>}
    </section>
  );
}

function Choice({ name, options, index, change, placeholder }: {
  name: string; options: string[]; index: number; change: (index: number) => void; placeholder?: string;
}) {
  return <Select aria-label={name} value={index >= 0 ? String(index) : null} onChange={key => change(Number(key))}
    isDisabled={!options.length} placeholder={placeholder || "不可用"}>
    <Select.Trigger className="max-w-40">
      <Select.Value className="truncate" /><Select.Indicator />
    </Select.Trigger>
    <Select.Popover><ListBox>
      {options.map((item,i) => <ListBox.Item key={i} id={String(i)} textValue={item}>{item}</ListBox.Item>)}
    </ListBox></Select.Popover>
  </Select>;
}
