import { useAttachments } from "./attachmentPicker";
import { useVirtualizer } from "@tanstack/react-virtual";
import { Bubble, Sender, Think, XProvider } from "@ant-design/x";
import { XMarkdown } from "@ant-design/x-markdown";
import { Button, Dropdown } from "@heroui/react";
import { ArrowUp, FileText, History, Lock, Sparkles, X, Plus, Share2, Square } from "lucide-react";
import { memo, useContext, useLayoutEffect, useRef, useState } from "react";
import { EditorContext } from "../canvas/editor";
import { useStore } from "zustand";
import type { AgentAttachment, AgentMessage, AgentToolCall } from "@/lib/agentTypes";
import { readCanvasText, type PrivateMarkdownRef } from "@/lib/canvasText";
import { TextTransferDialog } from "../markdown/transferDialog";
import { errorText } from "../session";
import { SearchButton } from "../settings/search";
import { ApprovalModePicker } from "./approvalMode";
import { ModelPicker, useTextModels } from "./modelPicker";
import { Delivery } from "./delivery";
import { Question } from "./question";
import { normalizeApprovalMode, type Assistant, type Thread } from "./runtime";

function HistoryMenu({ assistant }: { assistant: Assistant }) {
  const history = useStore(assistant.store, state => state.history);
  return <Dropdown onOpenChange={open => { if (open) void assistant.refresh(); }}>
    <Button variant="ghost" isIconOnly aria-label="历史对话"><History size={17} /></Button>
    <Dropdown.Popover placement="bottom end" className="max-h-[60vh] w-72 overflow-y-auto">
      <Dropdown.Menu aria-label="切换对话" renderEmptyState={() => "暂无对话"}>
        {history.map(item => <Dropdown.Item key={item.file} id={item.file} textValue={item.name}
          onAction={() => void assistant.select(item.file)}>
          <span className="truncate">{item.name}</span>
          {item.approvalMode === "autonomous" && <span className="rounded px-1 text-[10px] text-[var(--warning)]">自主</span>}
          <span className="ml-auto text-xs text-muted">{item.messageCount} 条</span>
        </Dropdown.Item>)}
      </Dropdown.Menu>
    </Dropdown.Popover>
  </Dropdown>;
}

function SentAttachment({ item, projectId }: { item: AgentAttachment; projectId: number }) {
  const [sharing, setSharing] = useState<{ source: PrivateMarkdownRef; text: string }>();
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");

  if ("kind" in item && item.kind === "privateMarkdown") {
    return (
      <div className="space-y-1">
        <div className="flex flex-wrap items-center gap-1.5 rounded-lg border border-border bg-surface px-2 py-1 text-xs">
          <Lock size={12} className="shrink-0 text-muted" />
          <span>私人 Markdown 附件</span>
          <span className="rounded bg-default px-1.5 py-0.5 text-[11px] text-muted">仅本人与助手可读</span>
          {item.range && (
            <span className="text-muted">选段 {item.range.start}–{item.range.end}</span>
          )}
          <Button
            size="sm"
            variant="ghost"
            className="ml-auto h-6 px-1.5 text-xs"
            isDisabled={busy}
            aria-label="分享私人附件到画布"
            onPress={async () => {
              setBusy(true);
              setError("");
              try {
                const { source, text } = await readCanvasText<PrivateMarkdownRef>({
                  kind: "privateMarkdown",
                  projectId: item.projectId,
                  attachmentId: item.attachmentId,
                  revision: item.revision,
                });
                setSharing({ source, text });
              } catch (reason) {
                setError(errorText(reason));
              } finally {
                setBusy(false);
              }
            }}>
            <Share2 size={12} />分享到画布
          </Button>
        </div>
        {error && <p role="alert" className="text-xs text-danger">{error}</p>}
        {sharing && (
          <TextTransferDialog
            mode="sharePrivate"
            source={sharing.source}
            fullText={sharing.text}
            defaultRange={item.range}
            defaultLabel="私人文稿分享"
            currentProjectId={projectId}
            onClose={() => setSharing(undefined)}
          />
        )}
      </div>
    );
  }
  if ("kind" in item && item.kind === "canvasText") {
    return (
      <p className="flex items-center gap-1.5 text-xs text-muted">
        <FileText size={12} className="shrink-0" />
        <span>
          画布正文引用
          {item.range ? `（选段 ${item.range.start}–${item.range.end}，共 ${item.range.end - item.range.start} 字）` : "（全文）"}
        </span>
      </p>
    );
  }
  return <p key={item.path} className="text-xs">{item.name}</p>;
}

const Message = memo(function Message({ message, assistant, sessionFile }: {
  message: AgentMessage; assistant: Assistant; sessionFile: string;
}) {
  const user = message.role === "user";
  return <article className="py-3 wrap-anywhere">
    <Bubble placement={user ? "end" : "start"} variant={user ? "filled" : "borderless"}
      styles={{ content: { maxWidth: "100%", color: "var(--foreground)", background: user ? "var(--default)" : "transparent" } }}
      content={<div className="min-w-0 space-y-2">
        {message.report && <b>{message.report.name}</b>}
        {message.attachments?.map((item, idx) => (
          <SentAttachment
            key={"kind" in item ? `${item.kind}-${"attachmentId" in item ? item.attachmentId : item.nodeId}-${idx}` : item.path}
            item={item}
            projectId={assistant.projectId}
          />
        ))}
        {message.mentions?.map(item => <p key={item.id}>{item.source?.kind === "asset" ? "" : "@"}{item.label}</p>)}
        {message.parts?.length ? message.parts.map(part => {
          if (part.type === "thinking") return <Think key={part.id} title="思考过程" defaultExpanded={false}>{part.content}</Think>;
          if (part.type === "tool") {
            const tool = part.tool;
            const status = tool.status === "running" && !message.streaming ? "interrupted" : tool.status;
            if (status === "running" && tool.question) {
              return <Question key={tool.question.callId} assistant={assistant} prompt={tool.question} sessionFile={sessionFile} />;
            }
            return <div key={part.id} className="space-y-2"><details className="rounded-xl border border-border p-3 text-sm" open={status === "error"}>
              <summary className="cursor-pointer">{tool.name === "askUser" ? "追问" : tool.name} · {{
                running: "执行中", success: "已完成", interrupted: "已中断", error: "失败",
              }[status]}</summary>
              {tool.args && <pre className="whitespace-pre-wrap text-xs text-muted">{JSON.stringify(tool.args, null, 2)}</pre>}
              {tool.result && <p className="whitespace-pre-wrap">{tool.result}</p>}
            </details>
              {status === "success" && <Delivery tool={tool} projectId={assistant.projectId} />}
            </div>;
          }
          return <XMarkdown key={part.id} content={part.content} escapeRawHtml openLinksInNewTab
            dompurifyConfig={{ FORBID_TAGS: ["img"] }} streaming={{ hasNextChunk: !!message.streaming, incremental: true }} />;
        }) : <p className="whitespace-pre-wrap">{message.content}</p>}
        {message.error && <p className="text-danger" role="alert">{message.error}</p>}
      </div>} />
  </article>;
});

function Messages({ thread, assistant }: { thread: Thread; assistant: Assistant }) {
  const viewport = useRef<HTMLDivElement>(null);
  const { messages } = thread;
  const rows = useVirtualizer({
    count: messages.length,
    getScrollElement: () => viewport.current,
    getItemKey: index => messages[index].id,
    estimateSize: () => 90,
    anchorTo: "end",
    followOnAppend: true,
    scrollEndThreshold: 56,
    overscan: 5,
  });
  useLayoutEffect(() => { if (messages.length) rows.scrollToEnd(); }, [rows]);
  return <div ref={viewport} role="region" tabIndex={0} aria-label="对话消息" className="min-h-0 flex-1 overflow-y-auto px-4">
    {!thread.messages.length && <div className="grid h-full place-content-center text-center text-sm text-muted">
      <p className="mb-2 text-base font-medium text-foreground">从一个镜头开始</p>
      <p>聊聊故事、角色或分镜想法</p>
    </div>}
    <div className="relative" style={{ height: rows.getTotalSize() }}>
      {rows.getVirtualItems().map(row => <div className="absolute top-0 left-0 w-full" style={{ transform: "translateY(" + row.start + "px)" }}
        key={row.key} ref={rows.measureElement} data-index={row.index}>
        <Message assistant={assistant} message={messages[row.index]} sessionFile={thread.file} />
      </div>)}
    </div>
  </div>;
}

function pendingSubAgentQuestions(thread: Thread, threads: Record<string, Thread>) {
  if (thread.parentFile || !thread.subAgents?.length) return [];
  const items: { agentName: string; prompt: NonNullable<AgentToolCall["question"]> }[] = [];
  for (const agent of thread.subAgents) {
    const child = threads[agent.file];
    if (!child) continue;
    for (const message of child.messages) {
      if (!message.streaming) continue;
      for (const part of message.parts ?? []) {
        if (part.type === "tool" && part.tool.status === "running" && part.tool.question) {
          items.push({ agentName: agent.name, prompt: part.tool.question });
        }
      }
    }
  }
  return items;
}

function latestSubAgentTool(child?: Thread) {
  if (!child) return "";
  for (let i = child.messages.length - 1; i >= 0; i--) {
    const parts = child.messages[i]?.parts ?? [];
    for (let j = parts.length - 1; j >= 0; j--) {
      const part = parts[j];
      if (part?.type === "tool" && part.tool.status === "running") {
        return part.tool.question ? "待确认" : part.tool.name;
      }
    }
  }
  return "";
}

function Composer({ assistant, thread }: { assistant: Assistant; thread: Thread }) {
  const models = useTextModels();
  const model = thread.modelId ? models.find(item => item.modelId === thread.modelId && item.providerId === thread.providerId) : models[0];
  const approvalMode = normalizeApprovalMode(thread.approvalMode);
  const prompt = thread.draft ?? "";
  const enclosures = thread.enclosures ?? [];
  const files = useAttachments(assistant.projectId, enclosures, next => assistant.update(thread.file, { enclosures: next }),
    thread.running || thread.preparing, thread.file);
  const editor = useContext(EditorContext);
  const ready = !!editor && !files.blocked && !thread.preparing && (prompt.trim() || enclosures.length);
  const submit = () => {
    if (!thread.running && model && ready) void assistant.send({
      prompt,
      enclosures,
      providerId: model.providerId,
      modelId: model.modelId,
      thinkingLevel: thread.thinkingLevel,
      approvalMode,
    });
  };
  return <section {...files.handlers} className="p-4 pt-1">
    {thread.problem && <p role="alert" className="mb-1 text-xs text-danger">{thread.problem}</p>}
    {approvalMode === "autonomous" && <p className="mb-2 rounded-lg border border-[var(--warning-border)] bg-[var(--warning-surface)] px-2.5 py-1.5 text-xs text-muted">
      自主模式：持续生成可能产生供应商费用，可随时切回「需审批」或停止；永久删除与私人分享仍须本人确认。
    </p>}
    {thread.preparing ? <div className="flex items-center justify-between">
      <span role="status" className="text-xs text-muted">正在准备附件…</span>
      <Button variant="ghost" size="sm" onPress={assistant.cancelAttachments}>取消发送</Button>
    </div> : <div className="mb-2 flex flex-wrap items-center gap-1.5 text-xs text-muted">
      <ApprovalModePicker
        mode={approvalMode}
        disabled={thread.switchingMode || thread.preparing}
        onChange={next => void assistant.setApprovalMode(thread.file, next)}
      />
      <ModelPicker model={model} models={models} disabled={thread.running} choose={choice => assistant.update(thread.file, choice)} />
      {!thread.running && <SearchButton grant={thread.searchGrant}
        apply={searchGrant => assistant.update(thread.file, { searchGrant })} />}
      {thread.running && <span role="status" className="ml-auto">{thread.recovering || "正在执行…"}</span>}
    </div>}
    {files.chips}
    <Sender disabled={thread.preparing}
      prefix={!thread.running && !thread.preparing && <div className="flex">{files.buttons}</div>}
      style={{ border: "1px solid var(--border)", background: "var(--background)" }}
      aria-label="消息" value={prompt} placeholder="给 TakeOne 发消息…" autoSize={{ minRows: 2, maxRows: 6 }}
      onChange={draft => assistant.update(thread.file, { draft })} onSubmit={submit}
      suffix={thread.recovering ? false : thread.running
        ? <Button size="sm" variant="secondary" aria-label="停止执行" onPress={() => void assistant.stop(thread.file)}>
          <Square size={13} />停止
        </Button>
        : <Button isIconOnly aria-label="发送消息" isDisabled={!model || !ready} onPress={submit}><ArrowUp size={17} /></Button>} />
  </section>;
}

export function Conversation({ assistant, close, focusRequest }: { focusRequest?: number; assistant: Assistant; close: () => void }) {
  const { active, threads, busy, error } = useStore(assistant.store);
  const thread = threads[active];
  const handled = useRef(0);
  useLayoutEffect(() => {
    if (busy || thread.preparing || !focusRequest || handled.current === focusRequest) return;
    if (thread.parentFile) {
      assistant.switchRelated(thread.parentFile);
      return;
    }
    const frame = requestAnimationFrame(() => {
      const input = document.querySelector<HTMLTextAreaElement>('#agentPanel textarea[aria-label="消息"]');
      input?.focus();
      if (input && document.activeElement === input) handled.current = focusRequest;
    });
    return () => cancelAnimationFrame(frame);
  }, [assistant, busy, thread.preparing, thread.parentFile, focusRequest]);
  const parentThread = thread.parentFile ? threads[thread.parentFile] : undefined;
  const subQuestions = pendingSubAgentQuestions(thread, threads);
  return <XProvider theme={{ token: {
    colorPrimary: "var(--foreground)", colorText: "var(--foreground)", colorTextPlaceholder: "var(--muted)",
    colorBorder: "var(--border)", colorBgContainer: "var(--surface)", colorFillTertiary: "var(--default)",
  } }}>
    <header className="ws-side-head"><Sparkles size={15} />
      <h2 className="mr-auto truncate font-medium">{thread.file ? thread.name : "TakeOne 助手"}</h2>
      <span title="新建对话（审批模式将重置为「需审批」）">
        <Button variant="ghost" isDisabled={busy || thread.preparing} isIconOnly aria-label="新建对话" onPress={() => void assistant.select()}><Plus size={17} /></Button>
      </span>
      {!thread.preparing && <HistoryMenu assistant={assistant} />}
      <Button variant="ghost" isIconOnly aria-label="收起助手" onPress={close}><X size={16} /></Button>
    </header>
    {error && <p role="alert" className="m-3 text-danger">{error}<Button onPress={() => void assistant.start()}>重试</Button></p>}
    {busy ? <p role="status" className="p-4 text-muted">正在加载对话…</p> : <>
      <Messages assistant={assistant} thread={thread} key={active} />
      {!!subQuestions.length && <div className="mx-4 my-2 space-y-2">
        {subQuestions.map(({ agentName, prompt }) => (
          <Question key={prompt.callId} assistant={assistant} prompt={prompt} sessionFile={thread.file} subAgentName={agentName} />
        ))}
      </div>}
      {!!thread.subAgents?.length && <nav aria-label="子助手进度" className="mx-4 mb-1 flex max-h-24 flex-wrap gap-1 overflow-auto">
        {thread.subAgents.map(agent => {
          const activeTool = agent.status === "running" ? latestSubAgentTool(threads[agent.file]) : "";
          const statusLabel = {
            running: "执行中", completed: "已完成", cancelled: "已取消", error: "失败", limited: "受限", inputRequired: "待回答",
          }[agent.status];
          return <Button size="sm" key={agent.file} variant="secondary"
            aria-label={"查看子对话 " + agent.name} onPress={() => assistant.switchRelated(agent.file)}>
            {agent.name} · {statusLabel}{activeTool ? " · " + activeTool : ""}
          </Button>;
        })}
      </nav>}
      {thread.parentFile
        ? <div className="m-4 flex items-center gap-2">
          <Button className="flex-1" variant="secondary" onPress={() => assistant.switchRelated(thread.parentFile!)}>返回主对话</Button>
          {parentThread?.running && !parentThread.recovering && (
            <Button variant="secondary" aria-label="停止执行" onPress={() => void assistant.stop(thread.parentFile!)}>
              <Square size={13} />停止
            </Button>
          )}
        </div>
        : <Composer key={"composer:" + active} assistant={assistant} thread={thread} />}
    </>}
  </XProvider>;
}
