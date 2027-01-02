import type { AgentConversation, AgentEvent } from "@/lib/agentTypes";
import { receive } from "@/assistant/stream";
import { projectStore } from "./canvas";

type PreviewPlan = { id: string; start: number; cancelled: boolean };
const plans = new Map<string, PreviewPlan>();

export function previewPlan(path: string, input: {fileId: string}) {
  const plan = plans.get(input.fileId);
  if (!plan) return [];
  const elapsed = Date.now() - plan.start;
  if (path.endsWith("/" + plan.id + "/cancel")) {
    if (elapsed < 15_000) plan.cancelled = true;
    return true;
  }
  return [
    { planId: plan.id, nodeId: "a", mediaType: "image", status: elapsed < 15_000 ? "running" : "completed" },
    { planId: plan.id, nodeId: "v", mediaType: "video",
      status: plan.cancelled ? "cancelled" : elapsed < 15_000 ? "waiting" : elapsed < 25_000 ? "running" : "completed" },
  ];
}

// 会话只在这一份离线文档的内存中存在。复用工作台的消息协议，切换项目时分别读取。
const replies = new Map<string, { file: string; finish: (approved: boolean) => void }>();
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
  if (path === "/api/agent/answer") {
    const reply = replies.get(input.callId);
    if (!reply || reply.file !== item.file) throw Error("预览已结束");
    replies.delete(input.callId);
    reply.finish(input.decision === "approve");
    return { answer: input.decision === "approve" ? "确认生成" : "已保留编排" };
  }
  throw Error("此操作需要在线助手。");
}

export function previewReply(body: string, signal?: AbortSignal | null) {
  const { projectId, sessionFile, prompt, providerId, modelId, attachments, mentions, canvas } = JSON.parse(body);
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
  if (/请生成|生成计划|生成这|生成镜头/.test(prompt) && !/只编排|不要生成/.test(prompt)) {
    const id = crypto.randomUUID();
    const name = "generateStoryboard";
    const stream = new ReadableStream({
      start(controller) {
        const send = (event: AgentEvent) => {
          items.set(sessionFile, { ...receive(items.get(sessionFile)!, event), providerId, modelId, modified: new Date().toISOString() });
          controller.enqueue(new TextEncoder().encode(JSON.stringify(event) + "\n"));
        };
        const stop = () => {
          replies.delete(id);
          send({ type: "done" });
          controller.close();
        };
        signal?.addEventListener("abort", stop, { once: true });
        send(frames[0]);
        send({ type: "tool", blockId: id, tool: { id, name, status: "running" } });
        send({ type: "question", callId: id, toolCallId: id, title: "生成计划", question: "离线示例，不会调用真实模型。",
          options: ["确认生成", "拒绝"], generation: [
            { name: "海岬灯塔", nodeId: "a", mediaType: "image", modelLabel: "插画模型", providerId: "image", modelId: "i",
              count: 1, prompt: "黄昏，海岬灯塔亮起，暖光掠过站台。", parameters: { ratio: "16:9" } },
            { name: "镜头 01 · 站台", nodeId: "v", mediaType: "video", modelLabel: "视频模型", providerId: "video", modelId: "m",
              count: 1, prompt: "镜头缓慢推近，列车进站，海风吹起裙摆。", parameters: { duration: 5 }, dependsOn: ["a"] },
          ] });
        replies.set(id, { file: sessionFile, finish(approved) {
          signal?.removeEventListener("abort", stop);
          if (approved && canvas?.id) {
            const file = projectStore(projectId).find(canvas.id);
            plans.set(file.id, { id, start: Date.now(), cancelled: false });
          }
          send({ type: "tool", blockId: id, tool: { id, name, status: "success",
            result: approved ? JSON.stringify([{ planId: id, nodeId: "a", status: "accepted" },
              { planId: id, nodeId: "v", status: "waiting" }]) : "已保留编排，未提交生成。" } });
          send({ type: "text", blockId: crypto.randomUUID(), content: approved
            ? "离线进度演示，不会生成真实作品。" : "已保留编排，未提交生成。" });
          send({ type: "done" });
          controller.close();
        } });
      },
      cancel() { replies.delete(id); },
    });
    return new Response(stream, { headers: { "Content-Type": "application/x-ndjson" } });
  }
  const next = frames.reduce<AgentConversation>(receive, current);
  items.set(sessionFile, { ...next, providerId, modelId, modified: new Date().toISOString() });
  return new Response(frames.map(frame => JSON.stringify(frame)).join("\n") + "\n", {
    headers: { "Content-Type": "application/x-ndjson" },
  });
}
