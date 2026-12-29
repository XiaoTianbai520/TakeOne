import { prepareAttachments, type Enclosure } from "./attachments";
import axios from "axios";
import { createStore } from "zustand";
import type {
  AgentApprovalDecision,
  AgentApprovalMode,
  AgentAttachment,
  AgentConversation,
  AgentEvent,
  AgentHistory,
  AgentMention,
} from "@/lib/agentTypes";
import { errorText, queryClient, request, setSession, type AuthUser } from "../session";
import { events, receive } from "./stream";
import type { CanvasEditor } from "../canvas/editor";
import type { SearchGrant } from "../settings/search";
import { canvasCall } from "./canvas";

export type ModelChoice = { providerId: string; modelId: string; thinkingLevel?: string };
export type Submission = ModelChoice & {
  prompt: string;
  enclosures?: Enclosure[];
  attachments?: AgentAttachment[];
  mentions?: AgentMention[];
  approvalMode?: AgentApprovalMode;
  operation?: "execute" | "arrange";
};
export type Thread = AgentConversation & {
  draft?: string;
  enclosures?: Enclosure[];
  preparing?: boolean;
  searchGrant?: SearchGrant;
  problem?: string;
  recovering?: string;
  switchingMode?: boolean;
  runId?: string;
};
type ActiveRun = {
  controller: AbortController;
  runId?: string;
  stopped: boolean;
  stopSent?: boolean;
};
type State = {
  active: string;
  threads: Record<string, Thread>;
  history: AgentHistory[];
  answers: Record<string, { busy?: boolean; result?: string; error?: string }>;
  busy: boolean;
  error: string;
};

const decisionLabels: Record<AgentApprovalDecision, string> = {
  approve: "已确认生成",
  reject: "已拒绝",
  cancel: "已取消",
  skip: "已跳过",
};

export function normalizeApprovalMode(mode?: string): AgentApprovalMode {
  return mode === "autonomous" ? "autonomous" : "required";
}

// 每个项目实例只拥有自己的流。选中项和正在读取的流相互独立，切换画布或收起面板都不结束请求。
export function createAssistant(userId: number, projectId: number, current?: () => CanvasEditor | null) {
  const owner = new AbortController();
  const { signal } = owner;
  const key = "takeOne.chat." + userId + "." + projectId;
  let preparing: AbortController | undefined;
  const running = new Map<string, ActiveRun>();
  const store = createStore<State>(() => ({
    active: "",
    answers: {},
    threads: { "": { file: "", name: "新对话", messages: [], approvalMode: "required" } },
    history: [],
    busy: false,
    error: "",
  }));
  const { getState, setState } = store;
  const thread = (file: string) => getState().threads[file];

  function mainSessionOf(file?: string) {
    const target = file ?? getState().active;
    return thread(target)?.parentFile || target;
  }

  function checkOwner() {
    signal.throwIfAborted();
    if (queryClient.getQueryData<AuthUser>(["session"])?.id !== userId) throw new Error("登录账号已变更，请重新打开项目");
  }

  function update(file: string, patch: Partial<Thread>) {
    if (!signal.aborted) setState(({ threads }) => ({ threads: { ...threads, [file]: { ...threads[file], ...patch } } }));
  }

  async function history() {
    checkOwner();
    const items = await queryClient.fetchQuery({
      queryKey: ["assistantHistory", userId, projectId], gcTime: 0,
      queryFn: () => request<AgentHistory[]>({ url: "/api/agent/list", params: { projectId }, signal }),
    });
    checkOwner();
    setState({ history: items.map(item => ({ ...item, approvalMode: normalizeApprovalMode(item.approvalMode) })) });
    return items;
  }

  function detail(file?: string) {
    checkOwner();
    return request<AgentConversation>(file
      ? { url: "/api/agent/get", params: { projectId, sessionFile: file }, signal }
      : { method: "POST", url: "/api/agent/create", data: { projectId }, signal });
  }

  const pending = new Map<string, ReturnType<typeof setTimeout>>();
  // 断流或停止后只读会话详情，绝不重新 POST 或把 EOF 当作成功。
  async function recover(file: string, expectedCount: number, attempt = 0, stopped = false) {
    pending.delete(file);
    let delay = 900;
    try {
      const saved = await detail(file);
      checkOwner();
      if (!saved.running) {
        const missing = !stopped && (saved.messages.length <= expectedCount || saved.messages.at(-1)?.role === "user");
        update(file, {
          ...saved,
          approvalMode: normalizeApprovalMode(saved.approvalMode),
          runId: undefined,
          recovering: "",
          problem: missing ? "连接已中断，未找到完整回复，请核对历史后再发送。" : "",
        });
        if (stopped) {
          const editor = current?.();
          if (editor) void editor.refreshIfSaved();
        }
        return;
      }
      update(file, {
        running: true,
        approvalMode: normalizeApprovalMode(saved.approvalMode),
        recovering: stopped ? "正在停止…" : "等待回复完成…",
      });
    } catch (reason) {
      if (signal.aborted) return;
      if (axios.isAxiosError(reason) && [401, 403, 404].includes(reason.response?.status ?? 0)) {
        update(file, { messages: [], running: false, runId: undefined, problem: errorText(reason), recovering: "" });
        return;
      }
      delay = Math.min(8000, 900 * (attempt + 1));
      update(file, { recovering: "网络中断，正在恢复…" });
    }
    pending.set(file, setTimeout(() => void recover(file, expectedCount, attempt + 1, stopped), delay));
  }

  async function select(file?: string) {
    if (getState().busy || preparing) return;
    setState({ busy: true, error: "" });
    try {
      const live = file && thread(file)?.running;
      const loaded = file && live ? thread(file) : await detail(file);
      checkOwner();
      const normalized: Thread = {
        ...loaded,
        approvalMode: normalizeApprovalMode(loaded.approvalMode),
      };
      update(normalized.file, normalized);
      if (!file) update("", { approvalMode: "required" });
      if (!live && normalized.running) {
        update(normalized.file, { recovering: "等待回复完成…" });
        void recover(normalized.file, 0);
      }
      sessionStorage.setItem(key, normalized.parentFile || normalized.file);
      setState({ active: normalized.file });
      return normalized.file;
    } catch (reason) {
      setState({ error: errorText(reason) });
    } finally {
      setState({ busy: false });
    }
  }

  async function start() {
    setState({ busy: true, error: "" });
    try {
      const items = await history();
      const remembered = sessionStorage.getItem(key);
      const file = items.find(item => item.file === remembered)?.file ?? items[0]?.file;
      setState({ busy: false });
      if (file) await select(file);
    } catch (reason) {
      setState({ busy: false, error: errorText(reason) });
    }
  }

  // 切换审批模式只更新本对话设置，绝不发起生成、不消费待确认卡、不改变已提交任务状态。
  async function setApprovalMode(file: string, approvalMode: AgentApprovalMode) {
    const mainFile = mainSessionOf(file);
    const target = thread(mainFile);
    const previous = normalizeApprovalMode(target?.approvalMode);
    if (previous === approvalMode || target?.switchingMode) return;
    if (!mainFile) {
      update("", { approvalMode, problem: "" });
      return;
    }
    update(mainFile, { switchingMode: true, problem: "" });
    try {
      checkOwner();
      const result = await request<{ approvalMode: AgentApprovalMode }>({
        method: "PATCH",
        url: "/api/agent/approval-mode",
        data: { projectId, sessionFile: mainFile, approvalMode },
        signal,
      });
      checkOwner();
      const confirmed = normalizeApprovalMode(result?.approvalMode ?? approvalMode);
      update(mainFile, { approvalMode: confirmed, switchingMode: false });
      setState(state => ({
        history: state.history.map(item => item.file === mainFile ? { ...item, approvalMode: confirmed } : item),
      }));
    } catch (reason) {
      update(mainFile, { approvalMode: previous, switchingMode: false, problem: errorText(reason) });
    }
  }

  async function stopRun(sessionFile: string, runId: string) {
    const entry = running.get(sessionFile);
    if (entry?.stopSent) return;
    if (entry) entry.stopSent = true;
    try {
      checkOwner();
      await request<{ stopped: boolean }>({
        method: "POST",
        url: "/api/agent/stop",
        data: { projectId, sessionFile, runId },
        signal,
      });
    } catch {
      // 中止本地流并进入只读恢复即可，不因网络抖动抛出未捕获异常。
    }
  }

  // 离开或关闭页面时通知服务端停止当前活跃运行，不再推进后续步骤。
  function handlePageHide() {
    for (const [sessionFile, entry] of running.entries()) {
      entry.stopped = true;
      if (entry.runId && !entry.stopSent) {
        entry.stopSent = true;
        void fetch("/api/agent/stop", {
          method: "POST",
          keepalive: true,
          headers: { "Content-Type": "application/json", "x-takeone-workspace": "1" },
          body: JSON.stringify({ projectId, sessionFile, runId: entry.runId }),
        }).catch(() => undefined);
      }
      entry.controller.abort();
    }
  }

  if (typeof globalThis.addEventListener === "function") {
    globalThis.addEventListener("pagehide", handlePageHide);
  }

  // 子助手复用父流，不为其另开推理请求。不同对话可拥有相同的 blockId。
  function deliver(file: string, event: AgentEvent) {
    if (event.type === "subAgentEvent") {
      if (thread(event.file)?.parentFile === file) deliver(event.file, event.event);
      return;
    }
    if (event.type === "subAgent" && event.agent.parentFile === file) {
      const child = event.agent;
      if (child.status === "running" && !thread(child.file)) {
        update(child.file, { file: child.file, name: child.name, parentFile: file, running: true, messages: [] });
      } else if (thread(child.file) && child.status !== "running") {
        update(child.file, receive(thread(child.file), { type: "done" }));
      }
    }
    if (event.type === "done") {
      for (const child of thread(file).subAgents ?? []) {
        if (thread(child.file)?.running && thread(child.file).parentFile === file) deliver(child.file, event);
      }
    }
    update(file, receive(thread(file), event));
  }

  function switchRelated(file: string) {
    if (preparing) return;
    if (thread(file)) setState({ active: file });
    else void select(file);
  }

  async function send(input: Submission) {
    const { active, busy } = getState();
    if (busy || preparing || thread(active).running || thread(active).parentFile) return;
    const editor = current?.();
    const searchGrant = thread(active).searchGrant;
    const requestedMode = input.approvalMode ?? normalizeApprovalMode(thread(active).approvalMode);
    const { prompt, providerId, modelId, thinkingLevel, enclosures } = input;
    // 和 ConversationPolicy.PLAN_ONLY 同步，只识别本次用户原文，服务端仍须独立核对授权。
    const planOnly = /(?:只|仅)(?:做|需|要|进行)?(?:编排|排版|改|调整|修改|编辑|写)|arrange only/i.test(prompt);
    const operation = planOnly ? "arrange" : input.operation;
    const choice = { providerId, modelId, thinkingLevel };
    const draft = { ...choice, draft: prompt, enclosures };
    let { mentions, attachments } = input;
    if (enclosures?.length) {
      preparing = new AbortController();
      const uploadSignal = AbortSignal.any([signal, preparing.signal]);
      update(active, { ...draft, preparing: true, problem: "" });
      try {
        checkOwner();
        if (!editor) throw new Error("请先打开画布");
        const prepared = await prepareAttachments(editor.files, enclosures, uploadSignal, uploaded => {
          // 只在当前草稿内复用已成功上传的私人文档，避免后续附件取消时重复上传。
          draft.enclosures = draft.enclosures?.map(item => item.key === uploaded.key ? uploaded : item);
        });
        uploadSignal.throwIfAborted();
        checkOwner();
        attachments = [...(attachments ?? []), ...prepared.attachments];
        mentions = [...(mentions ?? []), ...prepared.mentions];
      } catch (reason) {
        update(active, { enclosures: draft.enclosures, problem: uploadSignal.aborted ? "附件发送已取消" : errorText(reason) });
        return;
      } finally {
        preparing = undefined;
        update(active, { preparing: false });
      }
    }
    const file = active || await select();
    if (!file) update(active, draft);
    if (!file || signal.aborted) return;
    update(active, { searchGrant: undefined, draft: "", enclosures: undefined });
    const controller = new AbortController();
    const streamSignal = AbortSignal.any([signal, controller.signal]);
    const runEntry: ActiveRun = { controller, stopped: false };
    running.set(file, runEntry);
    const original = thread(file);
    update(file, {
      ...choice,
      approvalMode: requestedMode,
      runId: undefined,
      draft: "",
      enclosures: undefined,
      running: true,
      problem: "",
      messages: [...original.messages, { id: crypto.randomUUID(), role: "user", content: prompt, attachments, mentions }],
    });
    try {
      checkOwner();
      const response = await fetch("/api/agent", {
        method: "POST", signal: streamSignal,
        headers: { "Content-Type": "application/json", "x-takeone-workspace": "1" },
        body: JSON.stringify({
          ...choice,
          prompt,
          searchGrant,
          attachments,
          mentions,
          sessionFile: file,
          projectId,
          approvalMode: requestedMode,
          ...(operation ? { operation } : {}),
          canvas: editor ? { id: editor.path } : undefined,
        }),
      });
      if (response.status === 401) setSession(null);
      if (!response.ok) {
        const body = await response.json().catch(() => null);
        update(file, {
          ...original,
          ...draft,
          draft: thread(file).draft || prompt,
          running: false,
          runId: undefined,
          problem: body?.message || "请求失败（" + response.status + "）",
        });
        return;
      }
      // 短时合并连续文本帧，避免逐 token 重绘整篇 Markdown，工具与终态立刻刷新。
      let queued: Extract<AgentEvent, { type: "text" | "thinking" }> | undefined;
      let timer: ReturnType<typeof setTimeout> | undefined;
      function flush() {
        clearTimeout(timer);
        if (queued && !signal.aborted) deliver(original.file, queued);
        queued = undefined;
      }
      try {
        for await (const event of events(response, streamSignal)) {
          checkOwner();
          if (event.type === "session") {
            if (event.runId) {
              runEntry.runId = event.runId;
              update(file, {
                runId: event.runId,
                ...(event.approvalMode ? { approvalMode: normalizeApprovalMode(event.approvalMode) } : {}),
              });
              if (runEntry.stopped) void stopRun(file, event.runId);
            } else if (event.approvalMode) {
              update(file, { approvalMode: normalizeApprovalMode(event.approvalMode) });
            }
            continue;
          }
          let nested: AgentEvent = event;
          while (nested.type === "subAgentEvent") nested = nested.event;
          if (nested.type === "canvasCall" && editor) {
            flush();
            await canvasCall(editor, userId, nested, streamSignal);
            continue;
          }
          if ((event.type === "text" || event.type === "thinking") && !event.done && event.delta) {
            if (queued && queued.blockId === event.blockId && queued.type === event.type) {
              queued.delta = (queued.delta ?? "") + event.delta;
            } else {
              flush();
              queued = event;
              timer = setTimeout(flush, 40);
            }
          } else {
            flush();
            deliver(file, event);
          }
        }
      } finally {
        flush();
      }
      update(file, { runId: undefined });
      deliver(file, { type: "done" });
    } catch {
      if (signal.aborted) return;
      const stopped = runEntry.stopped || controller.signal.aborted;
      update(file, { runId: undefined, recovering: stopped ? "正在停止…" : "正在恢复…" });
      await recover(file, original.messages.length, 0, stopped);
    } finally {
      running.delete(file);
    }
  }

  async function answer(callId: string, input: { answer?: string; values?: Record<string, unknown>; cancelled?: boolean; skipped?: boolean }) {
    const previous = getState().answers[callId];
    if (previous?.busy || previous?.result) return;
    const mark = (status: State["answers"][string]) => setState(({ answers }) => ({ answers: { ...answers, [callId]: status } }));
    mark({ busy: true });
    try {
      checkOwner();
      const reply = await request<{ answer: string } | null>({
        method: "POST", url: "/api/agent/answer", data: { ...input, projectId, callId }, signal,
      });
      mark({ result: reply?.answer || "已取消提问" });
    } catch (reason) {
      mark({ error: errorText(reason) });
    }
  }

  // 生成确认卡必须传主对话 sessionFile 与结构化 decision，严禁与普通提问字段混用。
  async function decide(callId: string, decision: AgentApprovalDecision, sessionFile?: string) {
    const previous = getState().answers[callId];
    if (previous?.busy || previous?.result) return;
    const mainFile = mainSessionOf(sessionFile);
    const mark = (status: State["answers"][string]) => setState(({ answers }) => ({ answers: { ...answers, [callId]: status } }));
    mark({ busy: true });
    try {
      checkOwner();
      const reply = await request<{ answer: string } | null>({
        method: "POST",
        url: "/api/agent/answer",
        data: { projectId, sessionFile: mainFile, callId, decision },
        signal,
      });
      mark({ result: reply?.answer || decisionLabels[decision] });
    } catch (reason) {
      mark({ error: errorText(reason) });
    }
  }

  async function stop(file: string) {
    const mainFile = mainSessionOf(file);
    const entry = running.get(mainFile);
    const runId = entry?.runId ?? thread(mainFile)?.runId;
    if (entry) entry.stopped = true;
    entry?.controller.abort();
    if (mainFile && runId) await stopRun(mainFile, runId);
  }

  return {
    store,
    projectId,
    start,
    select,
    send,
    update,
    answer,
    decide,
    setApprovalMode,
    switchRelated,
    refresh: () => history().catch(reason => setState({ error: errorText(reason) })),
    cancelAttachments: () => preparing?.abort(),
    stop,
    dispose() {
      if (typeof globalThis.removeEventListener === "function") {
        globalThis.removeEventListener("pagehide", handlePageHide);
      }
      owner.abort();
      for (const timer of pending.values()) clearTimeout(timer);
    },
  };
}

export type Assistant = ReturnType<typeof createAssistant>;
