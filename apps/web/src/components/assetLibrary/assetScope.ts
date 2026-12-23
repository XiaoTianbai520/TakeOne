import type { AssetScope } from "./types";

/** 素材库作用域选项：仅在存在当前项目时提供“当前项目”空间。 */
export interface AssetScopeOption {
  value: AssetScope;
  label: string;
  ariaLabel: string;
}

/**
 * 作用域标识：个人空间与各项目空间互相隔离，切换时用于重置状态与丢弃过期响应。
 * 传入 viewerUserId 时一并区分当前账号，避免同一挂载实例跨账号复用收藏/最近使用状态。
 */
export function assetScopeKey(scope: AssetScope, projectId?: number | null, viewerUserId?: number | null): string {
  const space = scope === "personal" ? "personal" : projectId == null ? "project:none" : `project:${projectId}`;
  return viewerUserId == null ? space : `user:${viewerUserId}:${space}`;
}

export function assetScopeTitle(scope: AssetScope): string {
  return scope === "project" ? "项目素材库" : "个人素材库";
}

function projectDisplayName(projectName: string | null | undefined, projectId: number | null | undefined): string {
  const name = (projectName ?? "").trim();
  if (name) return name;
  if (projectId != null) return `项目 #${projectId}`;
  return "当前项目";
}

/** 始终可读的归属文案，避免把个人素材误认为项目共享素材。 */
export function assetScopeOwnership(
  scope: AssetScope,
  projectName: string | null | undefined,
  projectId: number | null | undefined,
): string {
  if (scope === "personal") return "当前归属：个人素材库（仅自己可见）";
  return `当前归属：项目素材库「${projectDisplayName(projectName, projectId)}」（项目成员共享）`;
}

export function assetScopeOptions(
  projectId: number | null | undefined,
  projectName: string | null | undefined,
): AssetScopeOption[] {
  const options: AssetScopeOption[] = [{ value: "personal", label: "个人", ariaLabel: "个人素材库（仅自己可见）" }];
  if (projectId != null) {
    options.push({
      value: "project",
      label: "当前项目",
      ariaLabel: `项目素材库（${projectDisplayName(projectName, projectId)}）`,
    });
  }
  return options;
}

/**
 * 作用域会话代际守卫：每次切换作用域（含切到同一作用域）都会开启新代际，
 * 以便异步请求在返回后判断自己是否仍属于当前作用域。
 */
export interface ScopeSession {
  readonly generation: number;
  readonly key: string;
  readonly scope: AssetScope;
  readonly projectId: number | null;
  isCurrent(generation: number): boolean;
  switchTo(scope: AssetScope, projectId?: number | null): number;
}

export function createScopeSession(scope: AssetScope, projectId?: number | null): ScopeSession {
  let generation = 0;
  let currentScope: AssetScope = scope;
  let currentProjectId: number | null = projectId ?? null;
  return {
    get generation() {
      return generation;
    },
    get key() {
      return assetScopeKey(currentScope, currentProjectId);
    },
    get scope() {
      return currentScope;
    },
    get projectId() {
      return currentProjectId;
    },
    isCurrent(candidate: number) {
      return candidate === generation;
    },
    switchTo(nextScope: AssetScope, nextProjectId?: number | null) {
      generation += 1;
      currentScope = nextScope;
      currentProjectId = nextProjectId ?? null;
      return generation;
    },
  };
}
