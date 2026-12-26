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

function GenerationQuestion({ assistant, prompt }: { assistant: Assistant; prompt: Prompt }) {
  const { callId } = prompt;
  const approval = prompt.generation?.some(shot => shot.frames?.length) ? "确认使用关键帧并生成" : "确认生成";
  const sent = useStore(assistant.store, state => state.answers[callId]);
  return <section aria-label="生成确认" className="grid gap-3 rounded-xl border border-border p-3 text-sm">
    <strong>生成确认</strong>
    <div className="grid max-h-[45vh] gap-3 overflow-y-auto">
      {prompt.generation!.map(shot => <div key={shot.nodeId} className="grid gap-1 rounded-lg bg-background p-3">
        <b>{category[shot.mediaType]} · 请求 {shot.count} {shot.mediaType === "image" ? "张" : "段"}</b>
        <p>{shot.modelLabel} · {shot.providerId} / {shot.modelId}</p>
        {Object.entries(shot.parameters).length ? Object.entries(shot.parameters).map(([key, value]) =>
          <p key={key}>{fields[key] ?? key}　{parameterValue(shot, key, value)}</p>) : <p>模型默认参数</p>}
        {shot.references?.map((ref,index) => <p key={index} className="text-xs text-muted">{ref}</p>)}
        {shot.frames?.map(frame => <figure key={frame.sourceId}>
          <img alt={frame.name + " · 视频关键帧"} className="max-h-36 w-full object-contain"
            src={"data:image/jpeg;base64," + frame.jpeg} />
          <figcaption className="text-xs">{frame.name} · 仅本次生图使用关键帧，保留原片</figcaption>
        </figure>)}
        <details><summary className="cursor-pointer text-muted">提示词原文</summary>
          <p aria-label="提示词原文" className="whitespace-pre-wrap">{shot.prompt}</p>
        </details>
      </div>)}
    </div>
    <p className="text-xs text-muted">{prompt.question}</p>
    {sent?.error && <p role="alert" className="text-danger">{sent.error}</p>}
    {sent?.result ? <p role="status">{sent.result}</p> : <div className="flex flex-wrap gap-1">
      <Button size="sm" isDisabled={sent?.busy} onPress={() => void assistant.answer(callId, { answer: approval })}>{approval}</Button>
      <Button size="sm" variant="secondary" isDisabled={sent?.busy} onPress={() => void assistant.answer(callId, { answer: "拒绝" })}>拒绝</Button>
      <Button size="sm" variant="ghost" isDisabled={sent?.busy} onPress={() => void assistant.answer(callId, { cancelled: true })}>取消</Button>
    </div>}
  </section>;
}

export function Question(props: { assistant: Assistant; prompt: Prompt }) {
  return props.prompt.generation?.length ? <GenerationQuestion {...props} /> : <FormQuestion {...props} />;
}

function FormQuestion({ assistant, prompt }: { assistant: Assistant; prompt: Prompt }) {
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
  return <form onSubmit={submit} noValidate className="grid gap-3 rounded-xl border border-border p-3">
    <strong>{title || "请确认"}</strong>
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
