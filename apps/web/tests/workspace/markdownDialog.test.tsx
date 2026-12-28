// @vitest-environment jsdom
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from "vitest";
import { AssistantHandoffContext } from "@/assistant/handoff";
import type { CanvasTextRef } from "@/lib/canvasText";
import { MarkdownDialog } from "@/markdown/dialog";
import { TextTransferDialog } from "@/markdown/transferDialog";
import type { ProjectFiles } from "@/canvas/files";

const {
  saveMock,
  copyMock,
  prepareShareMock,
  confirmShareMock,
  cancelShareMock,
  canvasEntriesMock,
} = vi.hoisted(() => ({
  saveMock: vi.fn(),
  copyMock: vi.fn(),
  prepareShareMock: vi.fn(),
  confirmShareMock: vi.fn(),
  cancelShareMock: vi.fn(),
  canvasEntriesMock: vi.fn(),
}));

vi.mock("@/lib/canvasText", async importOriginal => {
  const original = await importOriginal<typeof import("@/lib/canvasText")>();
  return {
    ...original,
    saveCanvasText: saveMock,
    copyCanvasText: copyMock,
    prepareTextShare: prepareShareMock,
    confirmTextShare: confirmShareMock,
    cancelTextShare: cancelShareMock,
  };
});

vi.mock("@/projects", () => ({
  useProjects: () => ({
    data: [
      { id: 8, name: "本项目", role: "owner", memberCount: 2, ownerUsername: "a", ownerNickname: "林晓" },
      { id: 9, name: "跨项目剧集", role: "editor", memberCount: 3, ownerUsername: "b", ownerNickname: "夏禾" },
    ],
  }),
}));

vi.mock("@/session", () => ({
  errorText: (err: unknown) => (err instanceof Error ? err.message : String(err)),
  queryClient: { invalidateQueries: vi.fn() },
  useUser: () => ({ id: 1, username: "author", nickname: "林晓", role: "user", status: "active", helloCompleted: true }),
}));

vi.mock("@/canvas/files", () => ({
  projectFiles: (projectId: number) => ({ projectId }),
  canvasEntries: canvasEntriesMock,
}));

const source: CanvasTextRef = {
  kind: "canvasText",
  canvas: { projectId: 8, path: "book.json", fileId: "canvas-1", revision: "2" },
  nodeId: "story",
  fileId: "body-1",
  revision: "1",
};

const fakeFiles = { projectId: 8 } as unknown as ProjectFiles;

function renderWithQuery(node: React.ReactNode) {
  const client = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  return render(<QueryClientProvider client={client}>{node}</QueryClientProvider>);
}

describe("长文编辑器与跨画布分享确认", () => {
  beforeAll(() => {
    if (!Range.prototype.getClientRects) {
      Range.prototype.getClientRects = () => ({ length: 0, item: () => null, [Symbol.iterator]: function* () {} } as unknown as DOMRectList);
    }
    if (!Range.prototype.getBoundingClientRect) {
      Range.prototype.getBoundingClientRect = () => new DOMRect(0, 0, 0, 0);
    }
    if (!Element.prototype.getClientRects) {
      Element.prototype.getClientRects = () => ({ length: 0, item: () => null, [Symbol.iterator]: function* () {} } as unknown as DOMRectList);
    }
  });

  beforeEach(() => {
    saveMock.mockReset();
    copyMock.mockReset();
    prepareShareMock.mockReset();
    confirmShareMock.mockReset();
    cancelShareMock.mockReset();
    canvasEntriesMock.mockReset();
  });

  afterEach(() => {
    cleanup();
  });

  it("显示章节目录、支持全文搜索，并按章向助手交付 S 与 UTF-16 range", async () => {
    const book = "# 第一章 启程\n雨夜列车出发。\n# 终章 归来\n归来🌙与星辰。";
    const attachCanvasText = vi.fn();
    const onClose = vi.fn();

    renderWithQuery(
      <AssistantHandoffContext value={{ attachCanvasText }}>
        <MarkdownDialog
          files={fakeFiles}
          path="assets/story/content.md"
          title="长篇小说"
          ariaLabel="编辑正文"
          loadSource={async () => ({ source, text: book })}
          onClose={onClose}
        />
      </AssistantHandoffContext>,
    );

    await screen.findByRole("button", { name: "跳转到 终章 归来" });
    expect(screen.getByRole("button", { name: "跳转到 第一章 启程" })).toBeTruthy();

    // 点击目录跳转到终章
    fireEvent.click(screen.getByRole("button", { name: "跳转到 终章 归来" }));

    // 全文搜索命中末章关键字
    const searchInput = screen.getByLabelText("全文搜索");
    fireEvent.change(searchInput, { target: { value: "归来🌙" } });
    await waitFor(() => {
      expect(screen.getByText("1/1")).toBeTruthy();
    });

    // 按章或选段交给助手：发送 S + 终章 UTF-16 range，且不把全文塞入提示词
    fireEvent.click(screen.getByRole("button", { name: "按章或选段交给助手" }));
    await waitFor(() => {
      expect(attachCanvasText).toHaveBeenCalledTimes(1);
    });
    const [attachedRef, attachedLabel, scopeLabel] = attachCanvasText.mock.calls[0];
    expect(attachedRef.kind).toBe("canvasText");
    expect(attachedRef.nodeId).toBe("story");
    expect(attachedRef.range).toEqual({
      start: book.indexOf("# 终章 归来"),
      end: book.length,
    });
    expect(book.slice(attachedRef.range.start, attachedRef.range.end)).toBe("# 终章 归来\n归来🌙与星辰。");
    expect(attachedLabel).toBe("长篇小说");
    expect(scopeLabel).toContain("终章 归来");
    expect(onClose).toHaveBeenCalled();
  });

  it("跨项目分享必须先 prepare 展示项目、成员与实际选段，取消调用 cancel，确认调用 confirm", async () => {
    canvasEntriesMock.mockResolvedValue([
      { path: "第二集.json", id: "target-canvas", revision: "5", name: "第二集.json", type: "file" },
    ]);
    prepareShareMock.mockResolvedValue({
      token: "share-tok-1",
      expiresAt: "2026-12-28T13:00:00Z",
      projectName: "跨项目剧集",
      members: ["林晓", "夏禾", "顾明"],
      source: { ...source, range: { start: 0, end: 11 } },
      text: "# 终章 归来\n归来🌙",
      canvas: { projectId: 9, path: "第二集.json", fileId: "target-canvas", revision: "5" },
      label: "终章选段",
      position: { x: 160, y: 120 },
    });
    cancelShareMock.mockResolvedValue(null);
    confirmShareMock.mockResolvedValue({
      ...source,
      canvas: { projectId: 9, path: "第二集.json", fileId: "target-canvas", revision: "6" },
      nodeId: "new-node",
    });

    const onClose = vi.fn();
    renderWithQuery(
      <TextTransferDialog
        mode="copy"
        source={source}
        fullText="# 第一章\n正文\n# 终章 归来\n归来🌙"
        defaultRange={{ start: 10, end: 21 }}
        defaultScopeLabel="章节「终章 归来」"
        defaultLabel="终章选段"
        currentProjectId={8}
        onClose={onClose}
      />,
    );

    // 选择跨项目目标
    fireEvent.click(screen.getByRole("button", { name: "跨项目剧集" }));
    const targetCanvasBtn = await screen.findByRole("button", { name: "第二集" });
    fireEvent.click(targetCanvasBtn);

    // 预检分享范围
    fireEvent.click(screen.getByRole("button", { name: "下一步" }));
    await screen.findByText("林晓、夏禾、顾明");
    expect(screen.getByText(/跨项目剧集/)).toBeTruthy();
    expect(screen.getByText(/归来🌙/)).toBeTruthy();
    expect(prepareShareMock).toHaveBeenCalledTimes(1);

    // 取消必须触发 cancelTextShare，不能调用 confirmTextShare
    fireEvent.click(screen.getByRole("button", { name: "取消" }));
    await waitFor(() => {
      expect(cancelShareMock).toHaveBeenCalledWith("share-tok-1");
    });
    expect(confirmShareMock).not.toHaveBeenCalled();
  });

  it("跨项目分享确认时只提交 token 与 confirm:true，调用 confirmTextShare", async () => {
    canvasEntriesMock.mockResolvedValue([
      { path: "第二集.json", id: "target-canvas", revision: "5", name: "第二集.json", type: "file" },
    ]);
    prepareShareMock.mockResolvedValue({
      token: "share-tok-2",
      expiresAt: "2026-12-28T13:00:00Z",
      projectName: "跨项目剧集",
      members: ["林晓", "夏禾"],
      source,
      text: "全文内容",
      canvas: { projectId: 9, path: "第二集.json", fileId: "target-canvas", revision: "5" },
      label: "完整副本",
      position: { x: 160, y: 120 },
    });
    confirmShareMock.mockResolvedValue({
      ...source,
      canvas: { projectId: 9, path: "第二集.json", fileId: "target-canvas", revision: "6" },
      nodeId: "new-node-2",
    });
    const onDone = vi.fn();
    const onClose = vi.fn();
    renderWithQuery(
      <TextTransferDialog
        mode="copy"
        source={source}
        fullText="全文内容"
        defaultLabel="完整副本"
        currentProjectId={8}
        onDone={onDone}
        onClose={onClose}
      />,
    );

    fireEvent.click(screen.getByRole("button", { name: "跨项目剧集" }));
    fireEvent.click(await screen.findByRole("button", { name: "第二集" }));
    fireEvent.click(screen.getByRole("button", { name: "下一步" }));
    await screen.findByText("林晓、夏禾");

    fireEvent.click(screen.getByRole("button", { name: "确认分享到画布" }));
    await waitFor(() => {
      expect(confirmShareMock).toHaveBeenCalledWith("share-tok-2");
    });
    expect(onDone).toHaveBeenCalledWith(expect.objectContaining({ nodeId: "new-node-2" }));
    expect(onClose).toHaveBeenCalled();
  });

  it("长文超过 12 章时显示全部章节并支持筛选，可直接选择第 20 章（末章）", async () => {
    const chapters = Array.from({ length: 19 }, (_, idx) => `# 第 ${idx + 1} 章 序幕${idx + 1}\n正文内容 ${idx + 1}。`).join("\n");
    const longBook = `${chapters}\n# 第 20 章 末章归来\n最后的月光🌙。`;
    const onClose = vi.fn();

    renderWithQuery(
      <TextTransferDialog
        mode="split"
        source={source}
        fullText={longBook}
        defaultLabel="末章节点"
        currentProjectId={8}
        onClose={onClose}
      />,
    );

    // 第 20 章（末章）必须直接可见（不再被 12 章上限截断）
    expect(screen.getByRole("button", { name: "第 20 章 末章归来" })).toBeTruthy();

    // 使用章节筛选框快速定位末章
    const filterInput = screen.getByLabelText("筛选章节");
    fireEvent.change(filterInput, { target: { value: "末章归来" } });
    expect(screen.queryByRole("button", { name: "第 1 章 序幕1" })).toBeNull();
    const lastChapterBtn = screen.getByRole("button", { name: "第 20 章 末章归来" });
    fireEvent.click(lastChapterBtn);
    expect(lastChapterBtn.getAttribute("aria-pressed")).toBe("true");
    expect(screen.getByText(/章节「第 20 章 末章归来」/)).toBeTruthy();
  });
});
