import { expect, test } from "vitest";
import { events } from "./stream";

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
