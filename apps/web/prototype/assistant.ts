import type { AgentConversation, AgentEvent } from "@/lib/agentTypes";
import { receive } from "@/assistant/stream";

// 会话只在这一份离线文档的内存中存在。复用工作台的消息协议，切换项目时分别读取。
const sessions = new Map<number, Map<string, AgentConversation & { modified: string }>>();
function threads(projectId: number) {
  if (!sessions.has(projectId)) sessions.set(projectId, new Map());
  return sessions.get(projectId)!;
}

export function assistantRequest(path: string, input: Record<string, any>) {
  const items = threads(input.projectId);
  if (path === "/api/agent/list") {
    return [...items.values()]
      .sort((a, b) => b.modified.localeCompare(a.modified))
      .map(({ messages, ...info }) => ({ ...info, messageCount: messages.length }));
  }
  if (path === "/api/agent/create") {
    const file = crypto.randomUUID() + ".jsonl";
    const item = { file, name: "新对话", messages: [], modified: new Date().toISOString() };
    items.set(file, item);
    return item;
  }
  const item = items.get(input.sessionFile);
  if (!item) throw Error("本次预览中没有这段对话。");
  if (path === "/api/agent/get") return item;
  if (path === "/api/agent/approval-mode") {
    const updated = { ...item, approvalMode: input.approvalMode };
    items.set(item.file, updated);
    return updated;
  }
  throw Error("此操作需要在线助手。");
}

export function previewReply(body: string) {
  const { projectId, sessionFile, prompt, providerId, modelId, approvalMode, attachments, mentions } = JSON.parse(body);
  const items = threads(projectId);
  const current = items.get(sessionFile);
  if (!current) return new Response(null, { status: 404 });
  const examples = [
    "远景从海边站台开始。镜头缓慢推近，列车驶入画面，切到夏禾手中被海雾打湿的信封。",
    "接一个肩后镜头。车窗里闪过熟悉的身影，环境声渐弱，只留下纸张摩擦的声音。",
    "最后切回灯塔远景。灯光扫过站台，在下一声汽笛响起前停住两秒。",
  ];
  const example = examples[Math.floor(current.messages.length / 2) % examples.length];
  const frames: AgentEvent[] = [
    { type: "userMessage", id: crypto.randomUUID(), content: prompt, attachments, mentions },
    { type: "text", blockId: crypto.randomUUID(), content: "**离线示例回复** · 未调用模型\n\n" + example },
    { type: "done" },
  ];
  const next = frames.reduce<AgentConversation>(receive, current);
  items.set(sessionFile, { ...next, providerId, modelId, approvalMode, modified: new Date().toISOString() });
  return new Response(frames.map(frame => JSON.stringify(frame)).join("\n") + "\n", {
    headers: { "Content-Type": "application/x-ndjson" },
  });
}
