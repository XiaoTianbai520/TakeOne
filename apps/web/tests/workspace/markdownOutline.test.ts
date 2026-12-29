import { beforeEach, describe, expect, it, vi } from "vitest";
import {
  adjustRangeToSurrogates,
  chapterAtOffset,
  findAllMatches,
  offsetToPmPos,
  parseHeadings,
  pmPosToOffset,
  stripMarkdownPreview,
} from "@/markdown/outline";
import { createTextDraft } from "@/markdown/draft";
import type { CanvasTextRef } from "@/lib/canvasText";

const { saveMock } = vi.hoisted(() => ({ saveMock: vi.fn() }));

vi.mock("@/lib/canvasText", async importOriginal => {
  const original = await importOriginal<typeof import("@/lib/canvasText")>();
  return { ...original, saveCanvasText: saveMock };
});

function fakeDoc(text: string) {
  const lines = text.split(/\r\n?|\n/);
  return {
    childCount: lines.length,
    child(index: number) {
      const line = lines[index];
      return { textContent: line, nodeSize: line.length + 2 };
    },
  };
}

describe("Markdown 章节目录、百万字搜索与偏移换算", () => {
  it("解析 #/##/### 章节目录，跳过代码块，精确计算 UTF-16 章节区间", () => {
    const text = [
      "# 第一章 雨夜",
      "正文开始。",
      "```md",
      "# 代码块中的假标题",
      "```",
      "## 第一节 车站",
      "夏禾🌙登场。",
      "### 镜头一",
      "特写。",
      "# 终章 归来",
      "结束。",
    ].join("\n");

    const headings = parseHeadings(text);
    expect(headings.map(h => ({ level: h.level, text: h.text }))).toEqual([
      { level: 1, text: "第一章 雨夜" },
      { level: 2, text: "第一节 车站" },
      { level: 3, text: "镜头一" },
      { level: 1, text: "终章 归来" },
    ]);

    const first = headings[0];
    const last = headings[3];
    expect(text.slice(first.start, first.sectionEnd)).toContain("## 第一节 车站");
    expect(text.slice(first.start, first.sectionEnd)).not.toContain("# 终章 归来");
    expect(text.slice(last.start, last.sectionEnd)).toBe("# 终章 归来\n结束。");
    expect(chapterAtOffset(headings, last.start + 3)?.text).toBe("终章 归来");
  });

  it("百万字文档全文搜索可快速定位到末章并保持精确 UTF-16 偏移", () => {
    const first = "# 第一章\n" + "原稿".repeat(500_000) + "\n";
    const last = "# 终章\n归来🌙与星辰\n";
    const book = first + last;
    expect(book.length).toBeGreaterThan(1_000_000);

    const headings = parseHeadings(book);
    expect(headings).toHaveLength(2);
    expect(headings[1].text).toBe("终章");
    expect(book.slice(headings[1].start, headings[1].sectionEnd)).toBe(last);

    const found = findAllMatches(book, "归来🌙");
    expect(found.total).toBe(1);
    expect(found.matches[0]).toEqual({ start: first.length + 5, end: first.length + 9 });
    expect(book.slice(found.matches[0].start, found.matches[0].end)).toBe("归来🌙");
  });

  it("PM 文档位置与 UTF-16 字符串偏移在 LF / CRLF / 代理对下双向一致", () => {
    for (const newline of ["\n", "\r\n"]) {
      const text = ["# 初章", "雪", "# 终章", "归来🌙", ""].join(newline);
      const doc = fakeDoc(text);
      const lastStart = text.indexOf("# 终章");
      const lastEnd = text.length;
      const pmFrom = offsetToPmPos(doc, lastStart, text);
      const pmTo = offsetToPmPos(doc, lastEnd, text);
      expect(pmPosToOffset(doc, pmFrom, text)).toBe(lastStart);
      expect(pmPosToOffset(doc, pmTo, text)).toBe(lastEnd);
      expect(text.slice(pmPosToOffset(doc, pmFrom, text), pmPosToOffset(doc, pmTo, text))).toBe("# 终章" + newline + "归来🌙" + newline);
    }
  });

  it("混用 CRLF 和 LF 时反查真实正文位置，不沿用首行换行宽度", () => {
    const text = "甲\r\n乙\n丙丁";
    const doc = fakeDoc(text);
    expect(pmPosToOffset(doc, 7, text)).toBe(5);
    expect(pmPosToOffset(doc, 8, text)).toBe(6);
    expect(offsetToPmPos(doc, 5, text)).toBe(7);
  });

  it("adjustRangeToSurrogates 自动规避代理对切分，stripMarkdownPreview 清理标题井号", () => {
    const text = "序🌙尾";
    expect(adjustRangeToSurrogates(text, 2, 3)).toEqual({ start: 1, end: 3 });
    expect(adjustRangeToSurrogates(text, 1, 2)).toEqual({ start: 1, end: 3 });
    expect(adjustRangeToSurrogates(text, 2, 2)).toBeUndefined();
    expect(stripMarkdownPreview("# 第一场\n\n## 站台\n雨停了")).toBe("第一场\n站台\n雨停了");
  });
});

describe("createTextDraft 并发冲突与保存保护", () => {
  const initialSource: CanvasTextRef = {
    kind: "canvasText",
    canvas: { projectId: 8, path: "book.json", fileId: "c1", revision: "2" },
    nodeId: "story",
    fileId: "body-1",
    revision: "1",
  };

  beforeEach(() => {
    saveMock.mockReset();
  });

  it("连续编辑沿用最新返回的 revision，冲突时保留未提交草稿且不再自动覆盖", async () => {
    const draft = createTextDraft(initialSource, "第一幕");
    saveMock.mockResolvedValueOnce({ ...initialSource, revision: "2" });
    draft.change("第一幕，车站");
    await expect(draft.flush()).resolves.toBe(true);
    expect(draft.currentSource().revision).toBe("2");
    expect(draft.currentText()).toBe("第一幕，车站");
    expect(draft.store.getState()).toMatchObject({ dirty: false, conflict: false, error: "" });

    const conflict = { isAxiosError: true, response: { status: 409, data: { data: { code: "FILE_VERSION_CONFLICT" } } } };
    saveMock.mockRejectedValueOnce(conflict);
    draft.change("第一幕，本地未提交修改");
    await expect(draft.flush()).resolves.toBe(false);
    expect(draft.store.getState().conflict).toBe(true);
    expect(draft.store.getState().dirty).toBe(true);
    expect(draft.store.getState().error).toContain("正文版本冲突");
    expect(draft.currentText()).toBe("第一幕，本地未提交修改");
    // 冲突状态下再次 flush 不会盲目重发覆盖服务端版本
    await expect(draft.flush()).resolves.toBe(false);
    expect(saveMock).toHaveBeenCalledTimes(2);
    draft.discard();
    expect(draft.store.getState().dirty).toBe(false);
  });
});
