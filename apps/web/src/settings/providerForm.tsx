import { Button, Checkbox, Input, Label, ListBox, Select } from "@heroui/react";
import { languageProviders } from "@toonflow/providers";
import { Plus, Trash2 } from "lucide-react";
import { useState } from "react";
import { Controller, useFieldArray, useForm, type UseFormReturn } from "react-hook-form";
import { errorText, request } from "../session";
import { connection, protocols, providerSchema, saveProvider, supportsWritingInput, writingInputs,
  type Model, type Provider } from "./providers";

type Props = {
  original?: Provider;
  onboarding?: boolean;
  onSaved: () => void | Promise<void>;
  onCancel?: () => void;
};

const emptyModel = { id: "", label: "" };
const initial: Provider = {
  id: "", label: "", apiUrl: "", apiKey: "", protocol: "openai-completions", enabled: true, models: [emptyModel],
};

export function ProviderForm({ original, onboarding = false, onSaved, onCancel }: Props) {
  const form = useForm<Provider>({ defaultValues: original ?? initial });
  const { register, control, handleSubmit, formState, reset, setValue, getValues } = form;
  const [error, setError] = useState("");
  const [checking, setChecking] = useState(false);
  const [catalog, setCatalog] = useState<Model[]>();
  const busy = checking || formState.isSubmitting;

  function resetWritingInputs() {
    getValues("models").forEach((model, index) => {
      if (model.writingInputs?.length) setValue(`models.${index}.writingInputs`, []);
    });
  }

  async function probe() {
    setError("");
    setCatalog(undefined);
    const parsed = connection.safeParse(getValues());
    if (!parsed.success) return setError(parsed.error.issues[0].message);
    if (!parsed.data.apiKey) return setError("测试连接需要 API 密钥。无鉴权服务可手动填写模型 ID 后直接保存。");
    setChecking(true);
    try {
      setCatalog(await request<Model[]>({ method: "POST", url: "/api/providers/models", data: parsed.data, timeout: 35000 }));
    } catch (reason) {
      setError(errorText(reason));
    } finally {
      setChecking(false);
    }
  }

  async function submit(values: Provider) {
    const parsed = providerSchema.safeParse(values);
    if (!parsed.success) return setError(parsed.error.issues[0].message);
    const provider = parsed.data;
    const preset = languageProviders.find(item => item.id.toLowerCase() === provider.id.toLowerCase());
    if (preset && provider.apiUrl === preset.apiUrl && !provider.apiKey) return setError("请填写 " + preset.label + " 的 API 密钥");
    if (onboarding) provider.enabled = true;
    for (const item of provider.models) item.label ||= item.id;
    setError("");
    try {
      await saveProvider(original, provider, onboarding);
      await onSaved();
    } catch (reason) {
      setError(errorText(reason));
    }
  }

  return <form className="grid gap-4 text-sm" onSubmit={handleSubmit(submit)} onChange={() => setError("")}>
    <fieldset className="grid min-w-0 gap-3 rounded-2xl border border-border p-5" disabled={busy}>
      {!original && <div className="flex items-center gap-2 text-muted">
        快速填入
        {languageProviders.map(preset => <Button key={preset.id} type="button" size="sm" variant="secondary" isDisabled={busy}
          onPress={() => {
            reset({ ...initial, id: preset.id, label: preset.label, apiUrl: preset.apiUrl });
            setCatalog(undefined);
            setError("");
          }}>
          <img src={preset.icon} alt="" className="size-4" />{preset.label}
        </Button>)}
      </div>}
      <div className="grid grid-cols-2 gap-3">
        <label>供应商 ID<Input autoFocus={!!onCancel} fullWidth {...register("id", { onChange: resetWritingInputs })} placeholder="如 studio" /></label>
        <label>供应商名称<Input fullWidth {...register("label")} placeholder="如 我的工作室" /></label>
      </div>
      <div className="grid grid-cols-[220px_minmax(0,1fr)] items-end gap-3">
        <Controller control={control} name="protocol" render={({ field }) =>
          <Select value={field.value} fullWidth isDisabled={busy} onChange={key => {
            if (key !== field.value) resetWritingInputs();
            field.onChange(key);
            setCatalog(undefined);
          }}>
            <Label>API 协议</Label>
            <Select.Trigger><Select.Value /><Select.Indicator /></Select.Trigger>
            <Select.Popover>
              <ListBox>{protocols.map(item => <ListBox.Item key={item} id={item} textValue={item}>{item}</ListBox.Item>)}</ListBox>
            </Select.Popover>
          </Select>
        } />
        <label>API 地址<Input fullWidth placeholder="https://api.example.com/v1" {...register("apiUrl", {
          onChange: () => {
            if (original?.apiKey && getValues("apiKey") === original.apiKey) setValue("apiKey", "");
            resetWritingInputs();
            setCatalog(undefined);
          },
        })} /></label>
      </div>
      {original?.apiKey && form.watch("apiUrl") !== original.apiUrl && <p className="text-muted">更改地址后，请重新填写新服务的密钥。</p>}
      <label>API 密钥<Input fullWidth type="password" autoComplete="off" placeholder="无鉴权服务可留空"
        {...register("apiKey", { onChange: () => setCatalog(undefined) })} /></label>
      <ModelRows form={form} catalog={catalog} busy={busy} />
    </fieldset>
    {error && <p role="alert" className="text-danger">{error}</p>}
    <div className="flex gap-2">
      {onCancel && <Button type="button" isDisabled={busy} variant="ghost" onPress={onCancel}>取消</Button>}
      <Button type="button" className="ml-auto" isDisabled={busy} variant="secondary" onPress={() => void probe()}>
        {checking ? "正在获取模型…" : "测试连接"}
      </Button>
      <Button type="submit" isDisabled={busy}>{onboarding ? "保存并进入首页" : original ? "保存修改" : "保存供应商"}</Button>
    </div>
  </form>;
}

function ModelRows({ form, catalog, busy }: { form: UseFormReturn<Provider>; catalog?: Model[]; busy: boolean }) {
  const { control, register, watch } = form;
  const { fields, append, remove, update } = useFieldArray({ control, name: "models", keyName: "rowKey" });
  const models = watch("models");
  const protocol = watch("protocol");
  const [filter, setFilter] = useState("");
  function choose({ id, label }: Model) {
    const model = { id, label };
    const empty = models.findIndex(item => !item.id && !item.label);
    if (empty === -1) append(model);
    else update(empty, model);
  }
  const numeric = { setValueAs: (value: string) => value ? Number(value) : undefined };
  const matched = models.filter(item => catalog?.some(model => model.id === item.id.trim()));

  return <>
    {catalog && <div className="grid gap-2">
      <p role="status">{catalog.length ? "连接成功" : "未获取到可用模型"}，已匹配 {matched.length} 个配置中的模型。</p>
      {models.some(item => item.id.trim() && !matched.includes(item)) &&
        <p className="text-muted">有模型未出现在供应商列表中。请核对模型 ID，或从下方选择可用模型。</p>}
      <Input aria-label="搜索模型" placeholder="搜索可添加的模型" value={filter} onChange={event => setFilter(event.target.value)} />
      <div className="flex max-h-36 flex-wrap gap-1 overflow-y-auto">
        {catalog.filter(item => (item.id + item.label).toLowerCase().includes(filter.toLowerCase())).map(item =>
          <Button key={item.id} type="button" size="sm" variant="secondary" aria-label={"添加 " + item.id} onPress={() => choose(item)}
            isDisabled={busy || models.some(model => model.id === item.id)}>{item.id}</Button>)}
      </div>
    </div>}
    {fields.length > 0 && <p className="text-muted">写作默认只使用文字。请按模型能力勾选参考类型，修改协议、地址或 ID 后需重新勾选。</p>}
    {fields.map((field, index) => <div key={field.rowKey} className="grid gap-2 border-t border-border pt-3">
      <div className="grid grid-cols-[1fr_1fr_auto] items-end gap-3">
        <label>模型 ID<Input fullWidth {...register(`models.${index}.id`, {
          onChange: () => {
            if (models[index]?.writingInputs?.length) form.setValue(`models.${index}.writingInputs`, []);
          },
        })} placeholder="供应商提供的模型 ID" /></label>
        <label>模型显示名称<Input fullWidth {...register(`models.${index}.label`)} placeholder="默认使用模型 ID" /></label>
        <Button type="button" isIconOnly variant="ghost" isDisabled={busy} aria-label={"移除模型 " + (index + 1)} onPress={() => remove(index)}>
          <Trash2 size={16} />
        </Button>
      </div>
      <div role="group" aria-label={"写作参考 " + (models[index]?.id || (index + 1))} className="flex flex-wrap items-center gap-4">
        写作参考
        {writingInputs.map(input => {
          const selected = models[index]?.writingInputs ?? [];
          return <Checkbox key={input} isDisabled={busy || !supportsWritingInput(protocol, input)}
            isSelected={selected.includes(input)}
            onChange={checked => form.setValue(`models.${index}.writingInputs`,
              checked ? [...selected, input] : selected.filter(item => item !== input))}>
            <Checkbox.Content>
              <Checkbox.Control><Checkbox.Indicator /></Checkbox.Control>
              <Label>{input === "image" ? "图片" : "视频"}</Label>
            </Checkbox.Content>
          </Checkbox>;
        })}
        {!supportsWritingInput(protocol, "video") && <span className="text-xs text-muted">当前协议不支持视频</span>}
      </div>
      <details>
        <summary className="cursor-pointer text-muted">模型用量限制</summary>
        <div className="mt-2 grid grid-cols-2 gap-3">
          <label>上下文窗口<Input fullWidth inputMode="numeric" {...register(`models.${index}.contextWindow`, numeric)} /></label>
          <label>最大输出 token<Input fullWidth inputMode="numeric" {...register(`models.${index}.maxOutputTokens`, numeric)} /></label>
        </div>
      </details>
    </div>)}
    <Button type="button" size="sm" variant="ghost" className="justify-self-start" isDisabled={busy} onPress={() => append(emptyModel)}>
      <Plus size={15} />添加模型
    </Button>
  </>;
}
