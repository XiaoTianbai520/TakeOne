import { useVirtualizer } from "@tanstack/react-virtual";
import { Bubble, Sender, Think, XProvider } from "@ant-design/x";
import { XMarkdown } from "@ant-design/x-markdown";
import { Button, Dropdown } from "@heroui/react";
import { ArrowUp, ChevronDown, History, PanelRightClose, Plus, Square } from "lucide-react";
import { memo, useLayoutEffect, useRef } from "react";
import { useStore } from "zustand";
import type { AgentMessage } from "../../../web/src/lib/agentTypes";
import { SearchButton } from "../settings/search";
import { providers } from "../settings/providers";
import { useSettings } from "../settings/store";
import { Delivery } from "./delivery";
import { Question } from "./question";
import { TaskProgress, useAuthorization, type TaskQuery } from "./autonomy";
import type { Assistant, Thread } from "./runtime";

function HistoryMenu({ assistant }: { assistant: Assistant }) {
  const history = useStore(assistant.store, state => state.history);
  return <Dropdown onOpenChange={open => { if (open) void assistant.refresh(); }}>
    <Button variant="ghost" isIconOnly aria-label="历史对话"><History size={17} /></Button>
    <Dropdown.Popover placement="bottom end" className="max-h-[60vh] w-72 overflow-y-auto">
      <Dropdown.Menu aria-label="切换对话" renderEmptyState={() => "暂无对话"}>
        {history.map(item => <Dropdown.Item key={item.file} id={item.file} textValue={item.name}
          onAction={() => void assistant.select(item.file)}>
          <span className="truncate">{item.name}</span>
          <span className="ml-auto text-xs text-muted">{item.messageCount} 条</span>
        </Dropdown.Item>)}
      </Dropdown.Menu>
    </Dropdown.Popover>
  </Dropdown>;
}

const Message = memo(function Message({ message, assistant }: { message: AgentMessage; assistant: Assistant }) {
  const user = message.role === "user";
  return <article className="py-3 wrap-anywhere">
    <Bubble placement={user ? "end" : "start"} variant={user ? "filled" : "borderless"}
      styles={{ content: { maxWidth: "100%", color: "var(--foreground)", background: user ? "var(--default)" : "transparent" } }}
      content={<div className="min-w-0 space-y-2">
        {message.report && <b>{message.report.name}</b>}
        {message.attachments?.map(item => <p key={item.path}>{item.name}</p>)}
        {message.mentions?.map(item => <span key={item.id}>@{item.label}</span>)}
        {message.parts?.length ? message.parts.map(part => {
          if (part.type === "thinking") return <Think key={part.id} title="思考过程" defaultExpanded={false}>{part.content}</Think>;
          if (part.type === "tool") {
            const tool = part.tool;
            const status = tool.status === "running" && !message.streaming ? "interrupted" : tool.status;
            if (status === "running" && tool.question) return <Question key={tool.question.callId} assistant={assistant} prompt={tool.question} />;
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
        <Message assistant={assistant} message={messages[row.index]} />
      </div>)}
    </div>
  </div>;
}

function Composer({ assistant, thread }: { assistant: Assistant; thread: Thread }) {
  const models = providers(useSettings()).filter(item => item.enabled).flatMap(provider => provider.models.map(model => ({
    providerId: provider.id, modelId: model.id, label: model.label || model.id, provider: provider.label,
  })));
  const model = thread.modelId ? models.find(item => item.modelId === thread.modelId && item.providerId === thread.providerId) : models[0];
  const authorization = useAuthorization(assistant, thread, model);
  const prompt = thread.draft ?? "";
  const submit = () => {
    if (!authorization.enabled && !thread.running && model && prompt.trim()) void assistant.send({
      prompt, providerId: model.providerId, modelId: model.modelId, thinkingLevel: thread.thinkingLevel,
    });
  };
  return <section className="p-4 pt-1">
    {thread.problem && <p role="alert" className="text-danger">{thread.problem}</p>}
    <div className="mb-2 flex items-center justify-between text-xs text-muted">
      <Dropdown>
        <Button size="sm" variant="ghost" aria-label="选择文本模型" isDisabled={thread.running || !models.length}>
          <span className="max-w-28 truncate">{model?.label || "模型不可用"}</span><ChevronDown size={14} />
        </Button>
        <Dropdown.Popover placement="top start">
          <Dropdown.Menu aria-label="文本模型">
            {models.map(item => <Dropdown.Item key={JSON.stringify([item.providerId, item.modelId])}
              textValue={item.label} onAction={() => assistant.update(thread.file, { providerId: item.providerId, modelId: item.modelId })}>
              {item.label} · {item.provider}
            </Dropdown.Item>)}
          </Dropdown.Menu>
        </Dropdown.Popover>
      </Dropdown>
      {!thread.running && <SearchButton grant={thread.searchGrant}
        apply={searchGrant => assistant.update(thread.file, { searchGrant })} />}
      {thread.running ? <span role="status">{thread.recovering || "正在回复…"}</span> : authorization.toggle}
    </div>
    {authorization.controls}
    <Sender style={{ border: "1px solid var(--border)", background: "var(--background)" }} aria-label="消息" value={prompt} placeholder="给 TakeOne 发消息…" autoSize={{ minRows: 2, maxRows: 6 }}
      onChange={draft => assistant.update(thread.file, { draft })} onSubmit={submit}
      suffix={authorization.enabled ? authorization.launch : thread.recovering ? false : thread.running
        ? <Button isIconOnly aria-label="停止回复" onPress={() => assistant.stop(thread.file)}><Square size={15} /></Button>
        : <Button isIconOnly aria-label="发送消息" isDisabled={!model || !prompt.trim()} onPress={submit}><ArrowUp size={17} /></Button>} />
  </section>;
}

export function Conversation({ assistant, close, tasks }: { assistant: Assistant; close: () => void; tasks: TaskQuery }) {
  const { active, threads, busy, error } = useStore(assistant.store);
  const thread = threads[active];
  return <XProvider theme={{ token: {
    colorPrimary: "var(--foreground)", colorText: "var(--foreground)", colorTextPlaceholder: "var(--muted)",
    colorBorder: "var(--border)", colorBgContainer: "var(--surface)", colorFillTertiary: "var(--default)",
  } }}>
    <header className="flex items-center gap-1 border-b border-border px-4 py-3">
      <h2 className="mr-auto truncate font-medium">{thread.name}</h2>
      <Button variant="ghost" isDisabled={busy} isIconOnly aria-label="新建对话" onPress={() => void assistant.select()}><Plus size={17} /></Button>
      <HistoryMenu assistant={assistant} />
      <Button variant="ghost" isIconOnly aria-label="收起助手" onPress={close}><PanelRightClose size={17} /></Button>
    </header>
    {error && <p role="alert" className="m-3 text-danger">{error}<Button onPress={() => void assistant.start()}>重试</Button></p>}
    {busy ? <p role="status" className="p-4 text-muted">正在加载对话…</p> : <>
      <TaskProgress projectId={assistant.projectId} tasks={tasks} />
      <Messages assistant={assistant} thread={thread} key={active} />
      {!!thread.subAgents?.length && <nav aria-label="子助手进度" className="mx-4 flex max-h-24 flex-wrap gap-1 overflow-auto">
        {thread.subAgents.map(agent => <Button size="sm" key={agent.file} variant="secondary"
          aria-label={"查看子对话 " + agent.name} onPress={() => assistant.switchRelated(agent.file)}>
          {agent.name} · {{
            running: "执行中", completed: "已完成", cancelled: "已取消", error: "失败", limited: "受限", inputRequired: "待回答",
          }[agent.status]}
        </Button>)}
      </nav>}
      {thread.parentFile
        ? <Button className="m-4" variant="secondary" onPress={() => assistant.switchRelated(thread.parentFile!)}>返回主对话</Button>
        : <Composer key={"composer:" + active} assistant={assistant} thread={thread} />}
    </>}
  </XProvider>;
}
