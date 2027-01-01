// @vitest-environment jsdom
import { QueryClientProvider } from "@tanstack/react-query";
import { cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { EditorContext, type CanvasEditor } from "../canvas/editor";
import { SettingsContext, type Settings } from "../settings/store";
import { api, queryClient, setSession, type AuthUser } from "../session";
import { createAssistant } from "./runtime";
import { Conversation } from "./conversation";
import { localFile } from "./attachments";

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

const stubEditor = { path: "第一幕.json" } as unknown as CanvasEditor;
const stubSettings: Settings = {
  providers: [{ id: "local", label: "本地", enabled: true, models: [{ id: "studio", label: "测试模型" }] }],
};

it("在发送前提示超限图片，视频附件不套用对话图片的限制", () => {
  const file = new File(["x"], "参考.png", { type: "image/png" });
  const limit = 10 * 1024 * 1024;
  const size = vi.spyOn(file, "size", "get").mockReturnValue(limit);
  expect(localFile(file).kind).toBe("media");
  size.mockReturnValue(limit + 1);
  expect(() => localFile(file)).toThrow("10 MiB");
  const clip = new File(["x"], "视频.mp4", { type: "video/mp4" });
  vi.spyOn(clip, "size", "get").mockReturnValue(limit + 1);
  expect(localFile(clip).kind).toBe("media");
});

describe("Conversation 对话内审批切换、子助手确认与停止交互", () => {
  beforeEach(() => {
    // jsdom 缺少 ResizeObserver / matchMedia 时提供最小垫片供虚拟列表与 Ant Design X 挂载。
    if (!globalThis.ResizeObserver) {
      globalThis.ResizeObserver = class {
        observe() {}
        unobserve() {}
        disconnect() {}
      };
    }
    if (!window.matchMedia) {
      window.matchMedia = () => ({
        matches: false,
        media: "",
        onchange: null,
        addListener() {},
        removeListener() {},
        addEventListener() {},
        removeEventListener() {},
        dispatchEvent: () => false,
      });
    }
    sessionStorage.clear();
    queryClient.clear();
    setSession(user, false);
    queryClient.setQueryData(["settings", user.id], {
      providers: [{ id: "local", label: "本地", enabled: true, models: [{ id: "studio", label: "测试模型" }] }],
    });
  });

  afterEach(() => {
    cleanup();
    vi.restoreAllMocks();
  });

  it("输入框旁展示审批模式切换，切换自主模式提示费用且不自动批准待确认卡，且不存在旧自主任务界面", async () => {
    const requests: { method?: string; url?: string; data?: unknown }[] = [];
    vi.spyOn(api, "request").mockImplementation(async config => {
      requests.push({ method: config.method, url: config.url, data: config.data });
      if (config.url === "/api/agent/approval-mode" && config.method === "PATCH") {
        const body = config.data as { approvalMode: string };
        return ok({ approvalMode: body.approvalMode });
      }
      if (config.url === "/api/agent/answer" && config.method === "POST") {
        return ok({ answer: "确认生成" });
      }
      return ok([]);
    });
    const fetchSpy = vi.spyOn(globalThis, "fetch");

    const assistant = createAssistant(user.id, 15, () => stubEditor);
    assistant.update("main.jsonl", {
      file: "main.jsonl",
      name: "分镜对话",
      approvalMode: "required",
      running: true,
      runId: "run-999",
      subAgents: [{ file: "sub.jsonl", parentFile: "main.jsonl", name: "分镜子助手", task: "出图", status: "inputRequired" }],
      messages: [{
        id: "m1",
        role: "assistant",
        content: "",
        streaming: true,
        parts: [{
          id: "t1",
          type: "tool",
          tool: {
            id: "t1",
            name: "generateImage",
            status: "running",
            question: {
              callId: "call-main-1",
              title: "生成确认",
              question: "请核对主镜头",
              options: ["确认生成", "拒绝"],
              generation: [{
                nodeId: "shot-main",
                mediaType: "image",
                providerId: "studio",
                modelId: "img",
                modelLabel: "绘影",
                prompt: "雨夜月台",
                parameters: { ratio: "16:9" },
                count: 1,
              }],
            },
          },
        }],
      }],
    });
    assistant.update("sub.jsonl", {
      file: "sub.jsonl",
      parentFile: "main.jsonl",
      name: "分镜子助手",
      running: true,
      messages: [{
        id: "sm1",
        role: "assistant",
        content: "",
        streaming: true,
        parts: [{
          id: "st1",
          type: "tool",
          tool: {
            id: "st1",
            name: "generateVideo",
            status: "running",
            question: {
              callId: "call-sub-2",
              title: "生成确认",
              question: "请核对子镜头",
              options: ["确认生成", "拒绝"],
              generation: [{
                nodeId: "shot-sub",
                mediaType: "video",
                providerId: "studio",
                modelId: "vid",
                modelLabel: "影动",
                prompt: "列车驶入",
                parameters: { duration: 6 },
                count: 1,
              }],
            },
          },
        }],
      }],
    });
    assistant.switchRelated("main.jsonl");

    try {
      render(
        <QueryClientProvider client={queryClient}>
          <SettingsContext.Provider value={stubSettings}>
            <EditorContext.Provider value={stubEditor}>
              <Conversation assistant={assistant} close={() => {}} />
            </EditorContext.Provider>
          </SettingsContext.Provider>
        </QueryClientProvider>,
      );

      // 无任何旧自主任务栏或次数上限 UI
      expect(screen.queryByRole("region", { name: "自主任务" })).toBeNull();
      expect(screen.queryByText(/仅授权本次任务|启动自主任务|追加并继续|停止自主任务/)).toBeNull();
      expect(screen.queryByLabelText("图片次数")).toBeNull();

      // 输入框旁存在审批模式切换器，默认「需审批」
      const switcher = screen.getByRole("button", { name: "切换审批模式" });
      expect(switcher.textContent).toContain("需审批");

      // 子助手的待确认卡在主对话中内联可见
      const cards = screen.getAllByRole("region", { name: "生成确认" });
      expect(cards.some(card => card.textContent?.includes("子助手 · 分镜子助手"))).toBe(true);

      // 打开菜单检查两种模式说明（含费用、切回/停止、删除与私人分享仍需确认）
      fireEvent.click(switcher);
      const autonomousOption = await screen.findByRole("menuitemradio", { name: /自主模式/ });
      expect(autonomousOption.textContent).toContain("费用");
      expect(autonomousOption.textContent).toContain("删除");
      expect(autonomousOption.textContent).toContain("分享");

      // 切换到自主模式：仅调用 PATCH，绝不自动批准待确认卡，也不发起 POST /api/agent
      fireEvent.click(autonomousOption);
      await waitFor(() => {
        expect(switcher.textContent).toContain("自主模式");
      });
      expect(requests).toEqual([{
        method: "PATCH",
        url: "/api/agent/approval-mode",
        data: { projectId: 15, sessionFile: "main.jsonl", approvalMode: "autonomous" },
      }]);
      expect(fetchSpy).not.toHaveBeenCalled();
      expect(assistant.store.getState().answers["call-main-1"]).toBeUndefined();
      expect(assistant.store.getState().answers["call-sub-2"]).toBeUndefined();
      expect(screen.getByText(/持续生成可能产生供应商费用/)).toBeTruthy();

      // 点击子助手确认卡的「确认生成」时仍携带主对话 sessionFile
      const subCard = screen.getAllByRole("region", { name: "生成确认" }).find(c => c.textContent?.includes("分镜子助手"))!;
      const approveSub = Array.from(subCard.querySelectorAll("button")).find(b => b.textContent?.includes("确认生成"))!;
      fireEvent.click(approveSub);
      await waitFor(() => {
        expect(requests.some(r => r.url === "/api/agent/answer")).toBe(true);
      });
      expect(requests.at(-1)?.data).toEqual({
        projectId: 15,
        sessionFile: "main.jsonl",
        callId: "call-sub-2",
        decision: "approve",
      });

      // 执行中存在清晰可见的「停止执行」按钮
      const stopBtn = screen.getByRole("button", { name: "停止执行" });
      fireEvent.click(stopBtn);
      await waitFor(() => {
        expect(requests.some(r => r.url === "/api/agent/stop")).toBe(true);
      });
      expect(requests.find(r => r.url === "/api/agent/stop")?.data).toEqual({
        projectId: 15,
        sessionFile: "main.jsonl",
        runId: "run-999",
      });
      expect(requests.some(r => String(r.url).includes("/api/agent/tasks"))).toBe(false);
    } finally {
      assistant.dispose();
    }
  });

  it("新建对话重置审批模式为默认需审批，切入运行中的子对话仍可直接停止执行", async () => {
    const stopPayloads: unknown[] = [];
    vi.spyOn(api, "request").mockImplementation(async config => {
      if (config.url === "/api/agent/create") {
        return ok({ file: "fresh.jsonl", name: "新对话", messages: [], approvalMode: "required" });
      }
      if (config.url === "/api/agent/stop" && config.method === "POST") {
        stopPayloads.push(config.data);
        return ok({ stopped: true });
      }
      return ok([]);
    });

    const assistant = createAssistant(user.id, 15, () => stubEditor);
    assistant.update("main.jsonl", {
      file: "main.jsonl",
      name: "自主对话",
      approvalMode: "autonomous",
      running: true,
      runId: "run-parent-7",
      subAgents: [{ file: "sub.jsonl", parentFile: "main.jsonl", name: "编剧", task: "写戏", status: "running" }],
      messages: [],
    });
    assistant.update("sub.jsonl", {
      file: "sub.jsonl",
      parentFile: "main.jsonl",
      name: "编剧",
      running: true,
      messages: [],
    });
    assistant.switchRelated("sub.jsonl");

    try {
      render(
        <QueryClientProvider client={queryClient}>
          <SettingsContext.Provider value={stubSettings}>
            <EditorContext.Provider value={stubEditor}>
              <Conversation assistant={assistant} close={() => {}} />
            </EditorContext.Provider>
          </SettingsContext.Provider>
        </QueryClientProvider>,
      );

      // 子对话中可见停止执行与返回主对话
      fireEvent.click(screen.getByRole("button", { name: "停止执行" }));
      await waitFor(() => {
        expect(stopPayloads).toEqual([{ projectId: 15, sessionFile: "main.jsonl", runId: "run-parent-7" }]);
      });

      // 新建对话后回到默认需审批
      fireEvent.click(screen.getByRole("button", { name: "新建对话" }));
      await waitFor(() => {
        expect(screen.getByRole("button", { name: "切换审批模式" }).textContent).toContain("需审批");
      });
      expect(screen.queryByRole("button", { name: "本次选材" })).toBeNull();
    } finally {
      assistant.dispose();
    }
  });
});
