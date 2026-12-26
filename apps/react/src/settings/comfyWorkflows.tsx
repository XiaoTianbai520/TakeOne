import { Button } from "@heroui/react";
import { useState } from "react";
import type { ComfyUiInstance } from "../../../web/src/components/settings/panels/mediaModel/comfyUiApi";
import type { ComfyUiPresetCatalog, ComfyUiPresetInstallResult } from "../../../web/src/components/settings/panels/mediaModel/comfyUiPresetApi";
import { getMediaTypeLabel, type ComfyUiWorkflow as Workflow, type ComfyUiWorkflowVersion } from "../../../web/src/components/settings/panels/mediaModel/comfyUiWorkflowApi";
import { errorText, request } from "../session";
import { canOpenDraft } from "./comfyDraft";
import { Editor, Validation } from "./comfyEditor";
import { base, Choice, instancePath, Remove, useAction, useComfy, workflowPath } from "./comfyShared";

function Presets({ instance, back }: { instance: ComfyUiInstance; back: () => void }) {
  const catalog = useComfy<ComfyUiPresetCatalog>("/presets");
  const [scope, change] = useState("personal");
  const { run, pending, error } = useAction();
  return <div className="grid gap-4">
    <Button variant="ghost" className="justify-self-start" onPress={back}>← 返回工作流</Button>
    {instance.scope === "public" && instance.canEdit && <Choice label="安装范围" value={scope}
      options={{ personal: "个人工作流", public: "公共工作流" }} change={change} />}
    <p className="text-sm text-muted">安装后请在草稿中检查参数，再验证和发布。</p>
    {error}
    {catalog.error && <p role="alert">{errorText(catalog.error)}</p>}
    {catalog.data?.presets.map(item => <div key={item.presetId} className="flex items-center justify-between gap-4">
      <div><h4>{item.name}</h4><p className="text-xs text-muted">{item.description}</p></div>
      <Button size="sm" isDisabled={pending} onPress={() => void run(async () => {
        await request<ComfyUiPresetInstallResult>({ method: "POST",
          url: base + instancePath(instance.id) + "/presets/" + encodeURIComponent(item.presetId) + "/install",
          data: { scope, autoPublish: false },
        });
        back();
      })}>安装预设</Button>
    </div>)}
  </div>;
}

function Versions({ id }: { id: string }) {
  const versions = useComfy<ComfyUiWorkflowVersion[]>(workflowPath(id) + "/versions");
  return <div className="text-sm">
    {versions.error && <p role="alert">{errorText(versions.error)}</p>}
    {versions.data?.map(item => <p key={item.id}>v{item.versionNumber} · {item.generationMode} · {item.createdAt && new Date(item.createdAt).toLocaleString()}</p>)}
  </div>;
}

export function Workflows({ instance, back }: { instance: ComfyUiInstance; back: () => void }) {
  const list = useComfy<Workflow[]>(instancePath(instance.id) + "/workflows");
  const [edit, setEdit] = useState<Workflow | "new" | "presets">();
  const [versions, show] = useState("");
  const { pending, run, error } = useAction();
  const close = () => setEdit(undefined);
  if (list.error) return <div><Button onPress={back}>返回实例</Button><p role="alert">{errorText(list.error)}</p></div>;
  if (edit === "presets") return <Presets instance={instance} back={close} />;
  if (edit && edit !== "new" && !canOpenDraft(edit)) return <div>
    <Button variant="ghost" onPress={close}>← 返回工作流</Button>
    <p role="alert">草稿不符合当前格式，请重新导入 ComfyUI API JSON 并检查参数、绑定及输出。</p>
  </div>;
  if (edit) return <Editor initial={edit === "new" ? undefined : edit} instance={instance} back={close} />;
  return <div className="grid gap-4">
    <Button variant="ghost" className="justify-self-start" onPress={back}>← 返回实例</Button>
    <h3 className="font-semibold">{instance.name} · 工作流</h3>
    <div className="flex gap-2">
      <Button onPress={() => setEdit("new")}>导入 ComfyUI API JSON</Button>
      <Button variant="secondary" onPress={() => setEdit("presets")}>内置预设</Button>
    </div>
    {error}
    {list.isPending ? <p role="status">正在读取工作流…</p> : list.data.length === 0 ?
      <p className="text-sm text-muted">尚无工作流。发布后可在模型列表中启用。</p> :
      list.data.map(item => {
        const path = workflowPath(item.id);
        return <article key={item.id} aria-label={item.name} className="grid gap-2 border-t border-border pt-4">
          <div className="flex justify-between gap-3"><h4 className="font-medium wrap-anywhere">{item.name}</h4>
            <span className="shrink-0 text-sm">{item.publishedVersionId ? "已发布 v" + item.publishedVersionNumber : "草稿"}</span></div>
          <p className="text-xs wrap-anywhere text-muted">{item.scope === "public" ? "公共" : "个人"} · {item.modelId} · {getMediaTypeLabel(item.mediaType)}
            {item.canEdit && item.hasUnpublishedChanges && " · 有未发布更改"}</p>
          {item.canEdit && item.lastValidation && <Validation result={item.lastValidation} />}
          <div className="flex flex-wrap gap-2">
            {item.canEdit && <Button variant="secondary" size="sm" isDisabled={pending} onPress={() => setEdit(item)}>编辑草稿</Button>}
            {item.canToggleEnabled && <Button variant="secondary" size="sm" isDisabled={pending}
              onPress={() => void run(() => request<void>({ method: "PUT", url: base + path + "/enabled", data: { enabled: !item.enabled } }))}>
              {item.enabled ? "停用" : "启用"}</Button>}
            {item.canCopy && <Button variant="ghost" size="sm" isDisabled={pending}
              onPress={() => void run(() => request<void>({ method: "POST", url: base + path + "/copy", data: {} }))}>复制到个人</Button>}
            {item.publishedVersionId && <Button variant="ghost" size="sm"
              onPress={() => show(versions === item.id ? "" : item.id)}>版本记录</Button>}
            {item.canDelete && <Remove path={path} disabled={pending} run={run}
              message={`确定删除「${item.name}」和所有发布版本？该模型将无法继续使用。`} />}
          </div>
          {item.id === versions && <Versions id={item.id} />}
        </article>;
      })}
  </div>;
}
