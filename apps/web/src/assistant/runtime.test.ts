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
      await assistant.send({prompt:expected.prompt,providerId:"studio",modelId:"write"});
      expect(calls).toEqual([[request.url, expected]]);
      expect(replies).toEqual([{projectId:8,callId:response.events[1].callId,result:"10"}]);
    } finally { assistant.dispose(); }
  });

  it.each([true,false])("准备生成在写入成功后才发布整批节点与连线，冲突 %s", async conflict => {
    const saved = canvas.reload.response.body.data;
    const files = projectFiles(8,user.id);
    const document = JSON.parse(saved.text);
    const editor = createEditor(files,"book.json",{...saved,document});
    const started = Promise.withResolvers<void>();
    const pending = Promise.withResolvers<string>();
    const stale = new Error("409");
    files.isRevisionConflict = error => error === stale;
    let version = 10;
    files.writeJsonSnapshot = async () => {
      started.resolve();
      return version++ === 10 ? pending.promise : String(version);
    };
    const replies:unknown[] = [];
    vi.spyOn(api,"request").mockImplementation(async config => {
      replies.push(config.data);
      return ok(true);
    });
    const shot = {nodeId:"next",mediaType:"video",count:1,providerId:"studio",modelId:"clip",prompt:"@海",
      parameters:{mentions:[{sourceId:"img",start:0,end:2}]}};
    const result = canvasCall(editor,user.id,{type:"canvasCall",callId:"prepare",name:"prepareGeneration",
      args:{shots:[shot]}},new AbortController().signal);
    await started.promise;
    const state = editor.store.getState;
    expect(state().document).toBe(document);
    expect(state().canUndo).toBe(false);
    editor.edit(doc => ({...doc,nodes:doc.nodes.map(node => node.id==="img" ?
      {...node,position:{x:900,y:300}} : node)}),true);
    const manual = state().document;
    if (conflict) pending.reject(stale);
    else pending.resolve("10");
    await result;
    if (conflict) {
      expect(replies[0]).toMatchObject({error:expect.any(String)});
      expect(state().document).toBe(manual);
    } else {
      expect(replies[0]).toMatchObject({result:{fileId:saved.fileId}});
      expect(state().document.nodes.at(-1)?.id).toBe("next");
      expect(state().document.edges.at(-1)).toMatchObject({source:"img",target:"next"});
      expect(state().document.nodes[1].position).toEqual({x:900,y:300});
      await editor.undo();
      expect(state().document).toEqual(manual);
    }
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

  it("审批后只确认已保存的目标，不由前端写恢复键，缺少目标时整批拒绝", async () => {
    const saved = canvas.reload.response.body.data;
    const files = projectFiles(8,user.id);
    const document = JSON.parse(saved.text);
    document.nodes[3].data.generation = {owner:user.id,key:"failed"};
    const editor = createEditor(files,"book.json",{...saved,document});
    const writes:unknown[] = [];
    files.writeJsonSnapshot = async (path,data,revision,fileId) => {
      writes.push({path,data,revision,fileId});
      return "10";
    };
    const replies:unknown[] = [];
    vi.spyOn(api,"request").mockImplementation(async config => {
      expect(config.url).toBe("/api/agent/canvasResult");
      replies.push(config.data);
      return ok(true);
    });
    const check = (nodeId:string) => canvasCall(editor,user.id,{type:"canvasCall",callId:"retry",name:"checkGeneration",
      args:{fileId:saved.fileId,revision:saved.revision,jobs:[{nodeId,key:"photo"},{nodeId:"v1",key:"movie"}]}},
      new AbortController().signal);
    await check("missing");
    expect(writes).toHaveLength(0);
    expect(replies[0]).toMatchObject({error:expect.any(String)});
    await check("img");
    expect(writes).toHaveLength(0);
    expect(editor.store.getState().document).toEqual(document);
    expect(replies[1]).toMatchObject({result:{fileId:saved.fileId,revision:saved.revision}});
    editor.edit(doc=>({...doc,viewport:{x:1,y:2,zoom:1}}));
    await check("img");
    expect(replies[2]).toMatchObject({error:expect.any(String)});
    expect(writes).toHaveLength(1);
  });

  it("助手保存期间人工新建同名节点，保留人工名称并更新批内提及及其位置", async () => {
    const saved = canvas.reload.response.body.data;
    const files = projectFiles(8,user.id);
    const editor = createEditor(files,"book.json",{...saved,document:JSON.parse(saved.text)});
    const started = Promise.withResolvers<void>();
    const pending = Promise.withResolvers<string>();
    let writes = 0;
    files.writeJsonSnapshot = async () => {
      started.resolve();
      return ++writes === 1 ? pending.promise : String(9+writes);
    };
    vi.spyOn(api,"request").mockImplementation(async () => ok(true));
    const shot = {count:1,providerId:"studio",modelId:"clip"};
    const result = canvasCall(editor,user.id,{type:"canvasCall",callId:"prepare",name:"prepareGeneration",
      args:{shots:[
        {...shot,nodeId:"photo",mediaType:"image",prompt:"岸",parameters:{}},
        {...shot,nodeId:"movie",mediaType:"video",prompt:"@图片@海",parameters:{mentions:[
          {sourceId:"photo",start:0,end:3},{sourceId:"img",start:3,end:5},
        ]}},
      ]}},new AbortController().signal);
    await started.promise;
    editor.edit(doc => ({...doc,nodes:[...doc.nodes,{id:"manual",type:"imageNode",width:304,height:178,
      position:{x:0,y:0},data:{label:"图片",prompt:"",parameters:{},mentions:[]}}]}),true);
    pending.resolve("10");
    await result;
    const {nodes} = editor.store.getState().document;
    expect(nodes.find(node => node.id==="manual")?.data?.label).toBe("图片");
    expect(nodes.find(node => node.id==="photo")?.data?.label).toBe("图片 1");
    expect(nodes.at(-1)?.data).toMatchObject({prompt:"@图片 1@海",mentions:[
      {sourceId:"photo",start:0,end:5},{sourceId:"img",start:5,end:7},
    ]});
    expect(writes).toBe(2);
  });

  it("新对话默认需审批；切换已有对话的审批模式调用 PATCH 且不触发生成或消费确认卡", async () => {
    const requestSpy = vi.spyOn(api, "request").mockImplementation(async config => {
      if (config.url === "/api/agent/get") {
        return ok({ file: "main.jsonl", name: "第一集", messages: [], approvalMode: "required" });
      }
      if (config.url === "/api/agent/approval-mode" && config.method === "PATCH") {
        const body = config.data as Record<string, unknown>;
        expect(Object.keys(body).sort()).toEqual(["approvalMode", "projectId", "sessionFile"]);
        return ok({ approvalMode: body.approvalMode });
      }
      if (config.url === "/api/agent/create") {
        return ok({ file: "fresh.jsonl", name: "新对话", messages: [], approvalMode: "required" });
      }
      throw new Error("未预期的请求: " + config.method + " " + config.url);
    });
    const fetchSpy = vi.spyOn(globalThis, "fetch");

    const assistant = createAssistant(user.id, 9);
    try {
      expect(assistant.store.getState().threads[""].approvalMode).toBe("required");
      await assistant.select("main.jsonl");
      expect(assistant.store.getState().threads["main.jsonl"].approvalMode).toBe("required");

      await assistant.setApprovalMode("main.jsonl", "autonomous");
      expect(assistant.store.getState().threads["main.jsonl"].approvalMode).toBe("autonomous");
      expect(requestSpy).toHaveBeenCalledWith(expect.objectContaining({
        method: "PATCH",
        url: "/api/agent/approval-mode",
        data: { projectId: 9, sessionFile: "main.jsonl", approvalMode: "autonomous" },
      }));
      expect(fetchSpy).not.toHaveBeenCalled();

      // 新建对话回到默认需审批；切回原对话保留已存模式。
      await assistant.select();
      expect(assistant.store.getState().active).toBe("fresh.jsonl");
      expect(assistant.store.getState().threads["fresh.jsonl"].approvalMode).toBe("required");

      requestSpy.mockImplementationOnce(async () => ok({
        file: "main.jsonl", name: "第一集", messages: [], approvalMode: "autonomous",
      }));
      await assistant.select("main.jsonl");
      expect(assistant.store.getState().threads["main.jsonl"].approvalMode).toBe("autonomous");
    } finally {
      assistant.dispose();
    }
  });

  it("未建会话前切到自主模式，首条消息带上 approvalMode 并在流中记录 runId", async () => {
    vi.spyOn(api, "request").mockImplementation(async config => {
      if (config.url === "/api/agent/create") {
        return ok({ file: "s1.jsonl", name: "新对话", messages: [], approvalMode: "required" });
      }
      throw new Error("未预期请求: " + config.url);
    });
    const bodies: Record<string, unknown>[] = [];
    vi.spyOn(globalThis, "fetch").mockImplementation(async (_url, init) => {
      bodies.push(JSON.parse(String(init?.body)));
      return ndjsonResponse([
        { type: "session", file: "s1.jsonl", runId: "run-001", approvalMode: "autonomous" },
        { type: "text", blockId: "b1", delta: "已完成" },
        { type: "done" },
      ]);
    });

    const assistant = createAssistant(user.id, 9);
    try {
      await assistant.setApprovalMode("", "autonomous");
      expect(assistant.store.getState().threads[""].approvalMode).toBe("autonomous");

      await assistant.send({ prompt: "生成三张分镜", providerId: "p", modelId: "m" });
      expect(bodies).toHaveLength(1);
      expect(bodies[0]).toMatchObject({
        projectId: 9,
        sessionFile: "s1.jsonl",
        approvalMode: "autonomous",
      });
      expect(assistant.store.getState().threads["s1.jsonl"].approvalMode).toBe("autonomous");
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
        return ok({ file: "main.jsonl", name: "镜头", messages: [], approvalMode: "autonomous", running: false });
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
        { type: "session", file: "main.jsonl", runId: "run-stop-42", approvalMode: "autonomous" },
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
        return ok({ file: "main.jsonl", name: "镜头", messages: [], approvalMode: "autonomous", running: false });
      }
      return ok(null);
    });

    const fetchCalls: { url: string; init?: RequestInit }[] = [];
    vi.spyOn(globalThis, "fetch").mockImplementation(async (input, init) => {
      const url = String(input);
      fetchCalls.push({ url, init });
      if (url === "/api/agent") {
        return ndjsonResponse([
          { type: "session", file: "main.jsonl", runId: "run-leave-99", approvalMode: "autonomous" },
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

  it("生成确认提交 decision 并始终携带主对话 sessionFile（含子助手卡片），且防重复提交", async () => {
    const answerPayloads: unknown[] = [];
    vi.spyOn(api, "request").mockImplementation(async config => {
      if (config.url === "/api/agent/get") {
        return ok({ file: "main.jsonl", name: "主对话", messages: [], approvalMode: "required" });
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
      // 模拟正在查看子助手对话时提交子助手的生成确认卡
      assistant.update("sub.jsonl", { file: "sub.jsonl", name: "分镜子助手", parentFile: "main.jsonl", messages: [], running: true });
      assistant.switchRelated("sub.jsonl");

      await Promise.all([
        assistant.decide("call-sub-1", "approve", "sub.jsonl"),
        assistant.decide("call-sub-1", "approve", "sub.jsonl"),
      ]);
      await assistant.decide("call-sub-1", "approve", "sub.jsonl");

      expect(answerPayloads).toEqual([{
        projectId: 9,
        sessionFile: "main.jsonl",
        callId: "call-sub-1",
        decision: "approve",
      }]);
      expect(Object.keys(answerPayloads[0] as object).sort()).toEqual(["callId", "decision", "projectId", "sessionFile"]);

      // 普通 askUser 仍沿用原字段，不含 decision
      await assistant.answer("call-ask-1", { answer: "海边" });
      expect(answerPayloads[1]).toEqual({ projectId: 9, callId: "call-ask-1", answer: "海边" });
      expect("decision" in (answerPayloads[1] as object)).toBe(false);
    } finally {
      assistant.dispose();
    }
  });

  it("切换审批模式失败时回滚原模式并提示错误；子对话点击停止仍停止主对话运行", async () => {
    let releaseStream!: () => void;
    const hold = new Promise<void>(resolve => { releaseStream = resolve; });
    const stopPayloads: unknown[] = [];

    vi.spyOn(api, "request").mockImplementation(async config => {
      if (config.url === "/api/agent/get") {
        return ok({ file: "main.jsonl", name: "主对话", messages: [], approvalMode: "required", running: false });
      }
      if (config.url === "/api/agent/approval-mode" && config.method === "PATCH") {
        throw new Error("无权限修改审批模式");
      }
      if (config.url === "/api/agent/stop" && config.method === "POST") {
        stopPayloads.push(config.data);
        return ok({ stopped: true });
      }
      throw new Error("未预期请求: " + config.url);
    });
    vi.spyOn(globalThis, "fetch").mockImplementation(async () => ndjsonResponse([
      { type: "session", file: "main.jsonl", runId: "run-sub-stop", approvalMode: "required" },
      { type: "subAgent", agent: { file: "sub.jsonl", parentFile: "main.jsonl", name: "编剧", task: "写分镜", status: "running" } },
    ], hold));

    const assistant = createAssistant(user.id, 9);
    try {
      await assistant.select("main.jsonl");
      await assistant.setApprovalMode("main.jsonl", "autonomous");
      expect(assistant.store.getState().threads["main.jsonl"].approvalMode).toBe("required");
      expect(assistant.store.getState().threads["main.jsonl"].problem).toContain("无权限修改审批模式");

      const sending = assistant.send({ prompt: "委派编剧", providerId: "p", modelId: "m" });
      await vi.waitFor(() => {
        expect(assistant.store.getState().threads["sub.jsonl"]?.parentFile).toBe("main.jsonl");
      });

      await assistant.stop("sub.jsonl");
      releaseStream();
      await sending;

      expect(stopPayloads).toEqual([{ projectId: 9, sessionFile: "main.jsonl", runId: "run-sub-stop" }]);
    } finally {
      assistant.dispose();
    }
  });
});
