import axios from "axios";

export type SkillScope = "personal" | "project";
export type SkillOrigin = SkillScope | "builtin";

/** 技能管理/编辑器请求所携带的作用域定位参数。 */
export type SkillTargetParams = { scope: SkillScope; projectId?: number };

/**
 * 作用域定位参数：个人技能不带 projectId；项目技能必须带稳定 projectId 并显式声明 scope=project，
 * 避免请求因缺少 scope 而落到个人作用域或写错归属。
 */
export function skillParams(scope: SkillScope, projectId?: number | null): SkillTargetParams {
  if (scope === "project") {
    if (typeof projectId !== "number" || !Number.isSafeInteger(projectId) || projectId <= 0) throw new Error("请先打开项目");
    return { scope: "project", projectId };
  }
  return { scope: "personal" };
}

/**
 * 列表项的实际归属：项目视图列出的是项目生效技能（项目同名覆盖个人、个人覆盖内置）。
 * 只有 scope=project 的技能落到项目作用域；其余仍读写个人归属（内置由服务端按只读解析），
 * 避免在项目视图里把个人技能误写到项目、或在项目视图里对个人技能返回 404。
 */
export function effectiveSkillParams(skill: { scope?: string | null }, view: SkillScope, projectId?: number | null): SkillTargetParams {
  if (view === "project" && skill.scope === "project") return skillParams("project", projectId);
  return skillParams("personal");
}

export function isProjectSkill(skill: { scope?: string | null }) {
  return skill.scope === "project";
}

export function isBuiltinSkill(skill: { scope?: string | null }) {
  return skill.scope === "builtin";
}

/** 项目共享状态（启用开关、卸载）仅项目 owner/manager 可改；内容编辑与安装按成员授权。 */
export function canManageProjectSkills(role?: string | null) {
  return role === "owner" || role === "manager";
}

export function skillErrorStatus(error: unknown): number | null {
  return axios.isAxiosError(error) ? error.response?.status ?? null : null;
}

export function skillErrorCode(error: unknown): string | null {
  if (!axios.isAxiosError<{ data?: { code?: unknown } | null }>(error)) return null;
  const code = error.response?.data?.data?.code;
  return typeof code === "string" ? code : null;
}

/** 技能保存、移动、重命名、顺序或发布遇到并发修改/同名占用时的 409 冲突。 */
export function isSkillConflict(error: unknown) {
  return skillErrorStatus(error) === 409;
}

/** 技能技能文件不存在或技能被并发删除。 */
export function isSkillMissing(error: unknown) {
  return skillErrorStatus(error) === 404;
}

export function describeSkillError(error: unknown, fallback: string) {
  if (isSkillConflict(error)) {
    const server = axios.isAxiosError<{ message?: unknown }>(error) && typeof error.response?.data?.message === "string"
      ? error.response.data.message.trim() : "";
    const reason = server || "技能已在其他窗口被修改";
    return `${reason}；本次修改未覆盖服务端版本，请重新加载最新内容后合并`;
  }
  if (axios.isAxiosError<{ message?: unknown }>(error)) {
    const server = error.response?.data?.message;
    return typeof server === "string" && server.trim() ? server : fallback;
  }
  return error instanceof Error && error.message ? error.message : fallback;
}

export function scopeLabel(scope?: string | null) {
  if (scope === "project") return "项目技能";
  if (scope === "builtin") return "内置技能";
  return "个人技能";
}
