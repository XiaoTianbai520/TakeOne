import { Button } from "@heroui/react";
import type { MediaModel } from "../mediaModels";

type Data = Record<string, unknown>;
type Parameter = NonNullable<MediaModel["customParameters"]>[number];

function choices(param: Parameter) {
  const items: unknown[] = param.type === "boolean" ? [true, false] : param.options ?? [];
  return items.map(item => {
    if (typeof item === "object" && item && "value" in item) {
      return { value: String(item.value), label: String("label" in item ? item.label : item.value) };
    }
    return { value: String(item), label: item === true ? "是" : item === false ? "否" : String(item) };
  });
}

const field = "w-full min-w-0 rounded-xl border border-border bg-background p-2 text-sm";

export function workflowParameters(model: MediaModel | undefined, data: Data, patch: (change: Data) => void) {
  const workflow = model?.protocol === "comfyui" ? model : undefined;
  const params = workflow?.customParameters ?? [];
  const other = (data.other && typeof data.other === "object" ? data.other : {}) as Data;
  const stale = Object.keys(other).filter(key => !params.some(p => p.name === key));
  const problems = stale.map(name => "当前模型不支持工作流参数 " + name + "（" + String(other[name]) + "）");
  function change(name: string, value?: unknown) {
    const next = { ...other, [name]: value };
    if (value === undefined) delete next[name];
    patch({ other: Object.keys(next).length ? next : undefined });
  }
  const fields = <>
    {workflow && <div className="grid gap-1">
      <strong>ComfyUI · 已发布 v{workflow.workflowVersionNumber}</strong>
      {!!params.length && <p className="text-xs text-muted">手动填写的参数随画布和生成作品共享。</p>}
    </div>}
    {stale.map(name => <Button size="sm" variant="secondary" key={name} onPress={() => change(name)}>
      移除参数 {name}
    </Button>)}
    {params.map(param => {
      const { name, type, min, max, required } = param;
      const title = param.label || name;
      const raw = Object.hasOwn(other, name) ? other[name] : undefined;
      const fallback = param.default ?? param.defaultValue;
      const value = raw ?? fallback;
      const options = choices(param);
      const select = type === "select" || type === "boolean";
      const numeric = type === "integer" || type === "number";
      const invalid = value != null && (select ? !options.some(item => item.value === String(value)) ||
        type === "boolean" && typeof value !== "boolean" : numeric ? typeof value !== "number" ||
          type === "integer" && !Number.isSafeInteger(value) || min != null && value < min || max != null && value > max
          : typeof value !== "string");
      if (invalid) problems.push(title + " 的值 " + String(value) + " 不可用，请按当前工作流调整");
      return <label key={name} className="grid min-w-0 gap-1">
        <span className="wrap-anywhere">{title}{required && "（必填）"}
          {numeric && (min != null || max != null) && <span className="text-muted"> {min ?? "不限"} 至 {max ?? "不限"}</span>}
        </span>
        {select ? <select aria-label={title} className={field} value={String(raw ?? "")}
          onChange={e => change(name, !e.target.value ? undefined : type === "boolean" ? e.target.value === "true" : e.target.value)}>
          <option value="">{fallback == null ? "请选择" : "默认值 " + (options.find(o => o.value === String(fallback))?.label ?? fallback)}</option>
          {invalid && <option disabled value={String(value)}>{String(value)} 不可用</option>}
          {options.map(o => <option key={o.value} value={o.value}>{o.label}</option>)}
        </select> : <input aria-label={title} className={field} value={String(raw ?? "")} placeholder={fallback == null ? "" : "默认值 " + String(fallback)}
          type={numeric ? "number" : "text"} min={min} max={max} step={param.step ?? (type === "integer" ? 1 : "any")}
          onChange={e => change(name, !e.target.value ? undefined : numeric ? e.target.valueAsNumber : e.target.value)} />}
      </label>;
    })}
  </>;
  return { values: { other: data.other }, fields, problems };
}
