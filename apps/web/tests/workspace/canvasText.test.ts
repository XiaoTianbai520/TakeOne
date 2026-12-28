import { beforeEach, describe, expect, it, vi } from "vitest";
import {
  cancelTextShare,
  confirmTextShare,
  copyCanvasText,
  duplicateCanvas,
  encodeBytesToBase64,
  importMarkdownToCanvas,
  isMarkdownFilename,
  isTextVersionConflict,
  nextCanvasCopyPath,
  prepareTextShare,
  readCanvasText,
  saveCanvasText,
  uploadPrivateMarkdown,
  validateMarkdownFile,
  validateTextRange,
  type CanvasRef,
  type CanvasTextRef,
  type PrivateMarkdownRef,
} from "@/lib/canvasText";

const { requestMock } = vi.hoisted(() => ({ requestMock: vi.fn() }));

vi.mock("@/session", () => ({
  request: requestMock,
}));

const canvas: CanvasRef = { projectId: 8, path: "book.json", fileId: "canvas-id", revision: "1" };
const delivery: CanvasTextRef = {
  kind: "canvasText",
  canvas: { projectId: 8, path: "book.json", fileId: "canvas-id", revision: "2" },
  nodeId: "story",
  fileId: "body-id",
  revision: "1",
};
const privateRef: PrivateMarkdownRef = {
  kind: "privateMarkdown",
  projectId: 8,
  attachmentId: "att-1",
  revision: "1",
};

describe("canvasText 客户端与校验", () => {
  beforeEach(() => {
    requestMock.mockReset();
  });

  it("按 JavaScript UTF-16 半开区间校验选段，拒绝空区间、越界和切开代理对", () => {
    const text = "# 初章\n雪\n# 终章\n归来🌙\n";
    expect(validateTextRange(text, { start: 7, end: 17 })).toEqual({ start: 7, end: 17 });
    expect(text.slice(7, 17)).toBe("# 终章\n归来🌙\n");
    expect(() => validateTextRange(text, { start: 7, end: 7 })).toThrow();
    expect(() => validateTextRange(text, { start: -1, end: 3 })).toThrow();
    expect(() => validateTextRange(text, { start: 0, end: text.length + 1 })).toThrow();
    // 🌙 位于索引 14..16（高位代理 14，低位代理 15）
    expect(() => validateTextRange(text, { start: 15, end: 17 })).toThrow();
    expect(() => validateTextRange(text, { start: 12, end: 15 })).toThrow();
    expect(validateTextRange(text, { start: 12, end: 16 })).toEqual({ start: 12, end: 16 });
  });

  it("仅接受 UTF-8 Markdown (.md / .markdown)，拒绝其他文档格式与二进制内容并明确说明原因", async () => {
    expect(isMarkdownFilename("小说.md")).toBe(true);
    expect(isMarkdownFilename("outline.MARKDOWN")).toBe(true);
    expect(isMarkdownFilename("script.txt")).toBe(false);
    expect(isMarkdownFilename("story.docx")).toBe(false);
    expect(isMarkdownFilename("story.pdf")).toBe(false);

    const valid = new File(["# 第一章\n雨夜🌙"], "小说.md", { type: "text/markdown" });
    const parsed = await validateMarkdownFile(valid);
    expect(parsed.fileName).toBe("小说.md");
    expect(parsed.mimeType).toBe("text/markdown");
    expect(parsed.base64).not.toContain("data:");
    expect(Buffer.from(parsed.base64, "base64").toString("utf8")).toBe("# 第一章\n雨夜🌙");

    // Windows 浏览器经常返回空 type 或 text/plain，只要扩展名是 .md 且内容为合法 UTF-8 文本即接受
    const winMd = new File(["# 标题"], "draft.md", { type: "" });
    await expect(validateMarkdownFile(winMd)).resolves.toMatchObject({ fileName: "draft.md", mimeType: "text/markdown" });

    for (const bad of [
      new File(["正文"], "剧本.docx", { type: "application/vnd.openxmlformats-officedocument.wordprocessingml.document" }),
      new File(["正文"], "剧本.pdf", { type: "application/pdf" }),
      new File(["正文"], "剧本.txt", { type: "text/plain" }),
      new File(["正文"], "伪装.md", { type: "application/pdf" }),
      new File(["%PDF-1.5\n内容"], "伪装pdf.md", { type: "text/markdown" }),
      new File([new Uint8Array([0x50, 0x4b, 0x03, 0x04, 0x00])], "zip.md", { type: "text/markdown" }),
    ]) {
      await expect(validateMarkdownFile(bad)).rejects.toThrow("仅支持 Markdown");
    }
  });

  it("大字节数组 base64 编码不爆栈且不含 data URL 前缀", () => {
    const raw = new TextEncoder().encode("原稿🌙".repeat(50_000));
    const encoded = encodeBytesToBase64(raw);
    expect(encoded).not.toContain("data:");
    expect(Buffer.from(encoded, "base64").toString("utf8")).toBe("原稿🌙".repeat(50_000));
  });

  it("saveCanvasText 首次挂接与后续保存均按 111-text.md 发送精确字段，不含多余 kind", async () => {
    requestMock.mockResolvedValueOnce(delivery);
    const first = await saveCanvasText({ canvas, nodeId: "story", text: "# 初章\n雪" });
    expect(first).toEqual(delivery);
    expect(requestMock).toHaveBeenCalledWith({
      method: "POST",
      url: "/api/workspaces/text/save",
      data: { canvas, nodeId: "story", text: "# 初章\n雪" },
      signal: undefined,
    });
    expect("kind" in requestMock.mock.calls[0][0].data).toBe(false);

    requestMock.mockResolvedValueOnce({ ...delivery, revision: "2" });
    await saveCanvasText({
      canvas: delivery.canvas,
      nodeId: delivery.nodeId,
      fileId: delivery.fileId,
      revision: delivery.revision,
      text: "星",
      range: { start: 1, end: 3 },
    });
    expect(requestMock.mock.calls[1][0].data).toEqual({
      canvas: delivery.canvas,
      nodeId: delivery.nodeId,
      fileId: delivery.fileId,
      revision: delivery.revision,
      text: "星",
      range: { start: 1, end: 3 },
    });
  });

  it("readCanvasText 支持 canvasText 与 privateMarkdown，并可省略 revision 读取最新版", async () => {
    requestMock.mockResolvedValueOnce({ source: delivery, text: "全文" });
    const res = await readCanvasText({
      kind: "canvasText",
      canvas: { projectId: 8, path: "book.json", fileId: "canvas-id" },
      nodeId: "story",
      fileId: "body-id",
    });
    expect(res.text).toBe("全文");
    expect(requestMock.mock.calls[0][0]).toEqual({
      method: "POST",
      url: "/api/workspaces/text/read",
      data: {
        kind: "canvasText",
        canvas: { projectId: 8, path: "book.json", fileId: "canvas-id" },
        nodeId: "story",
        fileId: "body-id",
      },
      signal: undefined,
    });

    requestMock.mockResolvedValueOnce({ source: privateRef, text: "归来🌙\n" });
    await readCanvasText({ ...privateRef, range: { start: 7, end: 17 } });
    expect(requestMock.mock.calls[1][0].data).toEqual({
      kind: "privateMarkdown",
      projectId: 8,
      attachmentId: "att-1",
      revision: "1",
      range: { start: 7, end: 17 },
    });
  });

  it("duplicate / copy / import / attachments / share 三个接口均严格符合契约字段", async () => {
    requestMock.mockResolvedValueOnce({ ...canvas, path: "book 副本.json", fileId: "c2" });
    await duplicateCanvas(canvas, "book 副本.json");
    expect(requestMock.mock.calls[0][0]).toEqual({
      method: "POST",
      url: "/api/workspaces/text/duplicate",
      data: { canvas, target: "book 副本.json" },
      signal: undefined,
    });

    requestMock.mockResolvedValueOnce(delivery);
    await copyCanvasText({
      source: { ...delivery, range: { start: 0, end: 10 } },
      canvas,
      label: "尾声",
      position: { x: 100, y: 200 },
    });
    expect(requestMock.mock.calls[1][0]).toEqual({
      method: "POST",
      url: "/api/workspaces/text/copy",
      data: {
        source: { ...delivery, range: { start: 0, end: 10 } },
        canvas,
        label: "尾声",
        position: { x: 100, y: 200 },
      },
      signal: undefined,
    });

    requestMock.mockResolvedValueOnce({ source: delivery, original: { path: "assets/story/original.md", fileId: "o1", revision: "1" } });
    await importMarkdownToCanvas({
      canvas,
      fileName: "原稿.md",
      mimeType: "text/markdown",
      base64: "IyDmoIfor7Q=",
      position: { x: 0, y: 0 },
    });
    expect(requestMock.mock.calls[2][0].url).toBe("/api/workspaces/text/import");

    requestMock.mockResolvedValueOnce(privateRef);
    await uploadPrivateMarkdown({
      projectId: 8,
      fileName: "原稿.md",
      mimeType: "text/markdown",
      base64: "IyDmoIfor7Q=",
    });
    expect(requestMock.mock.calls[3][0].url).toBe("/api/workspaces/text/attachments");

    const plan = {
      token: "tok-1",
      expiresAt: "2026-12-28T12:00:00Z",
      projectName: "测试项目",
      members: ["林晓", "夏禾"],
      source: { ...privateRef, range: { start: 0, end: 6 } },
      text: "# 章节",
      canvas,
      label: "选段",
      position: { x: 20, y: 40 },
    };
    requestMock.mockResolvedValueOnce(plan);
    await prepareTextShare({
      source: { ...privateRef, range: { start: 0, end: 6 } },
      canvas,
      label: "选段",
      position: { x: 20, y: 40 },
    });
    expect(requestMock.mock.calls[4][0].url).toBe("/api/workspaces/text/share/prepare");

    requestMock.mockResolvedValueOnce(delivery);
    await confirmTextShare("tok-1");
    expect(requestMock.mock.calls[5][0]).toEqual({
      method: "POST",
      url: "/api/workspaces/text/share/confirm",
      data: { token: "tok-1", confirm: true },
      signal: undefined,
    });

    requestMock.mockResolvedValueOnce(null);
    await cancelTextShare("tok-1");
    expect(requestMock.mock.calls[6][0]).toEqual({
      method: "POST",
      url: "/api/workspaces/text/share/cancel",
      data: { token: "tok-1" },
      signal: undefined,
    });
  });

  it("识别 409 FILE_VERSION_CONFLICT 并生成不重名的画布副本路径", () => {
    expect(isTextVersionConflict({ isAxiosError: true, response: { status: 409, data: { data: { code: "FILE_VERSION_CONFLICT" } } } })).toBe(true);
    expect(isTextVersionConflict({ isAxiosError: true, response: { status: 409, data: { data: { code: "EEXIST" } } } })).toBe(false);
    expect(nextCanvasCopyPath(["画布1.json"], "画布1.json")).toBe("画布1 副本.json");
    expect(nextCanvasCopyPath(["画布1.json", "画布1 副本.json"], "画布1.json")).toBe("画布1 副本 2.json");
    expect(nextCanvasCopyPath(["dir/分镜.json", "dir/分镜 副本.json"], "dir/分镜.json")).toBe("dir/分镜 副本 2.json");
  });
});
