// @vitest-environment jsdom
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { api, queryClient, setSession, type AuthUser } from "../session";
import { createAssistant } from "./runtime";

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
