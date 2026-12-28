import { Button, Checkbox, Label, ListBox, Select } from "@heroui/react";
import { ArrowUp, AtSign, Clock, Eye, Plus, Sparkles, X } from "lucide-react";
import { useMemo, useRef, useState } from "react";
import { useMediaModels, type MediaModel } from "../mediaModels";
import { ModelIcon } from "../modelIcon";
import { nextAssetName } from "./assetActions";
import { isComposedVideo, isPendingUpstream, waitingInputs } from "./connections";
import { useCanvas, useEditor } from "./editor";
import type { CanvasNode } from "./files";
import { useGenerationTask } from "./generationTask";
import { available, connectReference, disconnect, fileInputs, promptOf, setPrompt, splicePrompt } from "./mentions";
import { label } from "./node";
import { useReferenceInput } from "./referenceInput";

const modelKey = (model: MediaModel) => JSON.stringify([model.providerId, model.modelId]);
const asText = (value: unknown) => (typeof value === "string" ? value : "");

function positive(values?: number[]) {
  return Array.isArray(values) ? values.filter(v => Number.isSafeInteger(v) && v > 0) : [];
}

function strings(values?: string[]) {
  return Array.isArray(values) ? values.filter(v => typeof v === "string" && v.trim()) : [];
}

export function InlinePromptComposer({ node }: { node: CanvasNode }) {
  const editor = useEditor();
  const document = useCanvas(state => state.document);
  const saveError = useCanvas(state => state.error);
  const liveNode = document.nodes.find(item => item.id === node.id) ?? node;
  const isGenerationNode = liveNode.type === "videoGenerationNode";
  const composed = isComposedVideo(liveNode);

  const catalog = useMediaModels();
  const models = useMemo(() => catalog.data?.filter(item => item.type === "video") ?? [], [catalog.data]);
  const data = liveNode.data ?? {};
  const key = asText(data.model);
  const model = models.find(item => modelKey(item) === key);

  const formats = Array.isArray(model?.durationResolutionMap) ? model.durationResolutionMap : [];
  const durations = useMemo(
    () => [...new Set(formats.flatMap(item => positive(item?.duration)))].sort((a, b) => a - b),
    [formats],
  );
  const currentDuration = typeof data.duration === "number" ? data.duration : durations[0];
  const resolutions = useMemo(
    () => [...new Set(formats.filter(item => positive(item?.duration).includes(currentDuration ?? -1)).flatMap(item => strings(item.resolution)))],
    [formats, currentDuration],
  );
  const currentResolution = typeof data.resolution === "string" ? data.resolution : resolutions[0];
  const ratios = useMemo(() => strings(model?.supportedRatios), [model]);
  const currentRatio = typeof data.ratio === "string" ? data.ratio : ratios[0];
  const generateAudio = typeof data.generateAudio === "boolean"
    ? data.generateAudio
    : model?.audio === "optional" ? false : model?.audio;

  const speakers = Array.isArray(data.speakers)
    ? data.speakers.filter((item): item is string => typeof item === "string" && item.length > 0)
    : undefined;
  const negativePrompt = typeof data.negativePrompt === "string" ? data.negativePrompt : undefined;
  const seed = typeof data.seed === "number" && Number.isFinite(data.seed) ? data.seed : undefined;
  const steps = typeof data.steps === "number" && Number.isFinite(data.steps) ? data.steps : undefined;
  const other = data.other && typeof data.other === "object" && !Array.isArray(data.other) ? data.other : undefined;
  const workflowParameters = data.workflowParameters && typeof data.workflowParameters === "object" && !Array.isArray(data.workflowParameters)
    ? data.workflowParameters
    : undefined;

  const parameters = useMemo(() => ({
    ...(currentDuration !== undefined ? { duration: currentDuration } : {}),
    ...(currentResolution !== undefined ? { resolution: currentResolution } : {}),
    ...(currentRatio !== undefined ? { ratio: currentRatio } : {}),
    ...(generateAudio !== undefined ? { generateAudio } : {}),
    ...(speakers?.length ? { speakers } : {}),
    ...(negativePrompt !== undefined ? { negativePrompt } : {}),
    ...(seed !== undefined ? { seed } : {}),
    ...(steps !== undefined ? { steps } : {}),
    ...(other !== undefined ? { other } : {}),
    ...(workflowParameters !== undefined ? { workflowParameters } : {}),
  }), [currentDuration, currentResolution, currentRatio, generateAudio, speakers, negativePrompt, seed, steps, other, workflowParameters]);

  // 仅对 videoGenerationNode 启用任务轮询与模型输入预览；videoNode 保持零自动提交、不改动原输出。
  const job = useGenerationTask(liveNode, "video");
  const refs = useReferenceInput(liveNode, isGenerationNode ? model : undefined, parameters);
  const [frameReview, setFrameReview] = useState<{ preview: typeof refs; accepted: boolean }>();
  const framesAccepted = frameReview?.preview === refs ? frameReview.accepted : undefined;
  const waiting = useMemo(
    () => (isGenerationNode ? waitingInputs(document, liveNode.id) : { waiting: false, missing: [], reason: "" }),
    [document, isGenerationNode, liveNode.id],
  );

  const input = promptOf(liveNode);
  const prompt = input.prompt;
  const boundFiles = isGenerationNode ? fileInputs(liveNode) : [];
  const [showRefPicker, setShowRefPicker] = useState(false);
  const [showPreview, setShowPreview] = useState(false);
  const [mentionSearch, setMentionSearch] = useState<{ start: number; end: number }>();
  const [notice, setNotice] = useState("");
  const textareaRef = useRef<HTMLTextAreaElement>(null);

  const refCandidates = useMemo(() => {
    if (!isGenerationNode) return [];
    return document.nodes.filter(candidate => available(candidate, liveNode));
  }, [document.nodes, isGenerationNode, liveNode]);

  const mentionTerm = mentionSearch ? prompt.slice(mentionSearch.start + 1, mentionSearch.end).toLowerCase() : "";
  const mentionOptions = mentionSearch
    ? refCandidates.filter(candidate => label(candidate).toLowerCase().includes(mentionTerm))
    : [];

  const boundRefs = useMemo(() => {
    if (!isGenerationNode) return [];
    const seen = new Set<string>();
    const items: Array<{ source: CanvasNode; role: string; edgeId?: string; pending: boolean }> = [];
    for (const file of boundFiles) {
      const source = document.nodes.find(n => n.id === file.sourceId);
      if (!source || seen.has(source.id)) continue;
      seen.add(source.id);
      const edge = document.edges.find(e => e.source === source.id && e.target === liveNode.id);
      items.push({ source, role: file.role, edgeId: edge?.id, pending: isPendingUpstream(source) });
    }
    for (const mention of input.mentions) {
      const source = document.nodes.find(n => n.id === mention.sourceId);
      if (!source || seen.has(source.id)) continue;
      seen.add(source.id);
      const edge = document.edges.find(e => e.source === source.id && e.target === liveNode.id);
      items.push({ source, role: "提及", edgeId: edge?.id, pending: isPendingUpstream(source) });
    }
    return items;
  }, [boundFiles, document.edges, document.nodes, input.mentions, isGenerationNode, liveNode.id]);

  function patchData(changes: Record<string, unknown>) {
    editor.edit(current => ({
      ...current,
      nodes: current.nodes.map(item => item.id === liveNode.id
        ? { ...item, data: { ...item.data, ...changes } }
        : item),
    }));
  }

  function updatePromptText(value: string, cursorAfter: number, inputType?: string) {
    setNotice("");
    if (!isGenerationNode) {
      // videoNode 不写入 mentions/fileInputs（符合服务端 CanvasMentions 约束），也不触碰 outputs。
      patchData({ prompt: value });
      return;
    }
    let prefix = 0;
    const maxPrefix = Math.min(prompt.length, value.length, cursorAfter);
    while (prefix < maxPrefix && prompt[prefix] === value[prefix]) prefix++;
    let oldEnd = prompt.length;
    let newEnd = value.length;
    while (oldEnd > prefix && newEnd > cursorAfter && prompt[oldEnd - 1] === value[newEnd - 1]) {
      oldEnd--;
      newEnd--;
    }
    const inserted = value.slice(prefix, newEnd);
    const next = splicePrompt(input, prefix, oldEnd, inserted);
    if (inputType === "insertText" && inserted === "@") {
      setMentionSearch({ start: next.cursor - 1, end: next.cursor });
    } else if (mentionSearch && prefix > mentionSearch.start && oldEnd <= mentionSearch.end && !inserted.includes("\n")) {
      setMentionSearch({ start: mentionSearch.start, end: next.cursor });
    } else {
      setMentionSearch(undefined);
    }
    editor.edit(current => setPrompt(current, liveNode.id, next.input), true);
  }

  function insertMention(source: CanvasNode) {
    if (!isGenerationNode) return;
    if (mentionSearch) {
      const next = splicePrompt(input, mentionSearch.start, mentionSearch.end, "@" + label(source), source.id);
      editor.edit(current => setPrompt(current, liveNode.id, next.input), true);
      setMentionSearch(undefined);
    } else {
      editor.edit(current => connectReference(current, source.id, liveNode.id), true);
    }
    setShowRefPicker(false);
    textareaRef.current?.focus();
  }

  function stopEvent(event: React.SyntheticEvent) {
    event.stopPropagation();
  }

  const invalidReason = useMemo(() => {
    if (catalog.isPending) return "正在读取视频模型…";
    if (catalog.isError) return "视频模型读取失败";
    if (!model) return models.length ? "请选择视频模型" : "请先在设置中配置可用的视频模型";
    if (waiting.waiting) return waiting.reason;
    if (!prompt.trim() || prompt.length > 100000) return "请填写视频提示词";
    if (isGenerationNode && refs.problem) return refs.problem;
    if (isGenerationNode && refs.frames.length && !framesAccepted) {
      return "请先确认使用关键帧，或切换到支持视频参考的模型";
    }
    if (isGenerationNode && model.protocol !== "comfyui" && refs.fields.mode === "text" && !model.mode.includes("text")) {
      return "此模型需要提供参考，请添加参考或切换模型";
    }
    return "";
  }, [catalog.isError, catalog.isPending, framesAccepted, isGenerationNode, model, models.length, prompt, refs.fields.mode, refs.frames.length, refs.problem, waiting.reason, waiting.waiting]);

  async function handleSubmit() {
    if (invalidReason || !model || saveError) return;
    if (isGenerationNode) {
      if (job.busy) return;
      await job.submit({
        providerId: model.providerId,
        modelId: model.modelId,
        ...refs.fields,
        ...(refs.frames.length && framesAccepted
          ? { confirmedFrames: refs.frames.map(({ sourceId, sha256 }) => ({ sourceId, sha256 })) }
          : {}),
        ...parameters,
      });
      return;
    }
    // 普通/合成视频节点：创建独立的下游视频生成草稿节点，绝不改写原成片与历史。
    const newId = crypto.randomUUID();
    editor.edit(current => {
      const targetName = nextAssetName(current.nodes, `${label(liveNode)} · 续作`);
      const nextNode: CanvasNode = {
        id: newId,
        type: "videoGenerationNode",
        position: { x: liveNode.position.x + 360, y: liveNode.position.y },
        data: {
          label: targetName,
          model: modelKey(model),
          modelLabel: model.workflowScope === "personal" ? model.modelId : model.label,
          prompt,
          mentions: [],
          fileInputs: [],
          ...parameters,
        },
      };
      return { ...current, nodes: [...current.nodes, nextNode] };
    }, true);
    setNotice("已在右侧创建新的视频生成节点，原成片与历史保持不变");
  }

  return (
    <section
      aria-label={`${label(liveNode)} 视频提示词面板`}
      className="nodrag nopan nowheel grid w-[min(520px,calc(100vw-80px))] gap-2.5 rounded-2xl border border-border bg-surface p-3.5 text-sm shadow-xl"
      onPointerDown={stopEvent}
      onMouseDown={stopEvent}
      onClick={stopEvent}
      onDoubleClick={stopEvent}
      onWheel={stopEvent}
      onKeyDown={event => {
        event.stopPropagation();
        if (event.key === "Escape") {
          setMentionSearch(undefined);
          setShowRefPicker(false);
        }
        if ((event.ctrlKey || event.metaKey) && event.key === "Enter" && !invalidReason) {
          event.preventDefault();
          void handleSubmit();
        }
      }}
    >
      <div className="flex items-center justify-between gap-2">
        <div className="flex min-w-0 flex-wrap items-center gap-1.5">
          {isGenerationNode && (
            <div className="relative">
              <Button
                size="sm"
                variant="secondary"
                isIconOnly
                aria-label="添加画布参考"
                onPress={() => setShowRefPicker(open => !open)}
              >
                <Plus size={15} />
              </Button>
              {showRefPicker && (
                <div className="absolute bottom-full left-0 z-20 mb-2 grid max-h-48 w-56 gap-1 overflow-auto rounded-xl border border-border bg-surface p-1.5 shadow-lg">
                  <span className="px-2 py-1 text-xs text-muted">选择当前画布节点</span>
                  {refCandidates.length > 0 ? refCandidates.map(candidate => (
                    <Button
                      key={candidate.id}
                      size="sm"
                      variant="ghost"
                      className="justify-between"
                      aria-label={`引用 ${label(candidate)}`}
                      onPress={() => insertMention(candidate)}
                    >
                      <span className="truncate">{label(candidate)}</span>
                      {isPendingUpstream(candidate) && <span className="text-[11px] text-muted">等待输入</span>}
                    </Button>
                  )) : <span className="px-2 py-1.5 text-xs text-muted">暂无可接入的画布参考</span>}
                </div>
              )}
            </div>
          )}

          {boundRefs.map(ref => (
            <span
              key={ref.source.id}
              className="inline-flex max-w-44 items-center gap-1 rounded-lg border border-border bg-background px-2 py-1 text-xs"
            >
              <span className="truncate">{ref.role} · {label(ref.source)}</span>
              {ref.pending && <span className="shrink-0 text-[10px] text-warning">等待输入</span>}
              {ref.edgeId && (
                <Button
                  size="sm"
                  variant="ghost"
                  isIconOnly
                  className="size-4 min-w-0 p-0"
                  aria-label={`移除参考 ${label(ref.source)}`}
                  onPress={() => editor.edit(current => disconnect(current, ref.edgeId!), true)}
                >
                  <X size={11} />
                </Button>
              )}
            </span>
          ))}

          {composed && (
            <span
              aria-label="来源：合成"
              className="inline-flex items-center gap-1 rounded-md border border-border bg-default px-2 py-0.5 text-xs font-medium text-foreground"
            >
              <Sparkles size={12} />合成
            </span>
          )}

          {waiting.waiting && (
            <span className="inline-flex items-center gap-1 rounded-md border border-dashed border-border bg-background px-2 py-0.5 text-xs text-muted">
              <Clock size={12} />等待输入
            </span>
          )}
        </div>

        <Button
          size="sm"
          variant={showPreview ? "primary" : "ghost"}
          isIconOnly
          aria-label="切换模型输入预览"
          aria-expanded={showPreview}
          onPress={() => setShowPreview(open => !open)}
        >
          <Eye size={15} />
        </Button>
      </div>

      <div className="relative">
        <textarea
          ref={textareaRef}
          aria-label="视频提示词"
          rows={3}
          value={prompt}
          placeholder={composed ? "输入新的提示词继续创作（不回填上游提示词，也不会改写原成片或历史）…" : "输入视频提示词，或输入 @ 引用画布节点…"}
          className="w-full resize-none rounded-xl border border-border bg-background px-3 py-2 text-sm leading-6 text-foreground outline-none focus:border-foreground"
          onChange={event => {
            const native = event.nativeEvent as InputEvent;
            updatePromptText(event.target.value, event.target.selectionEnd ?? event.target.value.length, native.inputType);
          }}
        />

        {mentionSearch && (
          <div className="absolute bottom-full left-0 z-20 mb-2 grid max-h-44 w-60 gap-1 overflow-auto rounded-xl border border-border bg-surface p-1.5 shadow-lg">
            <span className="px-2 py-1 text-xs text-muted">引用画布节点</span>
            {mentionOptions.length > 0 ? mentionOptions.map(candidate => (
              <Button
                key={candidate.id}
                size="sm"
                variant="ghost"
                className="justify-between"
                aria-label={`行内提及 ${label(candidate)}`}
                onPress={() => insertMention(candidate)}
              >
                <span className="truncate">{label(candidate)}</span>
                {isPendingUpstream(candidate) && <span className="text-[11px] text-muted">等待输入</span>}
              </Button>
            )) : <span className="px-2 py-1.5 text-xs text-muted">没有匹配的画布节点</span>}
          </div>
        )}
      </div>

      {waiting.waiting && (
        <p role="alert" className="rounded-xl border border-dashed border-border bg-background px-3 py-2 text-xs text-muted">
          {waiting.reason}
        </p>
      )}

      {notice && (
        <p role="status" className="rounded-xl bg-background px-3 py-2 text-xs text-foreground">
          {notice}
        </p>
      )}

      {isGenerationNode && refs.frames.length > 0 && (
        <section aria-label="关键帧确认" className="grid gap-2 rounded-xl border border-border bg-background px-3 py-2 text-xs">
          <p className="text-muted">此模型仅接收图片。关键帧仅用于本次生成，保留主体原片，不新增素材。</p>
          {framesAccepted !== false && (
            <div className="flex flex-wrap gap-2">
              {refs.frames.map(frame => {
                const refInfo = refs.images.find(item => item.sourceId === frame.sourceId);
                const title = refInfo ? `${refInfo.name} · ${refInfo.role}` : frame.sourceId;
                return (
                  <figure key={frame.sourceId} className="grid gap-1">
                    <img
                      alt={title}
                      src={`data:image/jpeg;base64,${frame.jpeg}`}
                      className="max-h-24 rounded-lg object-contain"
                    />
                    <figcaption className="text-[11px] text-muted">{title}</figcaption>
                  </figure>
                );
              })}
            </div>
          )}
          <div className="flex items-center gap-2">
            {framesAccepted === false ? (
              <Button size="sm" variant="secondary" onPress={() => setFrameReview(undefined)}>重新查看关键帧</Button>
            ) : (
              <>
                {framesAccepted ? (
                  <span className="text-foreground">已确认关键帧</span>
                ) : (
                  <Button size="sm" onPress={() => setFrameReview({ preview: refs, accepted: true })}>确认使用关键帧</Button>
                )}
                <Button size="sm" variant="secondary" onPress={() => setFrameReview({ preview: refs, accepted: false })}>放弃提帧</Button>
              </>
            )}
          </div>
        </section>
      )}

      {showPreview && (
        <div aria-label="行内模型输入预览" className="grid gap-1 rounded-xl bg-background px-3 py-2 text-xs text-muted">
          <strong className="text-foreground">模型输入预览</strong>
          <p className="whitespace-pre-wrap break-all text-foreground">
            {isGenerationNode ? (refs.problem || refs.text || prompt || "（暂无提示词）") : (prompt || "（暂无新提示词）")}
          </p>
        </div>
      )}

      <div className="flex flex-wrap items-center justify-between gap-2 pt-0.5">
        <div className="flex min-w-0 flex-1 flex-wrap items-center gap-2">
          <Select
            aria-label="选择视频模型"
            className="w-40"
            value={key || "empty"}
            isDisabled={catalog.isPending}
            onChange={value => {
              const choice = models.find(item => modelKey(item) === value);
              if (!choice) return;
              const nextFormats = Array.isArray(choice.durationResolutionMap) ? choice.durationResolutionMap : [];
              const nextDurations = [...new Set(nextFormats.flatMap(f => positive(f?.duration)))].sort((a, b) => a - b);
              const nextDuration = typeof data.duration === "number" && nextDurations.includes(data.duration)
                ? data.duration : nextDurations[0];
              const nextResolutions = [...new Set(nextFormats
                .filter(f => positive(f?.duration).includes(nextDuration ?? -1))
                .flatMap(f => strings(f.resolution)))];
              const nextRatios = strings(choice.supportedRatios);
              patchData({
                model: modelKey(choice),
                modelLabel: choice.workflowScope === "personal" ? choice.modelId : choice.label,
                ...(nextDuration !== undefined ? { duration: nextDuration } : {}),
                ...(nextResolutions[0] !== undefined ? { resolution: nextResolutions[0] } : {}),
                ...(nextRatios[0] !== undefined ? { ratio: nextRatios[0] } : {}),
              });
            }}
          >
            <Select.Trigger className="h-8 text-xs">
              <Select.Value className="flex min-w-0 items-center gap-1.5 truncate" />
              <Select.Indicator />
            </Select.Trigger>
            <Select.Popover>
              <ListBox>
                <ListBox.Item id="empty" textValue="选择视频模型" isDisabled>选择视频模型</ListBox.Item>
                {models.map(item => (
                  <ListBox.Item key={modelKey(item)} id={modelKey(item)} textValue={`${item.label} · ${item.providerLabel}`}>
                    <ModelIcon id={item.modelId} />
                    <span className="truncate">{item.label} · {item.providerLabel}</span>
                  </ListBox.Item>
                ))}
              </ListBox>
            </Select.Popover>
          </Select>

          {ratios.length > 0 && (
            <Select
              aria-label="视频画面比例"
              className="w-24"
              value={currentRatio ? `ratio:${currentRatio}` : "empty"}
              onChange={value => {
                const chosen = ratios.find(r => `ratio:${r}` === value);
                if (chosen) patchData({ ratio: chosen });
              }}
            >
              <Select.Trigger className="h-8 text-xs"><Select.Value /><Select.Indicator /></Select.Trigger>
              <Select.Popover>
                <ListBox>
                  {ratios.map(r => <ListBox.Item key={r} id={`ratio:${r}`} textValue={r}>{r}</ListBox.Item>)}
                </ListBox>
              </Select.Popover>
            </Select>
          )}

          {resolutions.length > 0 && (
            <Select
              aria-label="视频分辨率"
              className="w-24"
              value={currentResolution ? `res:${currentResolution}` : "empty"}
              onChange={value => {
                const chosen = resolutions.find(r => `res:${r}` === value);
                if (chosen) patchData({ resolution: chosen });
              }}
            >
              <Select.Trigger className="h-8 text-xs"><Select.Value /><Select.Indicator /></Select.Trigger>
              <Select.Popover>
                <ListBox>
                  {resolutions.map(r => <ListBox.Item key={r} id={`res:${r}`} textValue={r}>{r}</ListBox.Item>)}
                </ListBox>
              </Select.Popover>
            </Select>
          )}

          {durations.length > 0 && (
            <Select
              aria-label="视频时长"
              className="w-24"
              value={currentDuration !== undefined ? `dur:${currentDuration}` : "empty"}
              onChange={value => {
                const chosen = durations.find(d => `dur:${d}` === value);
                if (chosen === undefined) return;
                const availRes = [...new Set(formats
                  .filter(f => positive(f?.duration).includes(chosen))
                  .flatMap(f => strings(f.resolution)))];
                patchData({
                  duration: chosen,
                  ...(availRes.length ? { resolution: availRes.includes(currentResolution ?? "") ? currentResolution : availRes[0] } : {}),
                });
              }}
            >
              <Select.Trigger className="h-8 text-xs"><Select.Value /><Select.Indicator /></Select.Trigger>
              <Select.Popover>
                <ListBox>
                  {durations.map(d => <ListBox.Item key={d} id={`dur:${d}`} textValue={`${d} 秒`}>{d} 秒</ListBox.Item>)}
                </ListBox>
              </Select.Popover>
            </Select>
          )}

          {model && model.audio !== undefined && (
            <Checkbox
              isSelected={!!generateAudio}
              isDisabled={model.audio !== "optional"}
              onChange={value => patchData({ generateAudio: value })}
            >
              <Checkbox.Content>
                <Checkbox.Control><Checkbox.Indicator /></Checkbox.Control>
                <Label className="text-xs">音轨</Label>
              </Checkbox.Content>
            </Checkbox>
          )}

          {isGenerationNode && (
            <Button
              size="sm"
              variant="ghost"
              isIconOnly
              aria-label="插入画布引用"
              onPress={() => setShowRefPicker(open => !open)}
            >
              <AtSign size={14} />
            </Button>
          )}
        </div>

        <Button
          size="sm"
          variant="primary"
          isIconOnly
          className="rounded-full"
          aria-label="提交视频生成"
          isDisabled={!!invalidReason || !!saveError || (isGenerationNode && job.busy)}
          onPress={() => void handleSubmit()}
        >
          <ArrowUp size={16} />
        </Button>
      </div>
    </section>
  );
}
