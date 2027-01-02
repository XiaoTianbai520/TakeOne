// @vitest-environment jsdom
import { QueryClientProvider } from "@tanstack/react-query";
import { cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { EditorContext, type CanvasEditor } from "../canvas/editor";
import { SettingsContext, type Settings } from "../settings/store";
import { api, queryClient, setSession, type AuthUser } from "../session";
import { createAssistant } from "./runtime";
import { Conversation } from "./conversation";
import { StoryboardCard } from "./storyboard";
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

describe("Conversation 分镜审核与停止", () => {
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

  it("三镜头编辑、重排、重开仅在确认后提交编排，保留消息草稿", async () => {
    const editor = { ...stubEditor, fileId: "f", revision: () => "1" } as CanvasEditor;
    const assistant = createAssistant(user.id, 15, () => editor);
    assistant.update("main.jsonl", { file:"main.jsonl", name:"列车", messages:[], draft:"草稿" });
    assistant.store.setState({ active:"main.jsonl" });
    const send = vi.spyOn(assistant, "send").mockResolvedValue(undefined);
    const shots = ["列车进站","少女等车","走向车门"].map(description => ({ description, duration:5 }));
    const result = JSON.stringify({id:"draft",path:editor.path,fileId:"f",revision:"1",shots});
    const card = () => render(<SettingsContext.Provider value={stubSettings}>
      <EditorContext.Provider value={editor}>
        <StoryboardCard assistant={assistant} file="main.jsonl" result={result} />
      </EditorContext.Provider>
    </SettingsContext.Provider>);
    const view = card();
    fireEvent.change(screen.getByLabelText("镜头 2 描述"), {target:{value:"撑伞等待"}});
    fireEvent.change(screen.getByLabelText("镜头 2 时长"), {target:{value:"6"}});
    fireEvent.click(screen.getByLabelText("上移镜头 2"));
    view.unmount();
    card();
    expect(screen.getByDisplayValue("撑伞等待").getAttribute("aria-label")).toBe("镜头 1 描述");
    expect(send).not.toHaveBeenCalled();
    fireEvent.click(screen.getByRole("button",{name:"确认编排"}));
    await waitFor(() => expect(send).toHaveBeenCalledWith(expect.objectContaining({
      operation:"arrange", confirmedStoryboard:{id:"draft",shots:[{description:"撑伞等待",duration:6},shots[0],shots[2]]},
    })));
    assistant.dispose();
  });

  it("历史子对话不提供协作或计划入口，主对话可停止", async () => {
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
    assistant.store.setState({ active:"main.jsonl" });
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

      expect(screen.queryByLabelText("子助手进度")).toBeNull();
      expect(screen.queryByLabelText("生成进度")).toBeNull();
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
