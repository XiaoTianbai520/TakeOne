import { Button, Checkbox, Input, Label, ListBox, Radio, RadioGroup, Select, Switch, TextArea } from "@heroui/react";
import { Controller, useForm } from "react-hook-form";
import { useState } from "react";
import { z } from "zod";
import { useStore } from "zustand";
import type { AgentQuestionField, AgentToolCall } from "@/lib/agentTypes";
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

export function Question({ assistant, prompt }: { assistant: Assistant; prompt: Prompt; sessionFile?: string }) {
  if (prompt.generation) return <p>请在媒体节点手动生成。</p>;
  return <FormQuestion assistant={assistant} prompt={prompt} />;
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
  return <form onSubmit={submit} noValidate className="grid gap-3 rounded-xl border border-border bg-surface p-3">
    <div className="flex flex-wrap items-center gap-2">
      <strong>{title || "请确认"}</strong>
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
