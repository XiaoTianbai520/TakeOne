import { describe, expect, it } from "vitest";
import { previewNavState, stepPreviewId } from "@/components/assetLibrary/assetPreviewNav";

const items = [{ id: "a" }, { id: "b" }, { id: "c" }];

describe("assetPreviewNav", () => {
  it("返回当前项位置与前后相邻项", () => {
    expect(previewNavState(items, "a")).toEqual({ index: 0, total: 3, prevId: null, nextId: "b", positionLabel: "第 1 / 3 项" });
    expect(previewNavState(items, "b")).toEqual({ index: 1, total: 3, prevId: "a", nextId: "c", positionLabel: "第 2 / 3 项" });
    expect(previewNavState(items, "c")).toEqual({ index: 2, total: 3, prevId: "b", nextId: null, positionLabel: "第 3 / 3 项" });
  });

  it("当前项不在筛选结果中时不提供逐份切换", () => {
    expect(previewNavState(items, "missing")).toEqual({ index: -1, total: 3, prevId: null, nextId: null, positionLabel: "" });
    expect(previewNavState([], null)).toEqual({ index: -1, total: 0, prevId: null, nextId: null, positionLabel: "" });
    expect(stepPreviewId(items, "missing", 1)).toBeNull();
  });

  it("按步长取相邻项，边界不循环", () => {
    expect(stepPreviewId(items, "a", 1)).toBe("b");
    expect(stepPreviewId(items, "b", -1)).toBe("a");
    expect(stepPreviewId(items, "a", -1)).toBeNull();
    expect(stepPreviewId(items, "c", 1)).toBeNull();
  });
});
