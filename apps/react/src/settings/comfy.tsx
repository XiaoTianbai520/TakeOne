import { Button, Input } from "@heroui/react";
import { Network, Plus } from "lucide-react";
import { useState } from "react";
import { useForm } from "react-hook-form";
import { z } from "zod";
import { buildComfyUiInstancePayload, formatAccessPolicySummary, getComfyUiStatusMeta,
  type ComfyUiAuthorizedEndpoint, type ComfyUiInstance as Instance, type ComfyUiInstanceFormState,
} from "../../../web/src/components/settings/panels/mediaModel/comfyUiApi";
import { errorText, request, useUser } from "../session";
import { base, Choice, instancePath, Remove, Toggle, useAction, useComfy } from "./comfyShared";
import { CancelTask, queueProgress } from "../comfyQueue";
import { formatTaskVersionBadge, type ComfyUiTaskItem } from "../../../web/src/components/settings/panels/mediaModel/comfyUiTaskApi";
import { Workflows } from "./comfyWorkflows";
import type { SettingsSection } from "./types";

function Endpoints({ back }: { back: () => void }) {
  const path = "/authorized-endpoints";
  const list = useComfy<ComfyUiAuthorizedEndpoint[]>(path);
  const { pending, run, error } = useAction();
  const { register, handleSubmit, reset } = useForm<{ endpointUrl: string; description: string }>();
  return <div className="grid gap-4">
    <Button variant="ghost" className="justify-self-start" onPress={back}>← 返回实例</Button>
    <p className="text-sm text-muted">授权后，所有创作者都可用该内网地址配置个人实例。仅添加可信的 ComfyUI 服务。</p>
    <form className="flex gap-2" onSubmit={handleSubmit(data => run(async () => {
      await request({ url: base + path, method: "POST", data });
      reset();
    }))}>
      <Input aria-label="内网地址" placeholder="http://主机:端口" required {...register("endpointUrl")} />
      <Input aria-label="地址备注" placeholder="备注" {...register("description")} />
      <Button type="submit" isDisabled={pending}>授权地址</Button>
    </form>
    {error}
    {list.error && <p role="alert">{errorText(list.error)}</p>}
    {list.data?.map(item => <div key={item.id} className="flex items-center justify-between gap-3">
      <p className="wrap-anywhere">{item.endpointOrigin} · {item.description}</p>
      <Remove path={path + "/" + encodeURIComponent(item.id)} disabled={pending} run={run}
        message={`取消对 ${item.endpointOrigin} 的授权？相关个人实例将无法访问该地址。`} />
    </div>)}
  </div>;
}

function InstanceForm({ instance, back }: { instance?: Instance; back: () => void }) {
  const admin = useUser().role === "admin";
  const { pending, run, error } = useAction();
  const { register, watch, setValue, handleSubmit } = useForm<ComfyUiInstanceFormState & { grants: string }>({
    defaultValues: {
      scope: instance?.scope ?? "personal", name: instance?.name ?? "", endpointUrl: instance?.endpointUrl ?? "",
      authType: instance?.authType ?? "none", username: instance?.authUsername ?? "", headerName: instance?.authHeaderName ?? "",
      token: "", password: "", headerValue: "", clearCredentials: false, enabled: instance?.enabled ?? true,
      accessPolicy: instance?.accessPolicy ?? "selected_creators", grants: instance?.grantedUserIds?.join(", ") ?? "",
    },
  });
  const { scope, authType, enabled, accessPolicy } = watch();
  const auth = { none: "无认证", bearer: "Bearer 令牌", basic: "Basic 认证", header: "自定义请求头" };
  return <form className="grid gap-5" onSubmit={handleSubmit(data => run(async () => {
    if (scope === "public" && accessPolicy === "selected_creators") {
      const ids = data.grants.trim().split(/[,，\s]+/);
      if (!z.array(z.string().regex(/^[1-9]\d*$/)).safeParse(ids).success ||
          !ids.every(id => Number.isSafeInteger(Number(id)))) throw new Error("请输入有效的创作者 ID");
      data.grantedUserIds = Array.from(new Set(ids.map(Number)));
    }
    if (instance?.hasCredentials && instance.endpointUrl !== data.endpointUrl.trim() && authType !== "none"
        && !({ bearer: data.token, basic: data.password, header: data.headerValue }[authType]).trim()) {
      throw new Error("更换地址需重新填写凭据，或选择无认证");
    }
    await request({
      method: instance ? "PUT" : "POST", url: base + (instance ? instancePath(instance.id) : "/instances"),
      data: buildComfyUiInstancePayload(data, !!instance, instance?.revision),
    });
    back();
  }))}>
    <h3 className="font-semibold">{instance ? "编辑实例" : "添加实例"}</h3>
    {admin && !instance && <Choice label="实例范围" value={scope} options={{ personal: "个人实例", public: "公共实例" }}
      change={value => setValue("scope", value as Instance["scope"])} />}
    <label className="grid gap-1 text-sm">实例名称<Input required {...register("name")} /></label>
    <label className="grid gap-1 text-sm">实例地址<Input required placeholder="http://主机:8188" {...register("endpointUrl")} /></label>
    {scope === "public" ? <div className="grid grid-cols-2 items-end gap-4">
      <Choice label="实例授权" value={accessPolicy} options={{ all_creators: "全部创作者", selected_creators: "指定创作者" }}
        change={value => setValue("accessPolicy", value as Instance["accessPolicy"])} />
      {accessPolicy === "selected_creators" && <label className="grid gap-1 text-sm">创作者 ID
        <Input required placeholder="多个 ID 用逗号分隔" {...register("grants")} /></label>}
    </div> : <p className="text-sm text-muted">仅本人可用。内网地址须先由系统管理员授权。</p>}
    <Choice label="认证方式" value={authType} options={auth} change={value => setValue("authType", value as Instance["authType"])} />
    {authType !== "none" && <div key={authType} className="flex gap-3">
      {authType === "basic" && <Input aria-label="用户名" required placeholder="用户名" {...register("username")} />}
      {authType === "header" && <Input aria-label="请求头名称" required placeholder="请求头名称" {...register("headerName")} />}
      <Input type="password" aria-label="实例凭据" autoComplete="new-password"
        placeholder={instance?.hasCredentials && authType === instance.authType ? "留空保留原凭据" : "请输入凭据"}
        {...register(authType === "header" ? "headerValue" : authType === "basic" ? "password" : "token")} />
    </div>}
    <Toggle label="启用实例" value={enabled} change={value => setValue("enabled", value)} />
    {error}
    <div className="flex gap-2"><Button type="submit" isDisabled={pending}>保存实例</Button>
      <Button variant="ghost" isDisabled={pending} onPress={back}>取消</Button></div>
  </form>;
}

export function InstanceTasks({ instanceId }: { instanceId: string }) {
  const tasks = useComfy<ComfyUiTaskItem[]>(instancePath(instanceId) + "/tasks", 3000);
  return <section aria-label="我的任务" className="grid gap-2 rounded-xl border border-border p-4 text-sm">
    <Button size="sm" variant="secondary" className="justify-self-end" isDisabled={tasks.isFetching}
      onPress={() => void tasks.refetch()}>刷新任务</Button>
    {tasks.isPending ? <p role="status">正在读取任务…</p> : tasks.error ? <p role="alert">{errorText(tasks.error)}</p> :
      !tasks.data.length ? <p className="text-muted">暂无近期任务</p> :
      tasks.data.map(task => <div key={task.id} className="flex justify-between gap-2">
        <span className="wrap-anywhere">{task.workflowName || task.modelId} · {formatTaskVersionBadge(task)}</span>
        <span className="ml-auto">{queueProgress(task)}{task.errorMessage && <span className="block text-xs text-muted">{task.errorMessage}</span>}</span>
        <CancelTask task={task} />
      </div>)}
  </section>;
}

function Instances() {
  const admin = useUser().role === "admin";
  const list = useComfy<Instance[]>("/instances");
  const { pending, run, error } = useAction();
  const [view, setView] = useState<"list" | "add" | "endpoints" | Instance>("list");
  const [queue, showQueue] = useState("");
  const [selected, manage] = useState("");
  const current = list.data?.find(item => item.id === selected);
  const back = () => setView("list");
  if (current && !list.error) return <Workflows instance={current} back={() => manage("")} />;
  if (view === "endpoints" && admin) return <Endpoints back={back} />;
  if (view === "add" || typeof view === "object") return <InstanceForm instance={view === "add" ? undefined : view} back={back} />;
  return <div className="grid gap-4">
    <div className="flex gap-2">
      <Button onPress={() => setView("add")}><Plus size={16} />添加实例</Button>
      {admin && <Button variant="secondary" onPress={() => setView("endpoints")}>授权内网地址</Button>}
    </div>
    {error}
    {list.isPending ? <p role="status">正在读取实例…</p> : list.error ? <p role="alert">{errorText(list.error)}</p> :
      list.data.length === 0 ? <p className="text-sm text-muted">暂无可用实例。可以添加个人实例，或联系管理员申请授权。</p> :
      list.data.map(item => <article key={item.id} aria-label={item.name} className="grid gap-2 border-t border-border pt-4">
        <div className="flex justify-between gap-3">
          <h3 className="font-semibold wrap-anywhere">{item.name}</h3>
          <span className="shrink-0 text-sm">{item.enabled ? getComfyUiStatusMeta(item.lastCheckStatus).label : "已停用"}</span>
        </div>
        <p className="text-xs wrap-anywhere text-muted">{item.scope === "public" ? "公共" : "个人"} · {formatAccessPolicySummary(item)} · {item.endpointUrl}</p>
        {item.lastCheckMessage && <p className="text-sm wrap-anywhere">{item.lastCheckMessage}</p>}
        <div className="flex gap-2">
          <Button size="sm" onPress={() => manage(item.id)}>管理工作流</Button>
          <Button size="sm" variant="secondary" isDisabled={pending}
            onPress={() => void run(() => request<void>({ method: "POST", url: base + instancePath(item.id) + "/test" }))}>测试连接</Button>
          <Button size="sm" variant="secondary" aria-expanded={queue === item.id}
            onPress={() => showQueue(queue === item.id ? "" : item.id)}>我的任务</Button>
          {item.canEdit && <Button size="sm" variant="ghost" isDisabled={pending} onPress={() => setView(item)}>编辑实例</Button>}
          {item.canDelete && <Remove path={instancePath(item.id)} disabled={pending} run={run}
            message={`确定删除实例「${item.name}」及其工作流？此操作无法撤销。`} />}
        </div>
        {queue === item.id && <InstanceTasks instanceId={item.id} />}
      </article>)}
  </div>;
}

export const comfySections: SettingsSection[] = [{ id: "comfy", label: "ComfyUI", icon: Network, component: Instances }];
