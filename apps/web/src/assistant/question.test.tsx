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

describe("Question 普通追问", () => {
  beforeEach(() => {
    queryClient.clear();
    setSession(user, false);
  });

  afterEach(() => {
    cleanup();
    vi.restoreAllMocks();
  });

  it("普通追问仍可提交，存量生成卡没有授权按钮", async () => {
    const assistant = createAssistant(user.id, 10);
    const requests = vi.spyOn(api,"request").mockResolvedValue(ok({answer:"等车"}));
    const prompt = {callId:"abc",title:"地点",question:"在哪里？",options:["等车"]};
    const view = render(<Question assistant={assistant} prompt={prompt} />);
    fireEvent.click(screen.getByText("等车"));
    fireEvent.click(screen.getByText("提交回答"));
    await waitFor(() => expect(requests).toHaveBeenCalledTimes(1));
    view.rerender(<Question assistant={assistant} prompt={{...prompt, generation:[]}} />);
    expect(screen.queryByRole("button")).toBeNull();
    assistant.dispose();
  });
});
