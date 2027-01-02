// @vitest-environment jsdom
import { QueryClientProvider } from "@tanstack/react-query";
import { cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { createEditor, EditorContext, type CanvasEditor } from "../canvas/editor";
import { projectFiles } from "../canvas/files";
import canvas from "../../../../docs/api/122/canvas.json";
import { SettingsContext, type Settings } from "../settings/store";
import { api, queryClient, setSession, type AuthUser } from "../session";
import { createAssistant } from "./runtime";
import { Conversation } from "./conversation";
import { PlanProgress } from "./planProgress";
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

describe("Conversation 生成计划、子助手确认与停止交互", () => {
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

  it("不展示审批模式开关，子助手生成仍绑定主对话确认", async () => {
    const requests: { method?: string; url?: string; data?: unknown }[] = [];
    vi.spyOn(api, "request").mockImplementation(async config => {
      requests.push({ method: config.method, url: config.url, data: config.data });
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

      expect(screen.queryByRole("button", { name: "切换审批模式" })).toBeNull();

      // 子助手的待确认卡在主对话中内联可见
      const cards = screen.getAllByRole("region", { name: "生成确认" });
      expect(cards.some(card => card.textContent?.includes("子助手 · 分镜子助手"))).toBe(true);

      expect(requests).toEqual([]);
      expect(fetchSpy).not.toHaveBeenCalled();
      expect(assistant.store.getState().answers["call-main-1"]).toBeUndefined();
      expect(assistant.store.getState().answers["call-sub-2"]).toBeUndefined();

      // 点击子助手确认卡的「开始全部生成」时仍携带主对话 sessionFile
      const subCard = screen.getAllByRole("region", { name: "生成确认" }).find(c => c.textContent?.includes("分镜子助手"))!;
      const approveSub = Array.from(subCard.querySelectorAll("button")).find(b => b.textContent?.includes("开始全部生成"))!;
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

  it("计划已受理但生成工具回执断流，恢复后能查看进度和取消剩余任务，不重发对话", async () => {
    const saved = canvas.reload.response.body.data;
    const editor = createEditor(projectFiles(8, user.id), "book.json", { ...saved, document: JSON.parse(saved.text) });
    const assistant = createAssistant(user.id, 8, () => editor);
    const session = { file: "shots.jsonl", name: "分镜", running: false };
    const lookups: unknown[] = [];
    let accepted = false;
    vi.spyOn(api, "request").mockImplementation(async config => {
      if (config.url === "/api/ai/media/plans") {
        lookups.push(config.params);
        return ok(accepted ? [
          { planId: "batch", nodeId: "img", mediaType: "image", status: "running" },
          { planId: "batch", nodeId: "v1", mediaType: "video", status: "waiting" },
        ] : []);
      }
      if (config.url === "/api/agent/create") return ok({ ...session, messages: [] });
      if (config.url === "/api/agent/get") return ok({ ...session, messages: [
        { role: "user", id: "u", content: "生成分镜" }, { role: "assistant", id: "a", content: "已受理" },
      ] });
      throw new Error("未预期请求 " + config.url);
    });
    const send = vi.spyOn(globalThis, "fetch").mockImplementation(async () => {
      accepted = true;
      return new Response(JSON.stringify({ type: "session", file: session.file, runId: "run-shots" }) + "\n");
    });
    try {
      render(<QueryClientProvider client={queryClient}>
        <EditorContext.Provider value={editor}><PlanProgress owner={user.id} /></EditorContext.Provider>
      </QueryClientProvider>);
      const target = { projectId: 8, fileId: saved.fileId };
      await waitFor(() => expect(lookups).toEqual([target]));
      expect(screen.queryByLabelText("生成进度")).toBeNull();
      await assistant.send({ prompt: "生成分镜", providerId: "local", modelId: "studio" });
      fireEvent.click(await screen.findByText("后台生成 · 0/2"));
      expect(screen.getByRole("button", { name: "取消剩余任务" })).toBeDefined();
      expect(lookups).toEqual([target, target]);
      expect(send).toHaveBeenCalledTimes(1);
    } finally {
      assistant.dispose();
    }
  });

  it("新建对话不再选择模式，切入运行中的子对话仍可直接停止执行", async () => {
    const stopPayloads: unknown[] = [];
    vi.spyOn(api, "request").mockImplementation(async config => {
      if (config.url === "/api/agent/create") {
        return ok({ file: "fresh.jsonl", name: "新对话", messages: [] });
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

      // 新建对话后仍无审批开关
      fireEvent.click(screen.getByRole("button", { name: "新建对话" }));
      await waitFor(() => {
        expect(assistant.store.getState().active).toBe("fresh.jsonl");
        expect(screen.queryByRole("button", { name: "切换审批模式" })).toBeNull();
      });
      expect(screen.queryByRole("button", { name: "本次选材" })).toBeNull();
    } finally {
      assistant.dispose();
    }
  });
});
