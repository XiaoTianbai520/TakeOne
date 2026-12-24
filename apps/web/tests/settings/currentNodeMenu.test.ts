import { expect, it } from "vitest";
import { normalizeNodeMenu } from "@/lib/nodeMenu";

it("菜单拒绝重复和超深分组，不能悄悄删除节点", () => {
  const group = (id: string, children: unknown[]) => ({ id: "group:" + id, label: id, children });
  expect(() => normalizeNodeMenu([group("a", []), group("a", ["textNode"])])).toThrow();
  expect(() => normalizeNodeMenu([group("a", [group("b", [group("c", ["textNode"])])])])).toThrow();
  expect(normalizeNodeMenu([group("a", [group("b", ["textNode"])])])).toHaveLength(1);
});
