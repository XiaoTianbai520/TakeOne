import { Button, Input, TextArea } from "@heroui/react";
import { useMemo, useState } from "react";
import { useFieldArray, useForm, type UseFormReturn } from "react-hook-form";
import { COMMON_BINDING_SOURCES, DERIVED_OPERATOR_OPTIONS, defaultOutputFieldForType, parseComfyUiApiGraph,
  type ComfyUiWorkflow as Workflow, type ComfyUiValidationResult,
} from "../../../web/src/components/settings/panels/mediaModel/comfyUiWorkflowApi";
import type { ComfyUiInstance } from "../../../web/src/components/settings/panels/mediaModel/comfyUiApi";
import { type AuthUser, queryClient, request, useUser } from "../session";
import { binding, type Draft, draftPayload, draftValues, json, keys, modes, parameter, slots } from "./comfyDraft";
import { base, Choice, instancePath, Toggle, useAction, workflowPath } from "./comfyShared";

type Form = UseFormReturn<Draft>;
const row = "grid grid-cols-3 gap-3 items-end rounded-xl border border-border p-4";
const caption = "grid gap-1 text-sm min-w-0";
const numeric = { setValueAs: (v: string) => v === "" ? undefined : Number(v) };

function Parameters({ form }: { form: Form }) {
  const { register, control, watch, setValue } = form;
  const params = useFieldArray({ control, name: "params" });
  return <section className="grid gap-3">
    <div className="flex items-center justify-between"><h4 className="font-semibold">动态参数</h4>
      <Button size="sm" variant="secondary" onPress={() => params.append(parameter())}>添加参数</Button></div>
    {params.fields.map((field, i) => {
      const path = `params.${i}` as const;
      const p = watch(path);
      return <div key={field.id} className={row}>
        <label className={caption}>参数名<Input required {...register(`${path}.name`)} /></label>
        <label className={caption}>显示名称<Input {...register(`${path}.label`)} /></label>
        <Choice label="参数类型" value={p.type} options={{ string: "文本", integer: "整数", number: "数字", boolean: "布尔", select: "下拉" }}
          change={v => setValue(`${path}.type`, v as typeof p.type, { shouldDirty: true })} />
        <label className={caption}>默认值<Input placeholder={p.type === "boolean" ? "true 或 false" : "可选"} {...register(`${path}.value`)} /></label>
        <Toggle label="必填参数" value={p.required} change={v => setValue(`${path}.required`, v, { shouldDirty: true })} />
        <Button variant="ghost" size="sm" onPress={() => params.remove(i)}>移除参数</Button>
        {(p.type === "integer" || p.type === "number") && (["min", "max", "step"] as const).map((key, index) =>
          <label key={key} className={caption}>{["最小值","最大值","步长"][index]}
            <Input type="number" step="any" {...register(`${path}.${key}`)} /></label>)}
        {p.type === "select" && <label className="col-span-3 grid gap-1 text-sm">下拉选项 JSON 数组
          <Input {...register(`${path}.optionsText`)} /></label>}
      </div>;
    })}
  </section>;
}

function References({ form }: { form: Form }) {
  const { watch, register, setValue } = form;
  return <section className="grid gap-3">
    <h4 className="font-semibold">参考素材</h4>
    <div className="flex flex-wrap gap-4">
      {keys.map(key => <Toggle key={key} label={slots[key]} value={!!watch(`refs.${key}.enabled`)}
        change={v => setValue(`refs.${key}.enabled`, v, { shouldDirty: true })} />)}
    </div>
    {keys.map(key => {
      const path = `refs.${key}` as const;
      const ref = watch(path);
      if (!ref.enabled) return null;
      return <div key={key} className={row}>
        <Toggle label={slots[key] + "必填"} value={!!ref.required}
          change={v => setValue(`${path}.required`, v, { shouldDirty: true })} />
        {key === "firstFrame" || key === "lastFrame" ?
          <Toggle label="可用单图" value={!!ref.fallbackFromImages}
            change={v => setValue(`${path}.fallbackFromImages`, v, { shouldDirty: true })} /> :
          <>
            <label className={caption}>最少数量<Input type="number" min={0} max={16} {...register(`${path}.minCount`, numeric)} /></label>
            <label className={caption}>最多数量<Input type="number" min={1} max={16} {...register(`${path}.maxCount`, numeric)} /></label>
          </>}
        {key === "audios" && <Toggle label="接收音频转写" value={!!ref.acceptsTranscript}
          change={v => setValue(`${path}.acceptsTranscript`, v, { shouldDirty: true })} />}
      </div>;
    })}
    <details><summary className="cursor-pointer text-sm text-muted">组合限制 · 总数与至少一种参考</summary>
      <TextArea aria-label="组合限制 JSON" className="w-full font-mono" {...register("limits")} /></details>
  </section>;
}

function Bindings({ form, nodes }: { form: Form; nodes: ReturnType<typeof parseComfyUiApiGraph>["nodes"] }) {
  const { watch, setValue, register, control } = form;
  const bindings = useFieldArray({ control, name: "bindings" });
  const kinds = { input: "动态输入", fixed: "固定值", derived: "派生计算", conditional: "条件分支", repeat: "重复子图" };
  return <section className="grid gap-3">
    <div className="flex items-center justify-between"><h4 className="font-semibold">节点绑定</h4>
      <Button size="sm" variant="secondary" onPress={() => bindings.append(binding())}>添加绑定</Button></div>
    <datalist id="comfySources">
      {COMMON_BINDING_SOURCES.map(({ value, label }) => <option key={value} value={value}>{label}</option>)}
      {watch("params").map(({ name }, i) => name && <option key={i} value={"custom." + name} />)}
    </datalist>
    {bindings.fields.map((field, i) => {
      const path = `bindings.${i}` as const;
      const b = watch(path);
      const inputs = nodes.find(node => node.nodeId === b.nodeId)?.inputKeys ?? [];
      const advanced = b.kind === "conditional" || b.kind === "repeat";
      return <div key={field.id} className={row}>
        <Choice label={"绑定方式 " + (i + 1)} value={b.kind} options={kinds} change={value => {
          const kind = value as typeof b.kind;
          const next = binding({ kind, nodeId: b.nodeId, inputName: b.inputName });
          if (kind === "fixed") next.extra = json({ value: "" });
          if (kind === "derived") next.extra = json({ operator: "resolveSeed", params: { source: "seed" } });
          bindings.update(i, next);
        }} />
        {!advanced && <>
          <Choice label={"目标节点 " + (i + 1)} value={b.nodeId} options={nodeOptions(nodes)}
            change={v => { setValue(`${path}.nodeId`, v, { shouldDirty: true }); setValue(`${path}.inputName`, ""); }} />
          <Choice label={"节点输入 " + (i + 1)} value={b.inputName} options={Object.fromEntries(inputs.map(key => [key, key]))}
            change={v => setValue(`${path}.inputName`, v, { shouldDirty: true })} />
        </>}
        {b.kind === "input" && <label className="col-span-2 grid gap-1 text-sm">输入来源 {i + 1}
          <Input list="comfySources" placeholder="prompt、custom.steps 或 ref.images[0]" required {...register(`${path}.source`)} /></label>}
        <Button size="sm" variant="ghost" onPress={() => bindings.remove(i)}>移除绑定</Button>
        {b.kind === "derived" && <div className="col-span-2">
          <Choice label="填入派生算子示例" value="" options={Object.fromEntries(DERIVED_OPERATOR_OPTIONS.map(op => [op.value, op.label]))}
            change={operator => setValue(`${path}.extra`, json({ operator, params: DERIVED_OPERATOR_OPTIONS.find(op => op.value === operator)?.defaultParams }), { shouldDirty: true })} />
        </div>}
        <details className="col-span-3 text-sm" open={b.kind !== "input"}>
          <summary className="cursor-pointer text-muted">{kinds[b.kind]}配置 JSON</summary>
          <TextArea rows={4} aria-label={"绑定配置 " + (i + 1)} className="w-full font-mono text-xs" {...register(`${path}.extra`)} />
        </details>
      </div>;
    })}
  </section>;
}

function nodeOptions(nodes: ReturnType<typeof parseComfyUiApiGraph>["nodes"]) {
  return Object.fromEntries(nodes.map(n => [n.nodeId, "#" + n.nodeId + " " + n.classType]));
}

export function Validation({ result }: { result: ComfyUiValidationResult }) {
  return <div className="grid gap-1 text-sm">
    {result.valid ? <span role="status" className="text-success">验证通过</span> : <span role="alert" className="text-danger">验证失败</span>}
    {[...result.errors, ...result.warnings ?? []].map((item, i) => <p key={i} className="wrap-anywhere">{item.path} · {item.message}</p>)}
  </div>;
}

export function Editor({ initial, instance, back }: { initial?: Workflow; instance: ComfyUiInstance; back: () => void }) {
  const { id: owner } = useUser();
  const [workflow, setWorkflow] = useState(initial);
  const savedValues = useMemo(() => draftValues(workflow), [workflow]);
  const form = useForm<Draft>({ defaultValues: savedValues });
  const { register, watch, setValue, handleSubmit, reset } = form;
  // React Hook Form 将空白数字框登记为 undefined。与保存值比较时忽略这些未填写的可选键。
  const isDirty = JSON.stringify(watch()) !== JSON.stringify(savedValues);
  const { pending, run, error } = useAction();
  const raw = watch("graph");
  const graph = useMemo(() => parseComfyUiApiGraph(raw), [raw]);
  const isPublished = !!workflow?.publishedVersionId;
  const save = handleSubmit((data, event) => run(async () => {
    const submitter = (event?.nativeEvent as SubmitEvent).submitter as HTMLButtonElement | null;
    const action = submitter?.value;
    const saved = await request<Workflow>({
      method: workflow ? "PUT" : "POST",
      url: base + (workflow ? workflowPath(workflow.id) : instancePath(instance.id) + "/workflows"),
      data: draftPayload(data, workflow),
    });
    setWorkflow(saved);
    reset(draftValues(saved));
    if (action !== "validate") return back();
    if (owner !== queryClient.getQueryData<AuthUser>(["session"])?.id) throw new Error("登录账号已变更，请重新打开设置");
    const result = await request<{ workflow: Workflow }>({
      method: "POST", url: base + workflowPath(saved.id) + "/validate", data: { revision: saved.revision },
    });
    setWorkflow(result.workflow);
    reset(draftValues(result.workflow));
  }));

  return <form onSubmit={save} className="grid min-w-0 gap-5">
    <Button variant="ghost" className="justify-self-start" isDisabled={pending}
      onPress={() => { if (!isDirty || window.confirm("放弃未保存的修改？")) back(); }}>← 返回工作流</Button>
    <div className="grid gap-6" inert={pending}>
      <div className="grid grid-cols-2 gap-4 items-end">
        <label className={caption}>工作流名称<Input required maxLength={128} {...register("name")} /></label>
        <label className={caption}>媒体模型 ID<Input required readOnly={isPublished} {...register("modelId")} /></label>
        {!workflow && instance.scope === "public" && instance.canEdit &&
          <Choice label="工作流范围" value={watch("scope")} options={{ personal: "个人工作流", public: "公共工作流" }}
            change={v => setValue("scope", v as Draft["scope"], { shouldDirty: true })} />}
        <Choice label="媒体类型" value={watch("mediaType")} options={{ image: "图片", video: "视频", audio: "音频" }}
          change={v => {
            const type = v as Draft["mediaType"];
            setValue("mediaType", type, { shouldDirty: true });
            setValue("mode", modes[type]);
            setValue("field", defaultOutputFieldForType(type));
          }} />
        <label className={caption}>生成模式<Input required maxLength={64} {...register("mode")} /></label>
        <label className={caption}>说明<Input {...register("description")} /></label>
      </div>
      <label className={caption}>ComfyUI API JSON
        <TextArea className="w-full font-mono text-xs" rows={6} placeholder="粘贴 ComfyUI 导出的 API 格式节点图" required {...register("graph")} />
      </label>
      {raw && <p className="text-xs text-muted">{graph.error || "已识别 " + graph.nodes.length + " 个 API 节点"}</p>}
      <div className="grid grid-cols-2 gap-4 items-end">
        <Choice label="输出节点" options={nodeOptions(graph.nodes)} value={watch("output") || graph.suggestedOutputNodeId}
          change={v => setValue("output", v, { shouldDirty: true })} />
        <label className={caption}>输出字段<Input required {...register("field")} /></label>
      </div>
      <details><summary className="cursor-pointer text-sm">通用参数 · 提示词、尺寸、时长与音色</summary>
        <TextArea aria-label="通用参数 JSON" className="w-full font-mono text-xs" rows={7} {...register("inputs")} /></details>
      <Parameters form={form} />
      <References form={form} />
      <Bindings form={form} nodes={graph.nodes} />
    </div>
    {!isDirty && workflow?.lastValidation && <Validation result={workflow.lastValidation} />}
    {error}
    <div className="sticky -bottom-9 flex justify-end gap-2 border-t border-border bg-surface py-4">
      <Button variant="ghost" type="submit" value="save" isDisabled={pending}>保存草稿</Button>
      <Button variant={!isDirty && workflow?.lastValidation?.valid ? "secondary" : "primary"} type="submit" value="validate" isDisabled={pending}>保存并验证</Button>
      {workflow?.canPublish && <Button isDisabled={pending || isDirty || !workflow.lastValidation?.valid}
        onPress={() => void run(async () => {
          await request({ url: base + workflowPath(workflow.id) + "/publish", method: "POST", data: { revision: workflow.revision } });
          back();
        })}>发布版本</Button>}
    </div>
  </form>;
}
