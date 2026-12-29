// @vitest-environment jsdom
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { useState } from "react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { localFile, prepareAttachments, type Enclosure } from "@/assistant/attachments";
import { useAttachments } from "@/assistant/attachmentPicker";
import { Delivery } from "@/assistant/delivery";
import { Context as OpenerContext } from "@/files/context";
import type { ProjectFiles } from "@/canvas/files";
import type { AgentToolCall } from "@/lib/agentTypes";

const {
  uploadPrivateMock,
  readTextMock,
  prepareShareMock,
  confirmShareMock,
  cancelShareMock,
  uploadMediaMock,
  canvasEntriesMock,
  requestMock,
} = vi.hoisted(() => ({
  uploadPrivateMock: vi.fn(),
  readTextMock: vi.fn(),
  prepareShareMock: vi.fn(),
  confirmShareMock: vi.fn(),
  cancelShareMock: vi.fn(),
  uploadMediaMock: vi.fn(),
  canvasEntriesMock: vi.fn(),
  requestMock: vi.fn(),
}));

vi.mock("@/lib/canvasText", async importOriginal => {
  const original = await importOriginal<typeof import("@/lib/canvasText")>();
  return {
    ...original,
    uploadPrivateMarkdown: uploadPrivateMock,
    readCanvasText: readTextMock,
    prepareTextShare: prepareShareMock,
    confirmTextShare: confirmShareMock,
    cancelTextShare: cancelShareMock,
  };
});

vi.mock("@/library/upload", () => ({
  uploadExternalMedia: uploadMediaMock,
}));

vi.mock("@/projects", () => ({
  useProjects: () => ({
    data: [{ id: 8, name: "本项目", role: "owner", memberCount: 2, ownerUsername: "a", ownerNickname: "林晓" }],
  }),
}));

vi.mock("@/session", () => ({
  errorText: (err: unknown) => (err instanceof Error ? err.message : String(err)),
  request: requestMock,
  useUser: () => ({ id: 1, username: "author", nickname: "林晓", role: "user", status: "active", helloCompleted: true }),
}));

vi.mock("@/canvas/files", () => ({
  projectFiles: (projectId: number) => ({ projectId }),
  canvasEntries: canvasEntriesMock,
}));

function PickerHarness({ initial = [] }: { initial?: Enclosure[] }) {
  const [items, setItems] = useState<Enclosure[]>(initial);
  const picker = useAttachments(8, items, setItems);
  return (
    <div>
      {picker.buttons}
      {picker.chips}
    </div>
  );
}

describe("私人 Markdown 附件、分享确认与助手交付", () => {
  beforeEach(() => {
    uploadPrivateMock.mockReset();
    readTextMock.mockReset();
    prepareShareMock.mockReset();
    confirmShareMock.mockReset();
    cancelShareMock.mockReset();
    uploadMediaMock.mockReset();
    canvasEntriesMock.mockReset();
    requestMock.mockReset();
  });

  afterEach(() => {
    cleanup();
  });

  it("localFile 接受 Markdown 与图片/视频/音频，拒绝 .docx/.pdf/.txt 并明确提示仅支持 Markdown", () => {
    const md = localFile(new File(["# 设定\n内容"], "设定.md", { type: "text/markdown" }));
    expect(md.kind).toBe("privateMarkdownFile");
    const img = localFile(new File([new Uint8Array([1, 2, 3])], "scene.png", { type: "image/png" }));
    expect(img.kind).toBe("media");

    for (const bad of [
      new File(["abc"], "大纲.docx", { type: "application/vnd.openxmlformats-officedocument.wordprocessingml.document" }),
      new File(["abc"], "合同.pdf", { type: "application/pdf" }),
      new File(["abc"], "备注.txt", { type: "text/plain" }),
    ]) {
      expect(() => localFile(bad)).toThrow("仅支持 Markdown");
    }
  });

  it("prepareAttachments 私人 Markdown 走 /text/attachments 且不写入共享项目文件，选段引用原样携带 range", async () => {
    const createBinary = vi.fn();
    const fakeFiles = { projectId: 8, createBinary } as unknown as ProjectFiles;
    uploadPrivateMock.mockResolvedValueOnce({
      kind: "privateMarkdown",
      projectId: 8,
      attachmentId: "att-99",
      revision: "1",
    });
    uploadMediaMock.mockResolvedValueOnce({ id: "asset-1", version: 1, mediaType: "image" });

    const items: Enclosure[] = [
      localFile(new File(["# 第一章\n私密草稿🌙"], "私密.md", { type: "text/markdown" })),
      localFile(new File([new Uint8Array([137, 80, 78, 71])], "cover.png", { type: "image/png" })),
      {
        key: "ctx-1",
        kind: "canvasText",
        name: "长篇小说",
        scopeLabel: "章节「终章」",
        source: {
          kind: "canvasText",
          canvas: { projectId: 8, path: "book.json", fileId: "c1", revision: "2" },
          nodeId: "story",
          fileId: "body-1",
          revision: "3",
          range: { start: 100, end: 250 },
        },
      },
    ];

    const prepared = await prepareAttachments(fakeFiles, items, new AbortController().signal);
    expect(createBinary).not.toHaveBeenCalled();
    expect(uploadPrivateMock).toHaveBeenCalledTimes(1);
    expect(uploadPrivateMock.mock.calls[0][0].base64).not.toContain("data:");
    expect(prepared.attachments).toEqual([
      { kind: "privateMarkdown", projectId: 8, attachmentId: "att-99", revision: "1" },
      {
        kind: "canvasText",
        canvas: { projectId: 8, path: "book.json", fileId: "c1", revision: "2" },
        nodeId: "story",
        fileId: "body-1",
        revision: "3",
        range: { start: 100, end: 250 },
      },
    ]);
    expect(prepared.mentions).toHaveLength(1);
    expect(prepared.mentions[0].source).toMatchObject({ kind: "asset", assetId: "asset-1" });
  });

  it("私人附件在输入区明确标示仅本人与助手可读，并可走分享确认后放入画布", async () => {
    uploadPrivateMock.mockResolvedValue({
      kind: "privateMarkdown",
      projectId: 8,
      attachmentId: "att-7",
      revision: "1",
    });
    canvasEntriesMock.mockResolvedValue([
      { path: "画布1.json", id: "c1", revision: "1", name: "画布1.json", type: "file" },
    ]);
    prepareShareMock.mockResolvedValue({
      token: "priv-tok",
      expiresAt: "2026-12-28T13:00:00Z",
      projectName: "本项目",
      members: ["林晓", "夏禾"],
      source: { kind: "privateMarkdown", projectId: 8, attachmentId: "att-7", revision: "1", range: { start: 0, end: 11 } },
      text: "# 设定\n私密正文",
      canvas: { projectId: 8, path: "画布1.json", fileId: "c1", revision: "1" },
      label: "设定",
      position: { x: 160, y: 120 },
    });
    confirmShareMock.mockResolvedValue({
      kind: "canvasText",
      canvas: { projectId: 8, path: "画布1.json", fileId: "c1", revision: "2" },
      nodeId: "shared-node",
      fileId: "b2",
      revision: "1",
    });

    const client = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    const initial = [localFile(new File(["# 设定\n私密正文"], "设定.md", { type: "text/markdown" }))];
    render(
      <QueryClientProvider client={client}>
        <PickerHarness initial={initial} />
      </QueryClientProvider>,
    );

    expect(screen.getByText("仅本人与助手可读")).toBeTruthy();
    expect(screen.queryByRole("button", { name: "引用项目文件" })).toBeNull();

    fireEvent.click(screen.getByRole("button", { name: "分享 设定.md 到画布" }));
    await screen.findByRole("dialog", { name: "分享私人 Markdown 到画布" });
    fireEvent.click(await screen.findByRole("button", { name: "画布1" }));
    fireEvent.click(screen.getByRole("button", { name: "下一步" }));

    await screen.findByText("林晓、夏禾");
    expect(screen.getByText(/私密正文/)).toBeTruthy();
    fireEvent.click(screen.getByRole("button", { name: "确认分享到画布" }));

    await waitFor(() => {
      expect(confirmShareMock).toHaveBeenCalledWith("priv-tok");
    });
  });

  it("Delivery 仅按节点身份打开同一正文，不将 write/edit 内部记录展示为项目文档", () => {
    const openNode = vi.fn().mockResolvedValue(true);
    const openFile = vi.fn();

    const textTool: AgentToolCall = {
      id: "t1",
      name: "nodeTools",
      args: { name: "node:setText", nodeId: "story-1" },
      status: "success",
      result: JSON.stringify(JSON.stringify({
        delivery: {
          type: "script",
          projectId: 8,
          canvasPath: "画布1.json",
          canvasFileId: "canvas-1",
          nodeId: "story-1",
          label: "第一集剧本",
          fileId: "body-1",
          revision: "2",
          path: "assets/story-1/content.md",
        },
      })),
    };

    const internalWriteTool: AgentToolCall = {
      id: "t2",
      name: "write",
      args: { path: ".agent/plan.md" },
      status: "success",
      result: JSON.stringify(JSON.stringify({
        delivery: { type: "file", projectId: 8, path: ".agent/plan.md", fileId: "f1", revision: "1" },
      })),
    };

    render(
      <OpenerContext value={{ openNode, openFile, busy: false }}>
        <Delivery tool={textTool} projectId={8} />
        <Delivery tool={internalWriteTool} projectId={8} />
      </OpenerContext>,
    );

    const openBtn = screen.getByRole("button", { name: "打开正文 第一集剧本" });
    fireEvent.click(openBtn);
    expect(openNode).toHaveBeenCalledWith("画布1.json", "story-1", "script", expect.objectContaining({
      canvasFileId: "canvas-1",
      fileId: "body-1",
    }));
    expect(screen.queryByRole("button", { name: /打开文件/ })).toBeNull();
  });

  it("Delivery 支持 writeCanvasText 正文交付与 composeVideo/getComposition 的 canvasVideo 节点定位", async () => {
    const openNode = vi.fn().mockResolvedValue(true);
    const openFile = vi.fn();

    const writeTextTool: AgentToolCall = {
      id: "wt-1",
      name: "writeCanvasText",
      args: { source: { kind: "canvasText", nodeId: "story-2" }, text: "修订后正文" },
      status: "success",
      result: JSON.stringify(JSON.stringify({
        label: "第二集正文",
        delivery: {
          kind: "canvasText",
          canvas: { projectId: 8, path: "book.json", fileId: "canvas-8", revision: "5" },
          nodeId: "story-2",
          fileId: "body-2",
          revision: "4",
        },
      })),
    };

    const composeTool: AgentToolCall = {
      id: "cv-1",
      name: "composeVideo",
      args: { editorId: "cut-1" },
      status: "success",
      result: JSON.stringify(JSON.stringify({
        success: true,
        jobId: "11111111-1111-4111-8111-111111111111",
        projectId: 8,
      })),
    };

    requestMock.mockResolvedValueOnce({
      id: "11111111-1111-4111-8111-111111111111",
      projectId: 8,
      status: "succeeded",
      outputAssetId: "history-1",
      result: {
        assetId: "history-1",
        exportedNodeId: "video-out-1",
        canvasPath: "book.json",
        canvasFileId: "canvas-8",
        canvasRevision: "11",
        durationMs: 4000,
        delivery: {
          type: "canvasVideo",
          projectId: 8,
          path: "book.json",
          fileId: "canvas-8",
          revision: "11",
          nodeId: "video-out-1",
          exportedNodeId: "video-out-1",
          assetId: "history-1",
          mimeType: "video/mp4",
          durationMs: 4000,
        },
      },
    });

    const client = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    render(
      <QueryClientProvider client={client}>
        <OpenerContext value={{ openNode, openFile, busy: false }}>
          <Delivery tool={writeTextTool} projectId={8} />
          <Delivery tool={composeTool} projectId={8} />
        </OpenerContext>
      </QueryClientProvider>,
    );

    fireEvent.click(screen.getByRole("button", { name: "打开正文 第二集正文" }));
    expect(openNode).toHaveBeenCalledWith("book.json", "story-2", "script", expect.objectContaining({
      canvasFileId: "canvas-8",
      fileId: "body-2",
      revision: "4",
    }));

    const locateBtn = await screen.findByRole("button", { name: /在画布查看成片/ });
    fireEvent.click(locateBtn);
    expect(openNode).toHaveBeenCalledWith("book.json", "video-out-1", "locate", { canvasFileId: "canvas-8", exportJobId: "11111111-1111-4111-8111-111111111111" });
    expect(openFile).not.toHaveBeenCalled();
  });

  it("openPrivateShare 上传过程中并发移除或新增附件不会用旧闭包覆盖最新附件列表", async () => {
    let resolveUpload!: (val: unknown) => void;
    uploadPrivateMock.mockImplementationOnce(() => new Promise(resolve => { resolveUpload = resolve; }));
    canvasEntriesMock.mockResolvedValue([]);

    const fileA = localFile(new File(["# A\n内容"], "a.md", { type: "text/markdown" }));
    const fileB = localFile(new File(["# B\n内容"], "b.md", { type: "text/markdown" }));

    function ConcurrentHarness() {
      const [items, setItems] = useState<Enclosure[]>([fileA]);
      const picker = useAttachments(8, items, setItems, false, "thread-1");
      return (
        <div>
          <button type="button" onClick={() => setItems(prev => [...prev, fileB])}>add-b</button>
          <span data-testid="count">{items.length}</span>
          {picker.chips}
        </div>
      );
    }

    const client = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    render(
      <QueryClientProvider client={client}>
        <ConcurrentHarness />
      </QueryClientProvider>,
    );

    fireEvent.click(screen.getByRole("button", { name: "分享 a.md 到画布" }));
    await waitFor(() => expect(uploadPrivateMock).toHaveBeenCalledTimes(1));

    // 在上传尚未完成时新增 fileB
    fireEvent.click(screen.getByText("add-b"));
    expect(screen.getByTestId("count").textContent).toBe("2");

    // 上传完成后不应把 fileB 覆盖丢失
    resolveUpload({ kind: "privateMarkdown", projectId: 8, attachmentId: "att-a", revision: "1" });
    await screen.findByRole("dialog", { name: "分享私人 Markdown 到画布" });
    expect(screen.getByTestId("count").textContent).toBe("2");
  });
});
