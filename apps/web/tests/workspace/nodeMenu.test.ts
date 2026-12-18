import { describe, expect, it } from "vitest";
import { filterNodeMenu, manualNodeMenu, resolveNodeMenu } from "@/lib/nodeMenu";

describe("添加节点菜单", () => {
  it("只提供文本和生成节点", () => {
    expect(resolveNodeMenu([], manualNodeMenu).map(item => item.label)).toEqual([
      "文本", "图片生成", "视频生成", "音频生成",
    ]);
  });

  it("旧的自定义菜单无法恢复素材节点，仍保留生成节点别名及顺序", () => {
    const saved = [
      { id: "group:media", label: "素材", children: ["imageNode", "videoNode", "audioNode"] },
      { type: "videoGenerationNode", alias: "镜头生成" },
      "textNode",
    ];
    const menu = resolveNodeMenu(saved, manualNodeMenu);
    const visible = filterNodeMenu(menu, new Set(manualNodeMenu.map(node => node.type)));
    expect(visible.map(item => item.label)).toEqual(["镜头生成", "文本", "图片生成", "音频生成"]);
  });
});
