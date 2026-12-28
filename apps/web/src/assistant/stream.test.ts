import { expect, test } from "vitest";
import type { AgentConversation } from "@/lib/agentTypes";
import { events, receive } from "./stream";

const paragraph = { type: "text", blockId: "scene", delta: "夜班列车进站。" };
const frame = JSON.stringify(paragraph) + "\n";

test("助手流在汉字中间断包，收到结束标记时原文只交付一次", async () => {
  const data = new TextEncoder().encode('{"type":"accepted"}\n' + frame + '{"type":"done"}\n');
  const split = data.findIndex(byte => byte > 127) + 1;
  const response = new Response(new ReadableStream({
    start(controller) {
      controller.enqueue(data.slice(0, split));
      controller.enqueue(data.slice(split));
      controller.close();
    },
  }));
  const received = [];
  for await (const event of events(response, new AbortController().signal)) received.push(event);
  expect(received).toEqual([{ type: "accepted" }, paragraph]);
});

test("助手流已有完整回复帧但缺少结束标记时报告断线，不能当作成功", async () => {
  const stream = events(new Response(frame), new AbortController().signal);
  await expect(stream.next()).resolves.toEqual({ done: false, value: paragraph });
  await expect(stream.next()).rejects.toThrow("连接已中断");
});

test("session 帧同步当前对话审批模式，不修改已有消息", () => {
  const base: AgentConversation = { file: "a.jsonl", name: "测试对话", messages: [], approvalMode: "required" };
  const next = receive(base, {
    type: "session",
    file: "a.jsonl",
    runId: "run-123",
    approvalMode: "autonomous",
  });
  expect(next.approvalMode).toBe("autonomous");
  expect(next.messages).toEqual([]);
});

test("question 帧将生成确认卡绑定到对应工具，done 帧结束未完成工具", () => {
  const base: AgentConversation = { file: "a.jsonl", name: "测试对话", messages: [], approvalMode: "required" };
  const withTool = receive(base, {
    type: "tool",
    blockId: "tool-1",
    tool: { id: "tool-1", name: "generateMediaBatch", status: "running" },
  });
  const withQuestion = receive(withTool, {
    type: "question",
    callId: "call-1",
    toolCallId: "tool-1",
    title: "生成确认",
    question: "请核对本次生成内容。",
    options: ["确认使用关键帧并生成", "拒绝"],
    generation: [{
      nodeId: "shot-1",
      mediaType: "image",
      providerId: "studio",
      modelId: "img",
      modelLabel: "镜头图",
      prompt: "  雨夜\n远景",
      parameters: { ratio: "16:9" },
      count: 2,
      references: ["海面 · 视频关键帧"],
      frames: [{ sourceId: "sea", name: "海面", sha256: "abc", jpeg: "Zm9v" }],
    }],
  });
  const part = withQuestion.messages[0]?.parts?.[0];
  expect(part?.type).toBe("tool");
  if (part?.type === "tool") {
    expect(part.tool.question?.callId).toBe("call-1");
    expect(part.tool.question?.generation?.[0]?.prompt).toBe("  雨夜\n远景");
    expect(part.tool.question?.generation?.[0]?.frames).toHaveLength(1);
  }
  const finished = receive(withQuestion, { type: "done" });
  expect(finished.running).toBe(false);
  const donePart = finished.messages[0]?.parts?.[0];
  expect(donePart?.type === "tool" && donePart.tool.status).toBe("interrupted");
});
