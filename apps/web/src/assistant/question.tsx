import { mediaNames as category } from "@/components/assetLibrary/assetFormat";
import { Button, Checkbox, Input, Label, ListBox, Radio, RadioGroup, Select, Switch, TextArea } from "@heroui/react";
import { Controller, useForm } from "react-hook-form";
import { useState } from "react";
import { z } from "zod";
import { useStore } from "zustand";
import type { AgentGeneration, AgentQuestionField, AgentToolCall } from "@/lib/agentTypes";
import type { Assistant } from "./runtime";

type Value = string | number | boolean | string[] | null;
type Prompt = NonNullable<AgentToolCall["question"]>;

function QuestionField({ spec, value, change }: { spec: AgentQuestionField; value: Value; change: (value: Value) => void }) {
  const { type, title, options = [], placeholder } = spec;
  if (type === "switch") return <Switch isSelected={!!value} onChange={change}>
    <Switch.Content><Switch.Control><Switch.Thumb /></Switch.Control><Label>{title}</Label></Switch.Content>
  </Switch>;
  if (type === "select") return <Select fullWidth value={String(value || "") || null} onChange={key => change(String(key ?? ""))}>
    <Label>{title}</Label><Select.Trigger><Select.Value /><Select.Indicator /></Select.Trigger>
    <Select.Popover><ListBox>{options.map(item => <ListBox.Item key={item} id={item} textValue={item}>{item}</ListBox.Item>)}</ListBox></Select.Popover>
  </Select>;
  if (type === "radio") return <RadioGroup value={String(value ?? "")} onChange={change}>
    <Label>{title}</Label>
    {options.map(item => <Radio key={item} value={item}>
      <Radio.Content><Radio.Control><Radio.Indicator /></Radio.Control><Label>{item}</Label></Radio.Content>
    </Radio>)}
  </RadioGroup>;
  if (type === "checkbox") {
    const selected = Array.isArray(value) ? value : [];
    return <fieldset><legend>{title}</legend>{options.map(item =>
      <Checkbox key={item} isSelected={selected.includes(item)}
        onChange={checked => change(checked ? [...selected, item] : selected.filter(key => key !== item))}>
        <Checkbox.Content><Checkbox.Control><Checkbox.Indicator /></Checkbox.Control><Label>{item}</Label></Checkbox.Content>
      </Checkbox>)}</fieldset>;
  }
  return <label>{title}
    {type === "textarea"
      ? <TextArea fullWidth value={String(value ?? "")} placeholder={placeholder} maxLength={8000} onChange={event => change(event.target.value)} />
      : <Input fullWidth value={String(value ?? "")} type={type === "inputNumber" ? "number" : "text"} placeholder={placeholder}
          maxLength={8000} onChange={event => change(event.target.value)} />}
  </label>;
}

function validate(spec: AgentQuestionField, value: Value) {
  const empty = value === null || (typeof value === "string" && !value.trim()) || (Array.isArray(value) && !value.length);
  if (empty) return !spec.required || "请填写" + spec.title;
  if (spec.type === "inputNumber") return z.coerce.number().finite().safeParse(value).success || "请输入有效数字";
  return typeof value !== "string" || z.string().trim().max(8000).safeParse(value).success || "回答不能超过 8000 字";
}

const fields: Record<string, string> = {
  ratio: "画面比例", size: "分辨率", duration: "时长（秒）", resolution: "分辨率", generateAudio: "音轨",
  sampleRate: "采样率", mode: "模式", voice: "音色", speed: "语速", language: "语种", other: "自定义参数",
  pitch: "音调", volume: "音量", format: "格式", negativePrompt: "反向提示词",
  speakers: "发声角色", mentions: "画布参考", images: "参考图", videos: "参考视频", audios: "参考音频", firstFrame: "首帧", lastFrame: "尾帧",
};

function parameterValue(shot: AgentGeneration, key: string, value: unknown) {
  if (key === "speakers" && Array.isArray(value) && Array.isArray(shot.parameters.mentions)) {
    const mentions = shot.parameters.mentions;
    return value.map(id => mentions.find(item => item.sourceId === id)).filter(Boolean)
      .map(item => shot.prompt.slice(item.start, item.end)).join("、");
  }
  if (key === "mentions" && Array.isArray(value)) {
    return value.map(ref => shot.prompt.slice(ref.start, ref.end)).join("、");
  }
  if (typeof value === "boolean") return value ? "开" : "关";
  return typeof value === "object" ? JSON.stringify(value) : String(value);
}

type QuestionProps = {
  assistant: Assistant;
  prompt: Prompt;
  sessionFile?: string;
  subAgentName?: string;
};

function GenerationQuestion({ assistant, prompt, sessionFile, subAgentName }: QuestionProps) {
  const { callId } = prompt;
  const shots = prompt.generation ?? [];
  const hasFrames = shots.some(shot => shot.frames?.length);
  const approval = hasFrames ? "确认使用关键帧并生成" : "开始全部生成";
  const groups = new Map<string, number>();
  for (const shot of shots) {
    const label = category[shot.mediaType] + " · " + shot.modelLabel;
    groups.set(label, (groups.get(label) ?? 0) + shot.count);
  }
  const chained = shots.filter(shot => shot.dependsOn?.length).length;
  const allowSkip = !!prompt.options?.includes("跳过");
  const sent = useStore(assistant.store, state => state.answers[callId]);
  const expired = !!sent?.error && /不存在|已结束|已更改|重新确认/.test(sent.error);
  return <section aria-label="生成确认" className="grid gap-3 rounded-xl border border-border bg-surface p-3 text-sm">
    <div className="flex flex-wrap items-center gap-2">
      <strong>生成计划</strong>
      <span className="rounded-md bg-default px-1.5 py-0.5 text-xs text-muted">共 {shots.length} 项</span>
      {subAgentName && <span className="rounded-md border border-border px-1.5 py-0.5 text-xs text-muted">子助手 · {subAgentName}</span>}
      <span className="ml-auto rounded-md bg-default px-1.5 py-0.5 text-xs text-muted">{sent?.result ? "已处理" : "待确认"}</span>
    </div>
    <div className="grid gap-1 text-xs">
      {Array.from(groups, ([label, count]) => <div key={label} className="flex justify-between gap-2">
        <span className="min-w-0 break-all">{label}</span><strong className="shrink-0 tabular-nums">{count} 项</strong>
      </div>)}
      {chained > 0 && <p className="text-muted">{chained} 项将在对应上游成功后自动生成</p>}
    </div>
    <details open={shots.length === 1} className="min-w-0">
      <summary className="cursor-pointer text-xs text-muted">查看提示词、参考和参数</summary>
      <div className="mt-2 grid max-h-[32vh] gap-2.5 overflow-y-auto break-all">
      {shots.map(shot => <div key={shot.nodeId} className="grid gap-1.5 rounded-lg border border-border bg-background p-3">
        {shot.name && <strong>{shot.name}</strong>}
        {shot.dependsOn?.map(id => <p className="text-xs text-muted" key={id}>
          等待「{shots.find(item => item.nodeId === id)?.name ?? id}」生成
        </p>)}
        <div className="flex items-center justify-between gap-2">
          <b>{category[shot.mediaType]} · 请求 {shot.count} {shot.mediaType === "image" ? "张" : "段"}</b>
          <span className="rounded-md bg-default px-1.5 py-0.5 text-xs text-muted">{category[shot.mediaType]}</span>
        </div>
        <p className="text-xs text-muted">{shot.modelLabel} · {shot.providerId} / {shot.modelId}</p>
        {Object.entries(shot.parameters).length ? <div className="grid gap-0.5 text-xs">
          {Object.entries(shot.parameters).map(([key, value]) =>
            <p key={key}>{fields[key] ?? key}　{parameterValue(shot, key, value)}</p>)}
        </div> : <p className="text-xs text-muted">模型默认参数</p>}
        {!!shot.references?.length && <div className="flex flex-wrap gap-1.5">
          {shot.references.map((ref, index) =>
            <span key={index} className="rounded-md bg-default px-1.5 py-0.5 text-xs text-muted">{ref}</span>)}
        </div>}
        {shot.frames?.map(frame => <figure key={frame.sourceId} className="grid gap-1 rounded-md border border-border p-2">
          <img alt={frame.name + " · 视频关键帧"} className="max-h-36 w-full object-contain"
            src={"data:image/jpeg;base64," + frame.jpeg} />
          <figcaption className="text-xs text-muted">{frame.name} · 当前模型仅接受图片参考，将提取此关键帧作为图片参考提交，保留原视频</figcaption>
        </figure>)}
        <details open><summary className="cursor-pointer text-xs text-muted">提示词原文</summary>
          <p aria-label="提示词原文" className="mt-1 whitespace-pre-wrap text-xs">{shot.prompt}</p>
        </details>
      </div>)}
      </div>
    </details>
    {prompt.question && <p className="text-xs text-muted">{prompt.question}</p>}
    {sent?.error && <p role="alert" className="text-xs text-danger">
      {sent.error}{expired ? " 确认已失效或输入已变化，请等待助手重新发起确认。" : ""}
    </p>}
    {sent?.result ? <p role="status" className="text-xs text-muted">{sent.result}</p> : <div className="flex flex-wrap gap-1.5">
      <Button size="sm" isDisabled={sent?.busy} onPress={() => void assistant.decide(callId, "approve", sessionFile)}>{approval}</Button>
      <Button size="sm" variant="secondary" isDisabled={sent?.busy} onPress={() => void assistant.decide(callId, "reject", sessionFile)}>仅保留编排</Button>
      {allowSkip && <Button size="sm" variant="ghost" isDisabled={sent?.busy} onPress={() => void assistant.decide(callId, "skip", sessionFile)}>跳过</Button>}
      <Button size="sm" variant="ghost" isDisabled={sent?.busy} onPress={() => void assistant.decide(callId, "cancel", sessionFile)}>取消</Button>
    </div>}
  </section>;
}

export function Question(props: QuestionProps) {
  return props.prompt.generation?.length ? <GenerationQuestion {...props} /> : <FormQuestion {...props} />;
}

function FormQuestion({ assistant, prompt, subAgentName }: QuestionProps) {
  const { callId, title, question, fields, options } = prompt;
  const [error, setError] = useState("");
  const sent = useStore(assistant.store, state => state.answers[callId]);
  const { control, handleSubmit, register, setValue } = useForm<{ values: Value[]; answer: string }>({
    defaultValues: { answer: "", values: fields?.map(spec => spec.type === "switch" ? false : spec.type === "checkbox" ? [] : "") },
  });
  const submit = handleSubmit(data => {
    if (!fields?.length) {
      if (!data.answer.trim()) return setError("请选择选项或填写回答");
      return assistant.answer(callId, { answer: data.answer.trim() });
    }
    // 通过索引注册动态表单，避免将工具提供的字段名解释成路径。
    const values = Object.fromEntries(fields.map(({ field, type }, i) => {
      const raw = data.values[i];
      return [field, type === "inputNumber" ? (raw === "" ? null : Number(raw)) : raw];
    }));
    return assistant.answer(callId, { values });
  }, errors => setError(errors.values?.find?.(item => item?.message)?.message || "请按要求填写表单"));
  return <form onSubmit={submit} noValidate className="grid gap-3 rounded-xl border border-border bg-surface p-3">
    <div className="flex flex-wrap items-center gap-2">
      <strong>{title || "请确认"}</strong>
      {subAgentName && <span className="rounded-md border border-border px-1.5 py-0.5 text-xs text-muted">子助手 · {subAgentName}</span>}
    </div>
    <p className="whitespace-pre-wrap">{question}</p>
    {sent?.result ? <p>{sent.result}</p> : <>
      {fields?.length ? fields.map((spec, i) => <Controller key={spec.field} control={control} name={`values.${i}`}
        rules={{ validate: value => validate(spec, value) }}
        render={({ field }) => <QuestionField spec={spec} value={field.value} change={field.onChange} />} />)
        : <>
          {options?.map(item => <Button key={item} size="sm" variant="secondary" className="h-auto whitespace-normal py-2"
            onPress={() => setValue("answer", item)}>{item}</Button>)}
          <TextArea {...register("answer")} aria-label="回答" maxLength={8000} placeholder="选择选项或自行填写" />
        </>}
      {(sent?.error || error) && <p role="alert" className="text-danger">{sent?.error || error}</p>}
      <div className="flex flex-wrap gap-1">
        <Button size="sm" type="submit" isDisabled={sent?.busy}>提交回答</Button>
        <Button size="sm" variant="ghost" isDisabled={sent?.busy} onPress={() => void assistant.answer(callId, { skipped: true })}>跳过</Button>
        <Button size="sm" variant="ghost" isDisabled={sent?.busy} onPress={() => void assistant.answer(callId, { cancelled: true })}>取消提问</Button>
      </div>
    </>}
  </form>;
}
