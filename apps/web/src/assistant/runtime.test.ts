// @vitest-environment jsdom
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { api, queryClient, setSession, type AuthUser } from "../session";
import { canvasCall } from "./canvas";
import { createAssistant } from "./runtime";
import { createEditor } from "../canvas/editor";
import { projectFiles } from "../canvas/files";
import agent from "../../../../docs/api/122/agent.json";
import canvas from "../../../../docs/api/122/canvas.json";

const user: AuthUser = {
  id: 7,
  username: "director",
  nickname: "林导",
  role: "user",
  status: "active",
  createdAt: "2026-01-01T00:00:00Z",
  lastLoginAt: null,
  helloCompleted: true,
};

function ok<T>(data: T) {
  return { data: { code: 200, data, message: "ok" } };
}

function ndjsonResponse(frames: unknown[], hold?: Promise<void>) {
  const encoder = new TextEncoder();
  return new Response(new ReadableStream({
    async start(controller) {
      for (const frame of frames) {
        controller.enqueue(encoder.encode(JSON.stringify(frame) + "\n"));
      }
      if (hold) await hold;
      controller.close();
    },
  }), { headers: { "Content-Type": "application/x-ndjson" } });
}

describe("createAssistant 对话审批、确认与停止运行时", () => {
  beforeEach(() => {
    sessionStorage.clear();
    queryClient.clear();
    setSession(user, false);
  });

  afterEach(() => {
    vi.restoreAllMocks();
  });

  it.each(["", "请"])("在 %s只编排 请求中保持原文，按同一调用回执重读新画布，无审批和提交", async prefix => {
    const {request, response} = agent.arrange;
    const expected = { ...request.body, prompt:prefix + request.body.prompt };
    const saved = canvas.reload.response.body.data;
    const files = projectFiles(8,user.id);
    files.readTextSnapshot = async () => ({ ...saved, encoding:"utf-8", revision:"10" });
    const editor = createEditor(files, "book.json", { ...saved, document:JSON.parse(saved.text) });
    const calls: unknown[] = [];
    const replies: unknown[] = [];
    vi.spyOn(api,"request").mockImplementation(async config => {
      if (config.url === "/api/agent/create") return ok({file:"a.jsonl",name:"新对话",messages:[]});
      if (config.url === "/api/agent/list") return ok([]);
      if (config.url === "/api/agent/canvasResult") { replies.push(config.data); return ok(true); }
      throw new Error("未声明的服务请求");
    });
    vi.spyOn(globalThis,"fetch").mockImplementation(async (url,init) => {
      calls.push([url,JSON.parse(String(init?.body))]);
      return ndjsonResponse(response.events);
    });
    const assistant = createAssistant(user.id,8,()=>editor);
    try {
      await assistant.send({prompt:expected.prompt,providerId:"studio",modelId:"write",confirmedStoryboard:expected.canvas.confirmedStoryboard});
      expect(calls).toEqual([[request.url, expected]]);
      expect(replies).toEqual([{projectId:8,callId:response.events[1].callId,result:"10"}]);
    } finally { assistant.dispose(); }
  });

  it.each(["imageNode","videoNode","audioNode"])("普通添加工具不能绕过审核创建 %s", async type => {
    const saved = canvas.reload.response.body.data;
    const files = projectFiles(8,user.id);
    const document = JSON.parse(saved.text);
    files.writeJsonSnapshot = async () => "10";
    const editor = createEditor(files,"book.json",{...saved,document});
    const replies:unknown[] = [];
    vi.spyOn(api,"request").mockImplementation(async config => { replies.push(config.data); return ok(true); });
    await canvasCall(editor,user.id,{type:"canvasCall",callId:"old",name:"addNode",
      args:{type,position:{x:0,y:0}}},new AbortController().signal);
    expect(replies).toEqual([{projectId:8,callId:"old",error:"媒体节点须先确认分镜"}]);
    expect(editor.store.getState().document).toBe(document);
  });

  it.each(["prepareGeneration","checkGeneration"])("拒绝旧调用 %s，不改变节点与撤销记录", async name => {
    const saved = canvas.reload.response.body.data;
    const files = projectFiles(8,user.id);
    const document = JSON.parse(saved.text);
    const editor = createEditor(files,"book.json",{...saved,document});
    const replies:unknown[] = [];
    vi.spyOn(api,"request").mockImplementation(async config => {
      replies.push(config.data);
      return ok(true);
    });
    await canvasCall(editor,user.id,{type:"canvasCall",callId:"old",name,args:{shots:[]}},new AbortController().signal);
    expect(replies).toEqual([{projectId:8,callId:"old",error:"请在媒体节点手动生成"}]);
    expect(editor.store.getState().document).toBe(document);
    expect(editor.store.getState().canUndo).toBe(false);
  });

  it("助手登记生成标记只同步服务端版本，不能用撤销删除在途标记", async () => {
    const saved = canvas.reload.response.body.data;
    const files = projectFiles(8,user.id);
    const marked = JSON.parse(saved.text);
    marked.nodes[3].data.generation = {owner:user.id,key:"movie"};
    files.readTextSnapshot = async () => ({...saved,text:JSON.stringify(marked),encoding:"utf-8",revision:"10"});
    const editor = createEditor(files,"book.json",{...saved,document:JSON.parse(saved.text)});
    vi.spyOn(api,"request").mockImplementation(async () => ok(true));
    await canvasCall(editor,user.id,{type:"canvasCall",name:"canvasCommitted",callId:"registered",
      args:{expected:saved.revision,committed:"10",generation:true}},new AbortController().signal);
    expect(editor.revision()).toBe("10");
    expect(editor.store.getState().canUndo).toBe(false);
    await editor.undo();
    expect(editor.store.getState().document.nodes[3].data?.generation).toEqual({owner:user.id,key:"movie"});
  });

  it("编排回执到达时保留并发手工编辑", async () => {
    const saved = canvas.reload.response.body.data;
    const files = projectFiles(8,user.id);
    const document = JSON.parse(saved.text);
    const editor = createEditor(files,"book.json",{...saved,document});
    const pending = Promise.withResolvers<typeof saved & { encoding:"utf-8" }>();
    files.readTextSnapshot = () => pending.promise;
    const replies:unknown[] = [];
    vi.spyOn(api,"request").mockImplementation(async config => { replies.push(config.data); return ok(true); });
    const result = canvasCall(editor,user.id,{type:"canvasCall",callId:"save",name:"canvasCommitted",
      args:{expected:saved.revision,committed:"10"}},new AbortController().signal);
    editor.edit(doc => ({...doc,viewport:{x:17,y:12,zoom:1}}),true);
    pending.resolve({...saved,encoding:"utf-8",revision:"10"});
    await result;
    expect(editor.store.getState().document.viewport.x).toBe(17);
    expect(replies).toEqual([expect.objectContaining({error:expect.stringContaining("冲突")})]);
  });

  it("首条消息无审批模式并在流中记录 runId", async () => {
    vi.spyOn(api, "request").mockImplementation(async config => {
      if (config.url === "/api/agent/create") {
        return ok({ file: "s1.jsonl", name: "新对话", messages: [] });
      }
      throw new Error("未预期请求: " + config.url);
    });
    const bodies: Record<string, unknown>[] = [];
    vi.spyOn(globalThis, "fetch").mockImplementation(async (_url, init) => {
      bodies.push(JSON.parse(String(init?.body)));
      return ndjsonResponse([
        { type: "session", file: "s1.jsonl", runId: "run-001" },
        { type: "text", blockId: "b1", delta: "已完成" },
        { type: "done" },
      ]);
    });

    const assistant = createAssistant(user.id, 9);
    try {
      await assistant.send({ prompt: "生成三张分镜", providerId: "p", modelId: "m" });
      expect(bodies).toHaveLength(1);
      expect(bodies[0]).toMatchObject({
        projectId: 9,
        sessionFile: "s1.jsonl",
      });
      expect(bodies[0]).not.toHaveProperty("approvalMode");
      expect(assistant.store.getState().threads["s1.jsonl"].running).toBe(false);
    } finally {
      assistant.dispose();
    }
  });

  it("点击停止时携带 runId 调用 POST /api/agent/stop 并中止流，且不再自动重放", async () => {
    let releaseStream!: () => void;
    const hold = new Promise<void>(resolve => { releaseStream = resolve; });
    const stopCalls: unknown[] = [];

    vi.spyOn(api, "request").mockImplementation(async config => {
      if (config.url === "/api/agent/get") {
        return ok({ file: "main.jsonl", name: "镜头", messages: [], running: false });
      }
      if (config.url === "/api/agent/stop" && config.method === "POST") {
        const body = config.data as Record<string, unknown>;
        expect(Object.keys(body).sort()).toEqual(["projectId", "runId", "sessionFile"]);
        stopCalls.push(body);
        return ok({ stopped: true });
      }
      throw new Error("未预期请求: " + config.url);
    });

    let streamAborted = false;
    vi.spyOn(globalThis, "fetch").mockImplementation(async (_url, init) => {
      init?.signal?.addEventListener("abort", () => { streamAborted = true; });
      return ndjsonResponse([
        { type: "session", file: "main.jsonl", runId: "run-stop-42" },
        { type: "text", blockId: "b1", delta: "正在生成" },
      ], hold);
    });

    const assistant = createAssistant(user.id, 9);
    try {
      await assistant.select("main.jsonl");
      const sending = assistant.send({ prompt: "继续生成", providerId: "p", modelId: "m" });
      await vi.waitFor(() => {
        expect(assistant.store.getState().threads["main.jsonl"].runId).toBe("run-stop-42");
      });

      await assistant.stop("main.jsonl");
      releaseStream();
      await sending;

      expect(streamAborted).toBe(true);
      expect(stopCalls).toEqual([{ projectId: 9, sessionFile: "main.jsonl", runId: "run-stop-42" }]);
      expect(assistant.store.getState().threads["main.jsonl"].running).toBe(false);
    } finally {
      assistant.dispose();
    }
  });

  it("页面离开触发 pagehide 时通过 keepalive fetch 发送 /api/agent/stop", async () => {
    let releaseStream!: () => void;
    const hold = new Promise<void>(resolve => { releaseStream = resolve; });
    vi.spyOn(api, "request").mockImplementation(async config => {
      if (config.url === "/api/agent/get") {
        return ok({ file: "main.jsonl", name: "镜头", messages: [], running: false });
      }
      return ok(null);
    });

    const fetchCalls: { url: string; init?: RequestInit }[] = [];
    vi.spyOn(globalThis, "fetch").mockImplementation(async (input, init) => {
      const url = String(input);
      fetchCalls.push({ url, init });
      if (url === "/api/agent") {
        return ndjsonResponse([
          { type: "session", file: "main.jsonl", runId: "run-leave-99" },
        ], hold);
      }
      return new Response(JSON.stringify({ code: 200, data: { stopped: true } }), {
        headers: { "Content-Type": "application/json" },
      });
    });

    const assistant = createAssistant(user.id, 9);
    try {
      await assistant.select("main.jsonl");
      const sending = assistant.send({ prompt: "生成", providerId: "p", modelId: "m" });
      await vi.waitFor(() => {
        expect(assistant.store.getState().threads["main.jsonl"].runId).toBe("run-leave-99");
      });

      window.dispatchEvent(new Event("pagehide"));
      releaseStream();
      await sending;

      const stopCall = fetchCalls.find(call => call.url === "/api/agent/stop");
      expect(stopCall).toBeDefined();
      expect(stopCall?.init?.method).toBe("POST");
      expect(stopCall?.init?.keepalive).toBe(true);
      expect(JSON.parse(String(stopCall?.init?.body))).toEqual({
        projectId: 9,
        sessionFile: "main.jsonl",
        runId: "run-leave-99",
      });
    } finally {
      assistant.dispose();
    }
  });

  it("普通问答防重且不发送生成决策", async () => {
    const answerPayloads: unknown[] = [];
    vi.spyOn(api, "request").mockImplementation(async config => {
      if (config.url === "/api/agent/get") {
        return ok({ file: "main.jsonl", name: "主对话", messages: [] });
      }
      if (config.url === "/api/agent/answer" && config.method === "POST") {
        answerPayloads.push(config.data);
        return ok({ answer: "确认生成" });
      }
      throw new Error("未预期请求: " + config.url);
    });

    const assistant = createAssistant(user.id, 9);
    try {
      await assistant.select("main.jsonl");
      await Promise.all([assistant.answer("call-ask-1", { answer: "海边" }), assistant.answer("call-ask-1", { answer: "海边" })]);
      expect(answerPayloads).toEqual([{ projectId: 9, callId: "call-ask-1", answer: "海边" }]);
    } finally {
      assistant.dispose();
    }
  });

  it("忽略旧协作事件并可停止本轮", async () => {
    let releaseStream!: () => void;
    const hold = new Promise<void>(resolve => { releaseStream = resolve; });
    const stopPayloads: unknown[] = [];

    vi.spyOn(api, "request").mockImplementation(async config => {
      if (config.url === "/api/agent/get") {
        return ok({ file: "main.jsonl", name: "主对话", messages: [], running: false });
      }
      if (config.url === "/api/agent/stop" && config.method === "POST") {
        stopPayloads.push(config.data);
        return ok({ stopped: true });
      }
      throw new Error("未预期请求: " + config.url);
    });
    vi.spyOn(globalThis, "fetch").mockImplementation(async () => ndjsonResponse([
      { type: "session", file: "main.jsonl", runId: "run-sub-stop" },
      { type: "subAgent", agent: { file: "sub.jsonl", parentFile: "main.jsonl", name: "编剧", task: "写分镜", status: "running" } },
    ], hold));

    const assistant = createAssistant(user.id, 9);
    try {
      await assistant.select("main.jsonl");
      const sending = assistant.send({ prompt: "委派编剧", providerId: "p", modelId: "m" });
      await vi.waitFor(() => {
        expect(assistant.store.getState().threads["main.jsonl"]?.runId).toBe("run-sub-stop");
      });

      expect(assistant.store.getState().threads["sub.jsonl"]).toBeUndefined();
      await assistant.stop("main.jsonl");
      releaseStream();
      await sending;

      expect(stopPayloads).toEqual([{ projectId: 9, sessionFile: "main.jsonl", runId: "run-sub-stop" }]);
    } finally {
      assistant.dispose();
    }
  });
});
