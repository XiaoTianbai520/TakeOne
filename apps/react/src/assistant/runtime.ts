import { prepareAttachments, type Enclosure } from "./attachments";
import axios from "axios";
import { createStore } from "zustand";
import type { AgentAttachment, AgentConversation, AgentEvent, AgentHistory, AgentMention } from "../../../web/src/lib/agentTypes";
import { errorText, queryClient, request, setSession, type AuthUser } from "../session";
import { events, receive } from "./stream";
import type { CanvasEditor } from "../canvas/editor";
import type { SearchGrant } from "../settings/search";
import { canvasCall } from "./canvas";

export type ModelChoice = { providerId: string; modelId: string; thinkingLevel?: string };
export type Submission = ModelChoice & { prompt: string; enclosures?: Enclosure[]; attachments?: AgentAttachment[]; mentions?: AgentMention[] };
export type Thread = AgentConversation & {
  draft?: string;
  enclosures?: Enclosure[];
  preparing?: boolean;
  searchGrant?: SearchGrant;
  problem?: string;
  recovering?: string;
};
type State = {
  active: string;
  threads: Record<string, Thread>;
  history: AgentHistory[];
  answers: Record<string, { busy?: boolean; result?: string; error?: string }>;
  busy: boolean;
  error: string;
};

// 每个项目实例只拥有自己的流。选中项和正在读取的流相互独立，切换画布或收起面板都不结束请求。
export function createAssistant(userId: number, projectId: number, current?: () => CanvasEditor | null) {
  const owner = new AbortController();
  const { signal } = owner;
  const key = "takeOne.chat." + userId + "." + projectId;
  let preparing: AbortController | undefined;
  const running = new Map<string, AbortController>();
  const store = createStore<State>(() => ({
    active: "", answers: {}, threads: { "": { file: "", name: "新对话", messages: [] } }, history: [], busy: false, error: "",
  }));
  const { getState, setState } = store;
  const thread = (file: string) => getState().threads[file];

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
    setState({ history: items });
    return items;
  }

  function detail(file?: string) {
    checkOwner();
    return request<AgentConversation>(file
      ? { url: "/api/agent/get", params: { projectId, sessionFile: file }, signal }
      : { method: "POST", url: "/api/agent/create", data: { projectId }, signal });
  }

  const pending = new Map<string, ReturnType<typeof setTimeout>>();
  // 普通对话没有重放游标。断开后只读会话详情，绝不重新 POST 或把 EOF 当作成功。
  async function recover(file: string, expectedCount: number, attempt = 0) {
    pending.delete(file);
    let delay = 900;
    try {
      const saved = await detail(file);
      checkOwner();
      if (!saved.running) {
        const missing = saved.messages.length <= expectedCount || saved.messages.at(-1)?.role === "user";
        update(file, { ...saved, recovering: "", problem: missing ? "连接已中断，未找到完整回复，请核对历史后再发送。" : "" });
        return;
      }
      update(file, { running: true, recovering: "等待回复完成…" });
    } catch (reason) {
      if (signal.aborted) return;
      if (axios.isAxiosError(reason) && [401, 403, 404].includes(reason.response?.status ?? 0)) {
        update(file, { messages: [], running: false, problem: errorText(reason), recovering: "" });
        return;
      }
      delay = Math.min(8000, 900 * (attempt + 1));
      update(file, { recovering: "网络中断，正在恢复…" });
    }
    pending.set(file, setTimeout(() => void recover(file, expectedCount, attempt + 1), delay));
  }

  async function select(file?: string) {
    if (getState().busy || preparing) return;
    setState({ busy: true, error: "" });
    try {
      const live = file && thread(file)?.running;
      const current = file && live ? thread(file) : await detail(file);
      checkOwner();
      update(current.file, current);
      if (!live && current.running) {
        update(current.file, { recovering: "等待回复完成…" });
        void recover(current.file, 0);
      }
      sessionStorage.setItem(key, current.parentFile || current.file);
      setState({ active: current.file });
      return current.file;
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
    const { prompt, providerId, modelId, thinkingLevel, enclosures } = input;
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
        const prepared = await prepareAttachments(editor.files, enclosures, uploadSignal);
        uploadSignal.throwIfAborted();
        checkOwner();
        attachments = [...(attachments ?? []), ...prepared.attachments];
        mentions = [...(mentions ?? []), ...prepared.mentions];
      } catch (reason) {
        update(active, { problem: uploadSignal.aborted ? "附件发送已取消" : errorText(reason) });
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
    running.set(file, controller);
    attachments = attachments?.map(({ name, path, mimeType }) => ({ name, path, mimeType }));
    const original = thread(file);
    update(file, {
      ...choice, draft: "", enclosures: undefined, running: true, problem: "",
      messages: [...original.messages, { id: crypto.randomUUID(), role: "user", content: prompt, attachments, mentions }],
    });
    try {
      checkOwner();
      const response = await fetch("/api/agent", {
        method: "POST", signal: streamSignal,
        headers: { "Content-Type": "application/json", "x-takeone-workspace": "1" },
        body: JSON.stringify({ ...choice, prompt, searchGrant, attachments, mentions, sessionFile: file, projectId,
          canvas: editor ? { id: editor.path } : undefined }),
      });
      if (response.status === 401) setSession(null);
      if (!response.ok) {
        const body = await response.json().catch(() => null);
        update(file, { ...original, ...draft, draft: thread(file).draft || prompt, running: false, problem: body?.message || "请求失败（" + response.status + "）" });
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
      deliver(file, { type: "done" });
    } catch {
      if (signal.aborted) return;
      update(file, { recovering: controller.signal.aborted ? "正在停止…" : "正在恢复…" });
      void recover(file, original.messages.length);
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

  return {
    store, projectId, start, select, send, update, answer, switchRelated,
    refresh: () => history().catch(reason => setState({ error: errorText(reason) })),
    cancelAttachments: () => preparing?.abort(),
    stop: (file: string) => running.get(file)?.abort(),
    dispose() {
      owner.abort();
      for (const timer of pending.values()) clearTimeout(timer);
    },
  };
}

export type Assistant = ReturnType<typeof createAssistant>;
