import { Button, Input, Label, Switch } from "@heroui/react";
import { getModelIcon } from "@toonflow/model-icons";
import { ChevronDown, ChevronLeft, ChevronRight, Cloud, KeyRound, Plus, Trash2 } from "lucide-react";
import { useId, useLayoutEffect, useRef, useState } from "react";
import { type Model, type Provider, textPreset, validate, describeModel } from "./modelCatalog";
import "./models.css";

export function Brand({ name }: { name: string }) {
  const icon = getModelIcon(name.replace(/^Google /, "").replace(/^秘塔版/, ""));
  return icon ? <img width="22" height="22" src={icon.src} alt="" /> : <Cloud size={21} />;
}

function DemoKey({ title = "API 密钥" }) {
  return (
    <label className="mc-field">
      {title}
      <span className="mc-secret">
        <KeyRound size={16} />
        <Input type="password" disabled placeholder="离线预览已禁用" autoComplete="off" />
      </span>
    </label>
  );
}

type EditProps = {
  initial: Provider;
  others: Provider[];
  adding: boolean;
  hello?: boolean;
  onSave: (result: Provider) => void;
  onCancel?: () => void;
  onRemove?: () => void;
};

function Connection({ item, update, inline }: { item: Provider; update: (changes: Partial<Provider>) => void; inline: boolean }) {
  const fields = (
    <div className="mc-pair">
      <label className="mc-field">
        API 地址
        <Input name="api-url" value={item.apiUrl} onChange={(e) => update({ apiUrl: e.target.value })} placeholder="https://example.com/v1" />
      </label>
      <label className="mc-field">
        API 协议
        <select value={item.protocol} onChange={(e) => update({ protocol: e.target.value })}>
          <option value="openai-completions">OpenAI Completions</option>
          <option value="openai-responses">OpenAI Responses</option>
          <option value="anthropic-messages">Anthropic Messages</option>
        </select>
      </label>
      <label className="mc-field">
        供应商名称
        <Input name="provider-label" value={item.label} onChange={(e) => update({ label: e.target.value })} placeholder="例如 工作室" />
      </label>
      <label className="mc-field">
        供应商 ID
        <Input name="provider-id" value={item.id} onChange={(e) => update({ id: e.target.value })} placeholder="例如 studio" />
      </label>
    </div>
  );
  if (inline) return fields;
  return (
    <details className="mc-detail">
      <summary>
        连接设置
        <ChevronDown size={16} />
      </summary>
      {fields}
    </details>
  );
}

function TextModels({ models, change, inline, error }: {
  models: Model[];
  change: (models: Model[]) => void;
  inline?: boolean;
  error?: ReturnType<typeof validate>;
}) {
  const prefix = useId();
  const pendingFocus = useRef<number | null>(null);
  const [expanded, setExpanded] = useState(-1);
  const focusedError = useRef<typeof error>(undefined);
  useLayoutEffect(() => {
    if (!error || focusedError.current === error) return;
    const match = error?.field.match(/^model-(\d+)-/);
    if (!match || inline) return;
    const index = Number(match[1]);
    if (expanded !== index) {
      setExpanded(index);
      return;
    }
    const input = document.getElementById(prefix + "-row-" + index)?.querySelector<HTMLInputElement>(`input[name="${error!.field}"]`);
    if (input) {
      focusField(input);
      focusedError.current = error;
    }
  }, [error, expanded, inline, prefix]);
  useLayoutEffect(() => {
    const index = pendingFocus.current;
    if (index === null) return;
    pendingFocus.current = null;
    const row = document.getElementById(prefix + "-row-" + index);
    const control = row?.querySelector<HTMLElement>("input") ?? row?.querySelector("button");
    control?.focus({ preventScroll: true });
    row?.scrollIntoView({ block: index === models.length - 1 ? "end" : "nearest", behavior: "instant" });
  }, [models.length, prefix]);
  function edit(index: number, update: Partial<Model>) {
    change(models.map((m, i) => (i === index ? { ...m, ...update } : m)));
  }
  return (
    <div className="mc-models">
      <div className="mc-model-head">
        <strong>{inline ? "模型参数" : "可用模型"}</strong>
        <Button
          size="sm"
          variant="ghost"
          onPress={() => {
            pendingFocus.current = models.length;
            setExpanded(models.length);
            change([...models, { id: "", label: "" }]);
          }}>
          <Plus size={15} />
          添加模型
        </Button>
      </div>
      {models.map((m, i) => {
        const limits = (
          <div className="mc-pair">
            {(["contextWindow", "maxOutputTokens"] as const).map((k) => (
              <label key={k} className="mc-field">
                {k === "contextWindow" ? "上下文窗口" : "最大输出 token"}
                <Input
                  name={"model-" + i + "-" + k}
                  type="number"
                  min={1}
                  placeholder="使用默认值"
                  value={m[k] ?? ""}
                  onChange={(e) => edit(i, { [k]: e.target.value ? Number(e.target.value) : undefined })}
                />
              </label>
            ))}
          </div>
        );
        return (
          <div className="mc-model" key={i} id={prefix + "-row-" + i}>
            {!inline && (
              <Button className="mc-fold" variant="ghost" aria-expanded={expanded === i} onPress={() => setExpanded(expanded === i ? -1 : i)}>
                {m.label || m.id || "新模型"}
                <ChevronDown size={15} />
              </Button>
            )}
            {(inline || expanded === i) && (
              <>
                <div className="mc-pair mc-model-identity">
                  <label className="mc-field">
                    模型 ID
                    <Input
                      name={"model-" + i + "-id"}
                      placeholder="供应商提供的模型 ID"
                      value={m.id}
                      onChange={(e) => edit(i, { id: e.target.value })}
                    />
                  </label>
                  <div className="mc-field mc-model-name">
                    <label htmlFor={prefix + i}>显示名称</label>
                    <Input id={prefix + i} placeholder="默认使用模型 ID" value={m.label} onChange={(e) => edit(i, { label: e.target.value })} />
                    {models.length > 1 && (
                      <Button
                        className="mc-remove-model"
                        size="sm"
                        variant="ghost"
                        aria-label={"移除模型 " + (i + 1)}
                        onPress={() => {
                          pendingFocus.current = Math.min(i, models.length - 2);
                          setExpanded(-1);
                          change(models.filter((_, j) => j !== i));
                        }}>
                        <Trash2 size={14} />
                        移除模型
                      </Button>
                    )}
                  </div>
                </div>
                {inline ? (
                  limits
                ) : (
                  <details className="mc-detail">
                    <summary>
                      用量限制
                      <ChevronDown size={14} />
                    </summary>
                    {limits}
                  </details>
                )}
              </>
            )}
          </div>
        );
      })}
    </div>
  );
}

function MediaOptions({ item, update }: { item: Provider; update: (changes: Partial<Provider>) => void }) {
  return (
    <>
      {item.id === "compshare" && <DemoKey title="MiniMax API 密钥" />}
      {item.region && (
        <label className="mc-field">
          请求地区
          <select value={item.region} onChange={(e) => update({ region: e.target.value })}>
            <option value="1">国内</option>
            <option value="2">海外</option>
          </select>
        </label>
      )}
      {item.apiUrl !== undefined && (
        <label className="mc-field">
          请求地址
          <Input name="api-url" value={item.apiUrl} onChange={(e) => update({ apiUrl: e.target.value })} />
        </label>
      )}
      <details className="mc-detail">
        <summary>
          模型清单 · {item.models.length} 个<ChevronDown size={16} />
        </summary>
        {item.models.map((m) => (
          <details className="mc-detail mc-media-model" key={m.id}>
            <summary>
              {m.label || m.id}
              <small>{describeModel(m)}</small>
              <ChevronDown size={15} />
            </summary>
            <label className="mc-field">
              显示名称
              <Input value={m.label} onChange={(e) => update({ models: item.models.map((x) => (x === m ? { ...m, label: e.target.value } : x)) })} />
            </label>
          </details>
        ))}
        <Button variant="ghost" size="sm" onPress={() => update({ models: item.originals })}>
          恢复模板模型
        </Button>
      </details>
    </>
  );
}

function focusField(input: HTMLInputElement) {
  const details = input.closest("details");
  if (details) details.open = true;
  input.focus({ preventScroll: true });
  const row = input.closest(".mc-model");
  (row ?? input).scrollIntoView({ block: row ? "end" : "center", behavior: "instant" });
}

export function ModelForm({ initial, adding, others, hello, onSave, onCancel, onRemove }: EditProps) {
  const [item, setItem] = useState(initial);
  const form = useRef<HTMLDivElement>(null);
  const [error, setError] = useState<ReturnType<typeof validate>>();
  const [message, setMessage] = useState("");
  const [advanced, setAdvanced] = useState(false);
  const [confirm, setConfirm] = useState(false);
  const text = Boolean(item.protocol);
  const [preset, setPreset] = useState(text && adding && initial.id === textPreset().id);
  const [otherDraft, setOtherDraft] = useState(() => textPreset(preset));
  useLayoutEffect(() => {
    if (!error || (!adding && error.field.startsWith("model-"))) return;
    const input = form.current?.querySelector<HTMLInputElement>(`input[name="${error.field}"]`);
    if (input) focusField(input);
  }, [error, adding]);
  function switchDraft() {
    setOtherDraft(item);
    setPreset(!preset);
    update(otherDraft);
  }
  function update(change: Partial<Provider>) {
    setItem({ ...item, ...change });
    setError(undefined);
    setMessage("");
    setConfirm(false);
  }
  function submit(test: boolean) {
    const reason = validate(item, others);
    setError(reason);
    if (reason) {
      const hiddenModelField = reason.field.startsWith("model-") && reason.field !== "model-0-id";
      if (text && adding && (preset || hiddenModelField)) setAdvanced(true);
      return;
    }
    if (test) return setMessage("离线演示，未连接供应商。");
    onSave({
      ...item,
      id: item.id.trim(),
      label: item.label.trim(),
      apiUrl: item.apiUrl?.trim(),
      models: item.models.map((m) => ({ ...m, id: m.id.trim(), label: m.label.trim() || m.id.trim() })),
    });
  }
  return (
    <div className="mc-form" ref={form}>
      <div className="mc-fields">
        {!hello && (
          <div className="mc-enabled">
            <strong>连接信息</strong>
            <Switch size="sm" isSelected={item.enabled} onChange={(enabled) => update({ enabled })} className="mc-toggle" aria-label="启用此供应商">
              <Switch.Content className="mc-toggle-content">
                <Label>{item.enabled ? "已启用" : "已停用"}</Label>
                <Switch.Control><Switch.Thumb /></Switch.Control>
              </Switch.Content>
            </Switch>
          </div>
        )}
        {!advanced && (
          <>
            {text && adding && (
              <div className="mc-choices" role="group" aria-label="供应商">
                <Button variant="ghost" aria-pressed={preset} onPress={() => !preset && switchDraft()}>
                  <Brand name="deepseek" />
                  DeepSeek
                </Button>
                <Button variant="ghost" aria-pressed={!preset} onPress={() => preset && switchDraft()}>
                  <Cloud size={18} />
                  自定义接入
                </Button>
              </div>
            )}
            {text && !adding && <Connection item={item} update={update} inline={false} />}
            {text && adding && !preset ? (
              <div className="mc-custom">
                <Connection item={item} update={update} inline />
                <DemoKey />
                <label className="mc-field">
                  模型 ID
                  <Input
                    name="model-0-id"
                    value={item.models[0].id}
                    placeholder="供应商提供的模型 ID"
                    onChange={(e) => update({ models: [{ ...item.models[0], id: e.target.value }, ...item.models.slice(1)] })}
                  />
                </label>
              </div>
            ) : (
              <DemoKey />
            )}
            {preset && (
              <label className="mc-field">
                使用模型
                <select
                  value={item.models[0].id}
                  onChange={(e) =>
                    update({ models: [{ ...item.models[0], id: e.target.value, label: e.target.selectedOptions[0].text }, ...item.models.slice(1)] })
                  }>
                  <option value="deepseek-chat">{(item.models[0].id === "deepseek-chat" && item.models[0].label) || "DeepSeek Chat"}</option>
                  <option value="deepseek-reasoner">
                    {(item.models[0].id === "deepseek-reasoner" && item.models[0].label) || "DeepSeek Reasoner"}
                  </option>
                  {!["deepseek-chat", "deepseek-reasoner"].includes(item.models[0].id) && (
                    <option value={item.models[0].id}>{item.models[0].label || item.models[0].id}</option>
                  )}
                </select>
              </label>
            )}
          </>
        )}
        {text && adding && (
          <div className="mc-advanced-nav">
            <Button className="mc-advanced-toggle" size="sm" variant="ghost" aria-expanded={advanced} onPress={() => setAdvanced(!advanced)}>
              {advanced ? (
                <>
                  <ChevronLeft size={16} />
                  返回基础设置
                </>
              ) : (
                <>
                  高级设置
                  <ChevronRight size={16} />
                </>
              )}
            </Button>
          </div>
        )}
        {advanced && (
          <div className="mc-advanced">
            <Connection item={item} update={update} inline />
            <TextModels models={item.models} inline change={(models) => update({ models })} />
          </div>
        )}
        {text && !adding && <TextModels models={item.models} error={error} change={(models) => update({ models })} />}
        {!text && <MediaOptions item={item} update={update} />}
        {onRemove && !confirm && (
          <details className="mc-detail">
            <summary>
              更多操作
              <ChevronDown size={16} />
            </summary>
            <Button variant="ghost" size="sm" className="mc-danger" onPress={() => setConfirm(true)}>
              删除供应商
            </Button>
          </details>
        )}
      </div>
      {error && (
        <p role="alert" className="mc-danger">
          {error.message}
        </p>
      )}
      {message && <p role="status">{message}</p>}
      {!error && !message && !confirm && (
        <p className="mc-hint">{text ? "仅本次预览有效，刷新或切换原型场景后重置。" : "仅在本次设置预览中保存，画布仍使用示例模型。"}</p>
      )}
      {confirm ? (
        <div className="mc-actions">
          <span>移除「{initial.label}」及其模型？</span>
          <Button variant="ghost" onPress={() => setConfirm(false)}>
            返回
          </Button>
          <Button variant="danger" onPress={onRemove}>
            确认删除
          </Button>
        </div>
      ) : (
        <div className="mc-actions">
          {onCancel && (
            <Button variant="ghost" onPress={onCancel}>
              取消
            </Button>
          )}
          {text && (
            <Button variant="outline" onPress={() => submit(true)}>
              测试连接
            </Button>
          )}
          <Button className="mc-primary" onPress={() => submit(false)}>
            {hello ? "保存并进入首页" : text ? "保存修改" : "保存配置"}
          </Button>
        </div>
      )}
    </div>
  );
}
