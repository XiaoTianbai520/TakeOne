import type { AgentConversation, AgentEvent, AgentMessage, AgentMessagePart } from "@/lib/agentTypes";

// NDJSON 帧可能跨网络包或在同一包里。只有 done 能确认结束，普通 EOF 需要回查持久化结果。
export async function* events(response: Response, signal: AbortSignal) {
  if (!response.body) throw new Error("未收到回复流");
  const reader = response.body.pipeThrough(new TextDecoderStream()).getReader();
  let buffer = "";
  try {
    for (;;) {
      const { value, done } = await reader.read();
      signal.throwIfAborted();
      const lines = (buffer + (value ?? "")).split("\n");
      buffer = done ? "" : lines.pop()!;
      for (const line of lines) {
        if (!line.trim()) continue;
        const event: AgentEvent = JSON.parse(line);
        if (event.type === "done") return;
        yield event;
      }
      if (done) throw new Error("连接已中断");
    }
  } finally {
    await reader.cancel().catch(() => undefined);
    reader.releaseLock();
  }
}

function partFor(event: Extract<AgentEvent, { type: "text" | "thinking" | "tool" }>, previous?: AgentMessagePart): AgentMessagePart {
  if (event.type === "tool") {
    const tool = { ...(previous?.type === "tool" && previous.tool), ...event.tool };
    return { id: event.blockId, type: "tool", tool };
  }
  const content = event.content ?? ((previous && previous.type !== "tool" ? previous.content : "") + (event.delta ?? ""));
  return { id: event.blockId, type: event.type, content };
}

export function receive(session: AgentConversation, event: AgentEvent): AgentConversation {
  if (event.type === "session") {
    return event.approvalMode ? { ...session, approvalMode: event.approvalMode } : session;
  }
  const messages = session.messages.slice();
  const tail = messages.at(-1);
  if (event.type === "userMessage") {
    const user: AgentMessage = { ...event, id: event.id, entryId: event.id, role: "user", content: event.content ?? "" };
    if (tail?.role === "user" && !tail.entryId) messages.pop();
    messages.push(user);
    const firstAttachment = event.attachments?.[0];
    const attachmentTitle = firstAttachment
      ? ("name" in firstAttachment ? firstAttachment.name : firstAttachment.kind === "privateMarkdown" ? "私人 Markdown 附件" : "画布正文")
      : undefined;
    const title = session.name === "新对话" && (event.content || attachmentTitle);
    return { ...session, name: title ? title.slice(0, 60) : session.name, messages };
  }
  if (event.type === "stats") return { ...session, stats: event.stats, contextUsage: event.contextUsage };
  if (event.type === "subAgent") {
    const others = session.subAgents?.filter(item => item.file !== event.agent.file) ?? [];
    return { ...session, subAgents: [...others, event.agent] };
  }
  if (event.type === "report") {
    if (tail?.streaming) messages[messages.length - 1] = { ...tail, streaming: false };
    messages.push({ role: "assistant", id: event.id, content: event.content, report: { file: event.file, name: event.name } });
    return { ...session, messages };
  }
  const reply: AgentMessage = tail?.streaming ? { ...tail } : {
    id: crypto.randomUUID(), role: "assistant", content: "", replyTo: tail?.entryId, streaming: true,
  };
  const parts = reply.parts?.slice() ?? [];
  if (event.type === "tool" || event.type === "text" || event.type === "thinking") {
    const index = parts.findIndex(part => part.id === event.blockId);
    parts[index < 0 ? parts.length : index] = partFor(event, parts[index]);
  } else if (event.type === "question") {
    const index = parts.findIndex(part => part.type === "tool" && part.tool.id === event.toolCallId);
    const part = parts[index];
    if (part?.type === "tool") parts[index] = { ...part, tool: { ...part.tool, question: event } };
    else parts.push({ type: "tool", id: event.toolCallId, tool: { id: event.toolCallId, name: "askUser", status: "running", question: event } });
  } else if (event.type === "error") reply.error = event.message;
  else if (event.type !== "done") return session;
  if (event.type === "done") {
    if (!tail?.streaming) return { ...session, running: false };
    reply.streaming = false;
    for (const [index, part] of parts.entries()) {
      if (part.type === "tool" && part.tool.status === "running") {
        parts[index] = { ...part, tool: { ...part.tool, status: "interrupted" } };
      }
    }
  }
  if (tail?.streaming) messages.pop();
  messages.push({ ...reply, parts });
  return { ...session, messages, running: event.type !== "done" };
}
