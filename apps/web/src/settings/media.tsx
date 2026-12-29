import { Button, Input, Label, Switch, TextArea } from "@heroui/react";
import { useQuery } from "@tanstack/react-query";
import apiMart from "@toonflow/providers/media/apiMart";
import compshare from "@toonflow/providers/media/compshare";
import metaso from "@toonflow/providers/media/metaso";
import { ChevronDown, Image, Plus, Trash2 } from "lucide-react";
import { useEffect, useRef, useState } from "react";
import { useForm } from "react-hook-form";
import { z } from "zod";
import { mediaModelsKey, type MediaMode, type ModelDefinition } from "../mediaModels";
import { type AuthUser, errorText, queryClient, request, useUser } from "../session";
import { saveSettings, type Settings, useSettings } from "./store";
import type { SettingsSection } from "./types";

type Rule = {
  field: string;
  label?: string;
  title?: string;
  type: string;
  props?: { type?: string; placeholder?: string };
  value?: string;
  required?: boolean;
};
type Provider = {
  id: string;
  label: string;
  fileName: string;
  revision: string;
  enabled: boolean;
  models: ModelDefinition[];
  capabilities: Record<string, { modes: MediaMode[]; reason: string }>;
  rules: Rule[];
  supportsBalance: boolean;
  loadError?: string;
};
type Connection = { config: Record<string, unknown>; enabled: boolean };
const providersOf = (settings: Settings) => (settings.mediaProviders ?? {}) as Record<string, Connection>;
const providerApi = "/api/providers/media/";
const templates = [apiMart, compshare, metaso];

function modeLabel(mode: MediaMode, type: ModelDefinition["type"]) {
  if (Array.isArray(mode)) return mode.map(limit => limit.replace("imageReference:", "图片 ×")
    .replace("videoReference:", "视频 ×").replace("audioReference:", "音频 ×").replace("voiceReference:", "专属音色 ×")).join(" · ");
  return {
    text: { image: "文生图", video: "文生视频", audio: "文生音频" }[type],
    singleImage: type === "video" ? "单图首帧" : "单图参考",
    multiReference: "多图参考",
    startEndRequired: "首尾帧必填",
    startFrameOptional: "尾帧必填，首帧可选",
    endFrameOptional: "首帧必填，尾帧可选",
  }[mode];
}

function AddProvider({ installed, onAdded, onCancel }: {
  installed: Provider[]; onAdded: (id: string) => Promise<void>; onCancel: () => void;
}) {
  const [source, setSource] = useState<string | null>(null);
  const [preview, setPreview] = useState<Provider>();
  const [pending, setPending] = useState(false);
  const [error, setError] = useState("");

  async function check(value: string, add = false) {
    setError("");
    setPending(true);
    try {
      const result = await request<Provider>({
        method: "POST", url: providerApi + (add ? "add" : "validate"), data: { source: value },
      });
      if (add) await onAdded(result.id);
      else setPreview(result);
    } catch (reason) {
      setError(errorText(reason));
    } finally {
      setPending(false);
    }
  }

  return <div className="grid min-w-0 gap-5">
    <h3 className="font-semibold">添加媒体供应商</h3>
    <div className="flex flex-wrap gap-2">
      {templates.map(template => <Button key={template.id} variant="secondary" size="sm"
        isDisabled={pending || installed.some(item => item.id === template.id)}
        onPress={() => {
          const value = JSON.stringify(template);
          setSource(value);
          setPreview(undefined);
          void check(value);
        }}>{template.label}</Button>)}
      <Button size="sm" variant="outline" autoFocus={installed.length > 0} isDisabled={pending}
        onPress={() => { setSource(""); setPreview(undefined); setError(""); }}>声明式 JSON</Button>
    </div>
    {source !== null && <TextArea rows={7} className="w-full font-mono text-xs" aria-label="供应商模板"
      placeholder="粘贴 JSON 模板，密钥请在添加后单独填写" value={source} disabled={pending}
      onChange={event => { setSource(event.target.value); setPreview(undefined); setError(""); }} />}
    {error && <p role="alert" className="text-sm text-danger">{error}</p>}
    {preview && <p role="status" className="text-sm wrap-anywhere">校验通过 · {preview.label} · {preview.models.length} 个模型</p>}
    <div className="flex gap-2">
      {source !== null && <Button variant="secondary" isDisabled={pending || !source.trim()} onPress={() => void check(source)}>校验模板</Button>}
      {preview && source && <Button isDisabled={pending} onPress={() => void check(source, true)}>添加供应商</Button>}
      {!!installed.length && <Button size="sm" variant="ghost" isDisabled={pending} onPress={onCancel}>取消</Button>}
    </div>
  </div>;
}

function ProviderEditor({ provider, expanded, refresh }: {
  provider: Provider; expanded: boolean; refresh: () => Promise<void>;
}) {
  const owner = useUser().id;
  const settings = useSettings();
  const connection = providersOf(settings)[provider.id];
  const [enabled, setEnabled] = useState(provider.enabled);
  const [confirmation, confirm] = useState<"delete" | "models">();
  const [status, setStatus] = useState("");
  const [error, setError] = useState("");
  const [pending, setPending] = useState(false);
  const [revision, setRevision] = useState(provider.revision);
  const { register, handleSubmit, reset, getValues } = useForm({
    defaultValues: {
      fields: provider.rules.map(rule => String(connection?.config?.[rule.field] ?? rule.value ?? "")),
      labels: provider.models.map(model => model.label),
    },
  });

  // 收起时卸载输入框，保留当前分类内的表单草稿和进行中的保存结果。
  if (!expanded) {
    if (error) return <p role="alert" className="px-4 pb-3 text-danger">{error}</p>;
    return status ? <span role="status" className="sr-only">{provider.label} · {status}</span> : null;
  }

  async function run(action: () => Promise<void>) {
    setError("");
    setStatus("");
    setPending(true);
    try {
      await action();
    } catch (reason) {
      setError(errorText(reason));
    } finally {
      setPending(false);
    }
  }

  const save = handleSubmit(values => run(async () => {
    const fields = values.fields.map(value => value.trim());
    const config = Object.fromEntries(provider.rules.map((rule, index) => {
      const schema = z.string().max(8192).min(rule.required ? 1 : 0);
      if (!schema.safeParse(fields[index]).success) throw new Error("请检查 " + (rule.title ?? rule.label ?? rule.field));
      if (rule.field === "isOverseas" && !["1", "2"].includes(fields[index])) throw new Error("请求地区只能填 1 或 2");
      return [rule.field, fields[index]];
    }));
    const models = provider.models.map((model, index) => {
      const value = z.string().trim().min(1).safeParse(values.labels[index]);
      if (!value.success) throw new Error("请填写模型名称 " + model.id);
      return { ...model, label: value.data };
    });
    const updated = await request<Provider>({ method: "PUT", url: providerApi + "save",
      data: { fileName: provider.fileName, revision, models } });
    setRevision(updated.revision);
    try {
      if (queryClient.getQueryData<AuthUser>(["session"])?.id !== owner) throw new Error("登录账号已变更");
      await saveSettings(current => {
        const all = providersOf(current);
        if (!Object.hasOwn(all, provider.id)) throw new Error("供应商已移除");
        return { mediaProviders: { ...all, [provider.id]: { ...all[provider.id], enabled,
          config: { ...all[provider.id].config, ...config } } } };
      });
    } catch (reason) {
      throw new Error("模型名称已保存，连接设置未保存。" + errorText(reason));
    }
    reset({ fields, labels: models.map(model => model.label) });
    await refresh();
    setStatus("已保存");
  }));

  async function change(action: "delete" | "models") {
    const restored = await request<Provider | null>({ method: action === "delete" ? "DELETE" : "POST", url: providerApi + action,
      data: { fileName: provider.fileName, revision } });
    if (restored) {
      setRevision(restored.revision);
      reset({ fields: getValues("fields"), labels: restored.models.map(model => model.label) });
    }
    confirm(undefined);
    await refresh();
  }

  async function balance() {
    const result = await request<{ balance: { balance: number; unit: string } | null }>({
      method: "POST", url: "/api/ai/media/balance", data: { providerId: provider.id },
    });
    setStatus(result.balance ? "余额 " + result.balance.balance + " " + result.balance.unit : "暂时无法查询余额");
  }

  return <form className="grid min-w-0 gap-5" onSubmit={save} onChange={() => setStatus("")}>
    <header className="flex flex-wrap items-center justify-between gap-2">
      <h3 className="font-semibold wrap-anywhere">{provider.label}</h3>
      <Switch isSelected={enabled} onChange={setEnabled} isDisabled={pending}>
        <Switch.Content><Label>启用</Label><Switch.Control><Switch.Thumb /></Switch.Control></Switch.Content>
      </Switch>
    </header>
    {provider.loadError && <p role="alert" className="text-danger">{provider.loadError}</p>}
    {provider.rules.map((rule, index) => <label key={rule.field} className="grid gap-2 text-sm">
      {rule.title ?? rule.label ?? rule.field}
      <Input className="w-full" {...register(`fields.${index}`)} disabled={pending}
        type={rule.props?.type === "password" || rule.type === "password" || /key|token|secret|password/i.test(rule.field) ? "password" : "text"}
        autoComplete="off" placeholder={rule.props?.placeholder} />
    </label>)}
    <div className="flex flex-wrap items-center gap-2">
      <Button type="submit" isDisabled={pending || !!provider.loadError}>保存配置</Button>
      {provider.supportsBalance && <Button type="button" variant="secondary" isDisabled={pending}
        onPress={() => void run(balance)}>查询余额</Button>}
      {status && <span role="status" className="text-sm">{status}</span>}
    </div>
    {error && <p role="alert" className="text-sm text-danger">{error}</p>}
    <div className="flex flex-wrap items-center justify-between">
      <h4 className="text-sm font-semibold">输入能力 · {provider.models.length}</h4>
      <Button type="button" variant="ghost" size="sm" isDisabled={pending || !!provider.loadError}
        onPress={() => confirm("models")}>恢复模板模型</Button>
    </div>
    {provider.models.map((model, index) => {
      const cap = provider.capabilities[model.id];
      return <article key={model.id} className="grid min-w-0 gap-2 border-b border-border pb-4 text-sm">
        <div className="flex items-center gap-3">
          <Input className="min-w-0 flex-1" aria-label={"模型名称 " + model.id}
            {...register(`labels.${index}`)} disabled={pending} />
          <span className="max-w-1/2 text-muted wrap-anywhere">{model.id}</span>
        </div>
        <div className="flex flex-wrap gap-2">
          {cap.modes.map((mode, i) => <span className="rounded-md bg-default px-2 py-1 text-xs" key={i}>
            {modeLabel(mode, model.type)}
          </span>)}
        </div>
        {cap.reason && <p className="text-muted">{cap.reason}</p>}
      </article>;
    })}
    <Button type="button" variant="ghost" className="text-danger" size="sm" isDisabled={pending}
      onPress={() => confirm("delete")}><Trash2 size={14} />删除供应商</Button>
    {confirmation && <div className="grid gap-2 rounded-xl border border-border p-4 text-sm">
      <p>{confirmation === "delete" ? "确认删除个人供应商和连接配置？" : "恢复模板将覆盖当前模型列表和显示名称，确认继续？"}</p>
      <div className="flex gap-2">
        <Button type="button" variant="secondary" isDisabled={pending} onPress={() => confirm(undefined)}>取消</Button>
        <Button type="button" isDisabled={pending} onPress={() => void run(() => change(confirmation))}>确认</Button>
      </div>
    </div>}
  </form>;
}

const mediaTypes = { image: "图片", video: "视频", audio: "音频" };

function MediaSettings() {
  const { id } = useUser();
  const [selection, select] = useState<{ id: string; added?: boolean } | "add" | "cancelled">();
  const [opened, setOpened] = useState<string[]>([]);
  const activeSummary = useRef<HTMLButtonElement>(null);
  useEffect(() => {
    if (typeof selection === "object" && selection.added) activeSummary.current?.focus();
  }, [selection]);
  const query = useQuery({
    queryKey: ["mediaProviders", id],
    queryFn: ({ signal }) => request<Provider[]>({ url: providerApi + "list", signal }),
    refetchOnWindowFocus: false,
  });
  if (query.isPending) return <p role="status">正在加载供应商…</p>;
  if (query.isError) return <p role="alert">{errorText(query.error)} <Button onPress={() => void query.refetch()}>重试</Button></p>;
  const providers = query.data;
  const adding = !providers.length || selection === "add";
  async function refresh() {
    await Promise.all([query.refetch(), queryClient.invalidateQueries({ queryKey: mediaModelsKey(id) }),
      queryClient.invalidateQueries({ queryKey: ["settings", id] })]);
  }
  function expand(id: string, added = false) {
    setOpened(ids => ids.includes(id) ? ids : [...ids, id]);
    select({ id, added });
  }
  async function added(id: string) {
    await refresh();
    expand(id, true);
  }
  return <div className="settings-models">
    {providers.map(provider => {
      const expanded = typeof selection === "object" && selection.id === provider.id;
      const kinds = [...new Set(provider.models.map(model => mediaTypes[model.type]))].join("、");
      return <article className="settings-card settings-media" key={provider.id}>
        <Button className="settings-summary" variant="ghost" aria-expanded={expanded} ref={expanded ? activeSummary : undefined}
          isDisabled={adding} aria-label={"配置 " + provider.label} onPress={() => expanded ? select(undefined) : expand(provider.id)}>
          <span className="grid min-w-0 gap-1">
            <strong>{provider.label}{kinds && " · " + kinds + "生成"}</strong>
            <span className="settings-caption">{provider.models.length} 个模型 · {provider.loadError ? "加载失败" :
              provider.enabled ? "已启用" : "已停用"}{provider.supportsBalance && " · 支持余额查询"}</span>
          </span>
          <ChevronDown size={16} />
        </Button>
        {opened.includes(provider.id) && <ProviderEditor provider={provider} expanded={expanded} refresh={refresh} />}
      </article>;
    })}
    {adding ? <div className="settings-card">
      <AddProvider installed={providers} onAdded={added} onCancel={() => select("cancelled")} />
    </div> : <Button className="settings-add" autoFocus={selection === "cancelled"} onPress={() => select("add")}>
      <Plus size={15} />添加供应商
    </Button>}
  </div>;
}

export const mediaSections: SettingsSection[] = [
  { id: "media", label: "媒体模型", icon: Image, component: MediaSettings },
];
