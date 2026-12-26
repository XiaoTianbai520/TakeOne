import { Button, Checkbox, Input, ListBox, Select } from "@heroui/react";
import { useQuery } from "@tanstack/react-query";
import { useContext, useEffect, useRef, useState } from "react";
import { EditorContext } from "../canvas/editor";
import { errorText, queryClient, request, useUser, type AuthUser } from "../session";
import type { Assistant, ModelChoice, Thread } from "./runtime";

const api = "/api/agent/tasks";
const kinds = ["image", "video", "audio"] as const;
type Kind = typeof kinds[number];
const labels = { image: "图片", video: "视频", audio: "音频" };
const states = {
  planned: "待处理", running: "生成中", paused: "已暂停", cancelled: "已取消", failed: "失败", completed: "已完成",
};
type Step = {
  nodeId: string; mediaType: Kind; status: keyof typeof states; modelLabel: string;
  used: number; quantity: number; awaitingQuota: boolean; files: string[]; reason: string;
};
type Task = {
  id: string; path: string; prompt: string; status: "running" | "paused" | "stopped" | "completed" | "failed";
  limits: Record<Kind, number | "unlimited">; steps: Step[]; actions: { status: string }[]; summary: string;
};

function active(task: Task) {
  return task.status === "running" || task.steps.some(step => step.status === "running");
}

function historyKey(owner: number, projectId: number) {
  return ["autonomousTasks", owner, projectId];
}

// 收起面板后仍同步画布。只读任务列表，组件卸载绝不向服务端发取消或重发请求。
export function useAutonomousTasks(projectId: number, expanded: boolean) {
  const { id } = useUser();
  const editor = useContext(EditorContext);
  const query = useQuery({
    queryKey: historyKey(id, projectId),
    queryFn: ({ signal }) => request<Task[]>({ url: api, signal, params: { projectId } }),
    refetchInterval: query => query.state.data?.some(active) ? 1100 : expanded ? 15000 : false,
  });
  const activity = query.data?.filter(t => t.path === editor?.path && (t.steps.length || t.actions.length))
    .map(t => t.id + t.actions.length + t.steps.map(s => s.status).join()).join();
  useEffect(() => {
    if (activity && editor) void editor.refreshIfSaved();
  }, [activity, editor]);
  return query;
}

export type TaskQuery = ReturnType<typeof useAutonomousTasks>;

function Extend({ projectId, task, refresh }: { projectId: number; task: Task; refresh: () => Promise<unknown> }) {
  const options = kinds.filter(k => task.limits[k] !== "unlimited" && task.limits[k] !== 2147483647);
  const [kind, select] = useState<Kind>();
  const [amount, set] = useState("");
  const [sending, busy] = useState(false);
  const [problem, report] = useState("");
  const retry = useRef<{ mediaType: Kind; amount: number; idempotencyKey: string } | undefined>(undefined);
  if (!options.length) return null;
  const preferred = kind ?? task.steps.find(step => step.awaitingQuota)?.mediaType;
  const mediaType = preferred && options.includes(preferred) ? preferred : options[0]!;
  const max = 2147483647 - Number(task.limits[mediaType]);
  const valid = /^\d+$/.test(amount) && Number(amount) > 0 && Number(amount) <= max;
  async function extend() {
    if (!valid || sending) return;
    if (retry.current?.mediaType !== mediaType || retry.current.amount !== Number(amount)) {
      retry.current = { mediaType, amount: Number(amount), idempotencyKey: crypto.randomUUID() };
    }
    busy(true);
    report("");
    try {
      await request({ url: api + "/" + task.id + "/extend", method: "POST", data: { projectId, ...retry.current } });
      retry.current = undefined;
      set("");
    } catch (ex) {
      report(errorText(ex));
    } finally {
      await refresh();
      busy(false);
    }
  }
  return <>
    <fieldset disabled={sending} className="my-2 flex min-w-0 items-center gap-2 text-xs">
      <Select aria-label="追加类型" isDisabled={sending} value={mediaType} onChange={key => select(key as Kind)}>
        <Select.Trigger><Select.Value /><Select.Indicator /></Select.Trigger>
        <Select.Popover><ListBox>
          {options.map(k => <ListBox.Item key={k} id={k} textValue={labels[k]}>{labels[k]}</ListBox.Item>)}
        </ListBox></Select.Popover>
      </Select>
      <Input aria-label="追加次数" type="number" min="1" max={max} step="1" value={amount} placeholder="次数"
        className="min-w-0 flex-1" onChange={event => set(event.target.value)} />
      <Button size="sm" variant="secondary" isDisabled={sending || !valid} onPress={() => void extend()}>追加并继续</Button>
    </fieldset>
    {problem && <p role="alert" className="text-danger">{problem}</p>}
  </>;
}

export function TaskProgress({ projectId, tasks }: { projectId: number; tasks: TaskQuery }) {
  const { data, refetch, error } = tasks;
  const [problem, setProblem] = useState("");
  async function stop(id: string) {
    setProblem("");
    try {
      await request({ url: api + "/" + id + "/stop", method: "POST", params: { projectId } });
      await refetch();
    } catch (ex) {
      setProblem(errorText(ex));
    }
  }
  if (!data?.length && !error) return null;
  return <section aria-label="自主任务" className="max-h-[32vh] shrink-0 space-y-2 overflow-auto border-b border-border p-3 text-sm">
    {(problem || error) && <p role="alert" className="text-danger">{problem || errorText(error)}
      <Button size="sm" variant="ghost" onPress={() => void refetch()}>刷新进度</Button></p>}
    {data?.map((task, index) => <details key={task.id} open={!index || active(task)} className="rounded-xl bg-default/60 p-3">
      <summary className="cursor-pointer truncate font-medium" title={task.prompt}>
        {{ running: "自主创作中", paused: "等待追加", stopped: "已停止", failed: "任务失败", completed: "任务结束" }[task.status]} · {task.prompt}
      </summary>
      <p className="my-1 truncate text-xs text-muted">{task.path} · 已完成 {task.steps.filter(s => s.status === "completed").length}/{task.steps.length}</p>
      <div className="mb-1 flex flex-wrap gap-x-3 text-xs">{kinds.map(kind => <span key={kind}>{labels[kind]} {task.steps
        .reduce((sum, step) => sum + (step.mediaType === kind ? step.used : 0), 0)}/{task.limits[kind] === "unlimited" ? "不限" : task.limits[kind]}</span>)}</div>
      {(task.status === "running" || task.status === "paused") && <>
        <Extend projectId={projectId} task={task} refresh={refetch} />
        <Button size="sm" variant="secondary" onPress={() => void stop(task.id)}>停止自主任务</Button>
      </>}
      {task.status === "stopped" && active(task) && <p>在途请求仍在处理，等待实际结果</p>}
      <ol>{task.steps.map((step, i) => <li key={step.nodeId} className="mt-2 wrap-anywhere text-xs">
        {i + 1}. {labels[step.mediaType]} · {step.modelLabel} · {states[step.status]}
        {step.awaitingQuota && <span> · 需 {step.quantity} 次</span>}
        {step.reason && <p>{step.reason}</p>}
        {step.files.map((file, n) => <a key={file} className="ml-2 underline" target="_blank" rel="noreferrer"
          href={"/api/workspaces/files/read?" + new URLSearchParams({ projectId: String(projectId), path: file })}>产物 {n + 1}</a>)}
      </li>)}</ol>
      {task.summary && <p className="mt-2 whitespace-pre-wrap wrap-anywhere">{task.summary}</p>}
    </details>)}
  </section>;
}

export function useAuthorization(assistant: Assistant, thread: Thread, model?: ModelChoice) {
  const editor = useContext(EditorContext);
  const { id } = useUser();
  const [limits, set] = useState<Record<Kind, string>>();
  const [sending, setSending] = useState(false);
  const retry = useRef<{ key: string; body: string } | undefined>(undefined);
  const pending = useRef(false);
  const valid = limits && kinds.every(kind => limits[kind] === "unlimited" ||
    (/^\d+$/.test(limits[kind]) && Number(limits[kind]) <= 2147483647));
  const disabled = sending || !editor || !valid || !model || !thread.draft?.trim();
  async function start() {
    if (disabled || pending.current) return;
    pending.current = true;
    setSending(true);
    const file = thread.file;
    try {
      if (!await editor.flush() || queryClient.getQueryData<AuthUser>(["session"])?.id !== id) {
        throw new Error("请先保存当前画布并核对账号");
      }
      const data = { projectId: assistant.projectId, path: editor.path, revision: editor.revision(),
        prompt: thread.draft, searchGrant: thread.searchGrant, providerId: model.providerId, modelId: model.modelId,
        thinkingLevel: thread.thinkingLevel, sessionFile: file || undefined,
        limits: Object.fromEntries(kinds.map(k => [k, limits[k] === "unlimited" ? "unlimited" : Number(limits[k])])) };
      const body = JSON.stringify(data);
      if (retry.current?.body !== body) retry.current = { body, key: crypto.randomUUID() };
      await request({ url: api, method: "POST", data: { ...data, idempotencyKey: retry.current.key } });
      retry.current = undefined;
      set(undefined);
      assistant.update(file, { problem: "", searchGrant: undefined, ...(assistant.store.getState().threads[file]?.draft === thread.draft ? { draft: "" } : {}) });
    } catch (ex) {
      assistant.update(file, { problem: errorText(ex) });
    } finally {
      pending.current = false;
      setSending(false);
      void queryClient.invalidateQueries({ queryKey: historyKey(id, assistant.projectId) });
    }
  }
  return {
    enabled: !!limits,
    toggle: <Button size="sm" variant="ghost" aria-pressed={!!limits} isDisabled={sending || !editor || thread.running || !!thread.enclosures?.length}
      onPress={() => set(limits ? undefined : { image: "0", video: "0", audio: "0" })}>
      {limits ? "返回普通模式" : "自主模式"}
    </Button>,
    controls: limits && <fieldset disabled={sending} className="mb-2 rounded-xl border border-border p-3 text-xs">
      <legend className="px-1 font-medium">仅授权本次任务</legend>
      {kinds.map(kind => <div className="mb-1 flex items-center gap-3" key={kind}>
        {labels[kind]}
        <Input aria-label={labels[kind] + "次数"} type="number" min="0" step="1" max="2147483647" disabled={limits[kind] === "unlimited"}
          className="min-w-0 flex-1"
          value={limits[kind] === "unlimited" ? "" : limits[kind]} onChange={e => set({ ...limits, [kind]: e.target.value })} />
        <Checkbox aria-label={labels[kind] + "不限"} isDisabled={sending} isSelected={limits[kind] === "unlimited"}
          onChange={checked => set({ ...limits, [kind]: checked ? "unlimited" : "0" })}>
          <Checkbox.Content><Checkbox.Control><Checkbox.Indicator /></Checkbox.Control><span>不限</span></Checkbox.Content>
        </Checkbox>
      </div>)}
      <p className="mt-2 text-muted">关页后继续执行。0 表示不生成，次数按请求的产物数量计算，费用因模型和参数而异。</p>
    </fieldset>,
    launch: <Button size="sm" isDisabled={disabled} onPress={() => void start()}>启动自主任务</Button>,
  };
}
