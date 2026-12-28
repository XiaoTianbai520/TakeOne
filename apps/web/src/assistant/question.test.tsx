// @vitest-environment jsdom
import { cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { api, queryClient, setSession, type AuthUser } from "../session";
import { createAssistant } from "./runtime";
import { Question } from "./question";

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

describe("Question 生成确认卡与普通追问卡", () => {
  beforeEach(() => {
    queryClient.clear();
    setSession(user, false);
  });

  afterEach(() => {
    cleanup();
    vi.restoreAllMocks();
  });

  it("按镜头展示原始提示词换行空格、模型、参数、数量与关键帧说明，并以 decision 提交主对话 sessionFile", async () => {
    const payloads: unknown[] = [];
    vi.spyOn(api, "request").mockImplementation(async config => {
      payloads.push(config.data);
      return ok({ answer: "确认使用关键帧并生成" });
    });

    const assistant = createAssistant(user.id, 12);
    assistant.update("main.jsonl", { file: "main.jsonl", name: "主对话", messages: [], approvalMode: "required" });
    assistant.update("sub.jsonl", { file: "sub.jsonl", name: "分镜子助手", parentFile: "main.jsonl", messages: [] });
    assistant.switchRelated("sub.jsonl");

    const rawPrompt = "  @海面，夜雨。\n远景  ";
    try {
      render(<Question
        assistant={assistant}
        sessionFile="sub.jsonl"
        subAgentName="分镜子助手"
        prompt={{
          callId: "call-frame-1",
          title: "生成确认",
          question: "请核对本次生成内容。",
          options: ["确认使用关键帧并生成", "拒绝", "跳过"],
          generation: [{
            nodeId: "shot-1",
            mediaType: "image",
            providerId: "theatre",
            modelId: "drawing",
            modelLabel: "绘画",
            prompt: rawPrompt,
            parameters: { ratio: "16:9", size: "2K" },
            count: 2,
            references: ["海面 · 视频主体"],
            frames: [{ sourceId: "sea", name: "海面", sha256: "abc", jpeg: "Zm9v" }],
          }],
        }}
      />);

      const card = screen.getByRole("region", { name: "生成确认" });
      expect(card.textContent).toContain("子助手 · 分镜子助手");
      expect(card.textContent).toContain("图片 · 请求 2 张");
      expect(card.textContent).toContain("绘画");
      expect(card.textContent).toContain("16:9");
      expect(card.textContent).toContain("2K");
      expect(card.textContent).toContain("海面 · 视频主体");
      expect(card.textContent).toContain("作为图片参考");
      expect(screen.getByLabelText("提示词原文").textContent).toBe(rawPrompt);
      expect(screen.getByRole("img", { name: "海面 · 视频关键帧" })).toBeTruthy();

      const approveBtn = screen.getByRole("button", { name: "确认使用关键帧并生成" });
      expect(screen.getByRole("button", { name: "拒绝" })).toBeTruthy();
      expect(screen.getByRole("button", { name: "跳过" })).toBeTruthy();
      expect(screen.getByRole("button", { name: "取消" })).toBeTruthy();

      fireEvent.click(approveBtn);
      fireEvent.click(approveBtn);

      await waitFor(() => {
        expect(screen.getByRole("status").textContent).toContain("确认使用关键帧并生成");
      });
      expect(payloads).toEqual([{
        projectId: 12,
        sessionFile: "main.jsonl",
        callId: "call-frame-1",
        decision: "approve",
      }]);
    } finally {
      assistant.dispose();
    }
  });

  it("拒绝和取消分别提交 reject / cancel，且服务端返回过期错误时明确提示需重新确认", async () => {
    const payloads: unknown[] = [];
    vi.spyOn(api, "request").mockImplementation(async config => {
      const body = config.data as { callId?: string; decision?: string };
      payloads.push(body);
      if (body.callId === "call-expired") {
        throw new Error("生成确认不存在或已结束");
      }
      return ok({ answer: body.decision === "reject" ? "拒绝" : "取消" });
    });

    const assistant = createAssistant(user.id, 12);
    assistant.update("main.jsonl", { file: "main.jsonl", name: "主对话", messages: [], approvalMode: "required" });
    assistant.switchRelated("main.jsonl");

    const shot = {
      nodeId: "shot-2",
      mediaType: "video" as const,
      providerId: "studio",
      modelId: "clip",
      modelLabel: "镜头",
      prompt: "推进特写",
      parameters: { duration: 6 },
      count: 1,
    };

    try {
      const { rerender } = render(<Question
        assistant={assistant}
        sessionFile="main.jsonl"
        prompt={{ callId: "call-reject", title: "生成确认", question: "请确认", generation: [shot] }}
      />);
      fireEvent.click(screen.getByRole("button", { name: "拒绝" }));
      await waitFor(() => expect(screen.getByRole("status").textContent).toContain("拒绝"));

      rerender(<Question
        assistant={assistant}
        sessionFile="main.jsonl"
        prompt={{ callId: "call-cancel", title: "生成确认", question: "请确认", generation: [shot] }}
      />);
      fireEvent.click(screen.getByRole("button", { name: "取消" }));
      await waitFor(() => expect(screen.getByRole("status").textContent).toContain("取消"));

      rerender(<Question
        assistant={assistant}
        sessionFile="main.jsonl"
        prompt={{ callId: "call-expired", title: "生成确认", question: "请确认", generation: [shot] }}
      />);
      fireEvent.click(screen.getByRole("button", { name: "确认生成" }));
      await waitFor(() => {
        expect(screen.getByRole("alert").textContent).toContain("生成确认不存在或已结束");
      });

      expect(payloads).toEqual([
        { projectId: 12, sessionFile: "main.jsonl", callId: "call-reject", decision: "reject" },
        { projectId: 12, sessionFile: "main.jsonl", callId: "call-cancel", decision: "cancel" },
        { projectId: 12, sessionFile: "main.jsonl", callId: "call-expired", decision: "approve" },
      ]);
    } finally {
      assistant.dispose();
    }
  });
});
