import { describe, expect, it } from "vitest";
import {
  canManageProjectSkills,
  describeSkillError,
  effectiveSkillParams,
  isBuiltinSkill,
  isProjectSkill,
  isSkillConflict,
  isSkillMissing,
  scopeLabel,
  skillErrorCode,
  skillErrorStatus,
  skillParams,
} from "@/components/settings/panels/pluginMarket/skillApi";

function axiosError(status: number, message?: string, code?: string) {
  return {
    isAxiosError: true,
    message: `Request failed with status code ${status}`,
    response: {
      status,
      data: { code: status, message, data: code ? { code } : null },
    },
  };
}

describe("技能作用域定位参数", () => {
  it("个人技能只声明 personal，不携带 projectId", () => {
    expect(skillParams("personal")).toEqual({ scope: "personal" });
    expect(skillParams("personal", 42)).toEqual({ scope: "personal" });
  });

  it("项目技能必须带正数 projectId 并显式声明 project", () => {
    expect(skillParams("project", 42)).toEqual({ scope: "project", projectId: 42 });
    expect(() => skillParams("project")).toThrow("请先打开项目");
    expect(() => skillParams("project", null)).toThrow("请先打开项目");
    expect(() => skillParams("project", 0)).toThrow("请先打开项目");
    expect(() => skillParams("project", -3)).toThrow("请先打开项目");
    expect(() => skillParams("project", 1.5)).toThrow("请先打开项目");
    expect(() => skillParams("project", Number.NaN)).toThrow("请先打开项目");
  });

  it("项目视图里的项目技能落到项目作用域", () => {
    expect(effectiveSkillParams({ scope: "project" }, "project", 7)).toEqual({ scope: "project", projectId: 7 });
    expect(isProjectSkill({ scope: "project" })).toBe(true);
    expect(isProjectSkill({ scope: "personal" })).toBe(false);
  });

  it("项目视图里的个人/内置同名技能仍回个人作用域，避免越权写入项目", () => {
    expect(effectiveSkillParams({ scope: "personal" }, "project", 7)).toEqual({ scope: "personal" });
    expect(effectiveSkillParams({ scope: "builtin" }, "project", 7)).toEqual({ scope: "personal" });
    expect(effectiveSkillParams({}, "project", 7)).toEqual({ scope: "personal" });
  });

  it("个人视图下即使后端摘要缺失 scope 也按个人处理", () => {
    expect(effectiveSkillParams({}, "personal", 7)).toEqual({ scope: "personal" });
    expect(effectiveSkillParams({ scope: "project" }, "personal", 7)).toEqual({ scope: "personal" });
  });

  it("内置技能识别与标签", () => {
    expect(isBuiltinSkill({ scope: "builtin" })).toBe(true);
    expect(isBuiltinSkill({ scope: "personal" })).toBe(false);
    expect(scopeLabel("project")).toBe("项目技能");
    expect(scopeLabel("personal")).toBe("个人技能");
    expect(scopeLabel("builtin")).toBe("内置技能");
    expect(scopeLabel(undefined)).toBe("个人技能");
  });

  it("仅项目 owner/manager 可修改项目共享状态", () => {
    expect(canManageProjectSkills("owner")).toBe(true);
    expect(canManageProjectSkills("manager")).toBe(true);
    expect(canManageProjectSkills("editor")).toBe(false);
    expect(canManageProjectSkills(null)).toBe(false);
  });
});

describe("技能冲突与错误提示", () => {
  it("识别 409 冲突并解析服务端错误码", () => {
    const conflict = axiosError(409, "技能已变更，请重试", "SKILL_VERSION_CONFLICT");
    expect(isSkillConflict(conflict)).toBe(true);
    expect(isSkillMissing(conflict)).toBe(false);
    expect(skillErrorStatus(conflict)).toBe(409);
    expect(skillErrorCode(conflict)).toBe("SKILL_VERSION_CONFLICT");
    expect(isSkillConflict(new Error("x"))).toBe(false);
    expect(isSkillConflict(axiosError(404, "技能不存在", "ENOENT"))).toBe(false);
    expect(skillErrorCode(axiosError(404, "技能不存在"))).toBeNull();
    expect(skillErrorCode(new Error("x"))).toBeNull();
  });

  it("冲突提示保留服务端原因并明确告知未覆盖、需要重新加载合并", () => {
    const message = describeSkillError(axiosError(409, "技能已变更，请重试", "SKILL_VERSION_CONFLICT"), "保存技能失败");
    expect(message).toContain("技能已变更，请重试");
    expect(message).toContain("未覆盖服务端版本");
    expect(message).toContain("重新加载最新内容");
  });

  it("没有服务端 message 的 409 也给出明确冲突文案", () => {
    const message = describeSkillError(axiosError(409), "保存技能失败");
    expect(message).toContain("其他窗口");
    expect(message).toContain("重新加载");
  });

  it("非冲突错误优先展示服务端 message，其次 Error.message，最后兜底", () => {
    expect(describeSkillError(axiosError(403, "需要项目管理权限"), "保存技能失败")).toBe("需要项目管理权限");
    expect(describeSkillError(axiosError(500), "保存技能失败")).toBe("保存技能失败");
    expect(describeSkillError(new Error("网络异常"), "保存技能失败")).toBe("网络异常");
    expect(describeSkillError({}, "保存技能失败")).toBe("保存技能失败");
  });
});
