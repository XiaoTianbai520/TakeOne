import { describe, expect, it } from "vitest";
import {
  assetScopeKey,
  assetScopeOptions,
  assetScopeOwnership,
  assetScopeTitle,
  createScopeSession,
} from "@/components/assetLibrary/assetScope";

describe("素材库作用域与归属", () => {
  it("作用域键区分个人与项目，并隔离不同项目", () => {
    expect(assetScopeKey("personal", 12)).toBe("personal");
    expect(assetScopeKey("personal", null)).toBe("personal");
    expect(assetScopeKey("project", 12)).toBe("project:12");
    expect(assetScopeKey("project", 13)).not.toBe(assetScopeKey("project", 12));
    expect(assetScopeKey("project", null)).toBe("project:none");
  });

  it("传入当前账号时作用域键按账号隔离，切换账号不会复用旧收藏/最近使用视图", () => {
    expect(assetScopeKey("personal", null, 7)).toBe("user:7:personal");
    expect(assetScopeKey("project", 12, 7)).toBe("user:7:project:12");
    expect(assetScopeKey("project", 12, 7)).not.toBe(assetScopeKey("project", 12, 8));
    expect(assetScopeKey("personal", null, 7)).not.toBe(assetScopeKey("personal", null));
  });

  it("个人与项目空间始终给出明确的归属文案", () => {
    expect(assetScopeTitle("personal")).toBe("个人素材库");
    expect(assetScopeTitle("project")).toBe("项目素材库");
    expect(assetScopeOwnership("personal", "潮汐盛夏", 12)).toBe("当前归属：个人素材库（仅自己可见）");
    expect(assetScopeOwnership("project", "潮汐盛夏", 12)).toBe("当前归属：项目素材库「潮汐盛夏」（项目成员共享）");
    expect(assetScopeOwnership("project", "   ", 12)).toBe("当前归属：项目素材库「项目 #12」（项目成员共享）");
    expect(assetScopeOwnership("project", null, null)).toBe("当前归属：项目素材库「当前项目」（项目成员共享）");
  });

  it("作用域选项仅在有当前项目时提供项目空间", () => {
    const withProject = assetScopeOptions(12, "潮汐盛夏");
    expect(withProject.map(option => [option.value, option.label])).toEqual([
      ["personal", "个人"],
      ["project", "当前项目"],
    ]);
    expect(withProject[0].ariaLabel).toBe("个人素材库（仅自己可见）");
    expect(withProject[1].ariaLabel).toBe("项目素材库（潮汐盛夏）");
    expect(assetScopeOptions(null, null).map(option => option.value)).toEqual(["personal"]);
    expect(assetScopeOptions(12, " ")[1].ariaLabel).toBe("项目素材库（项目 #12）");
  });
});

describe("作用域会话代际守卫", () => {
  it("切换作用域使旧代际失效并递增代际", () => {
    const session = createScopeSession("project", 12);
    const first = session.generation;
    expect(session.isCurrent(first)).toBe(true);
    expect(session.key).toBe("project:12");
    const second = session.switchTo("personal", 12);
    expect(second).not.toBe(first);
    expect(session.isCurrent(first)).toBe(false);
    expect(session.isCurrent(second)).toBe(true);
    expect(session.generation).toBe(second);
    expect(session.key).toBe("personal");
  });

  it("切换到同一作用域也会开启新代际，丢弃切换前仍在途的响应", () => {
    const session = createScopeSession("personal", null);
    const first = session.generation;
    const second = session.switchTo("personal", null);
    expect(second).toBeGreaterThan(first);
    expect(session.isCurrent(first)).toBe(false);
  });

  it("项目切换后旧项目的代际同样失效", () => {
    const session = createScopeSession("project", 12);
    const first = session.generation;
    const second = session.switchTo("project", 13);
    expect(session.key).toBe("project:13");
    expect(session.isCurrent(first)).toBe(false);
    expect(session.isCurrent(second)).toBe(true);
  });
});
