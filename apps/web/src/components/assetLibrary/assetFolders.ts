/** 虚拟文件夹层级相关的纯逻辑：路径标签、移动目标（防循环）、导入目录解析与目标空间文案。 */
import type { AssetScope, FolderNode } from "./types";

export interface FolderOption {
  /** null 表示根目录。 */
  id: string | null;
  /** 完整层级路径，例如 "分镜 / 镜头 A"。 */
  label: string;
  depth: number;
}

/** 本次导入会话中新建的文件夹记录（用于同批多次解析与重试复用）。 */
export interface CreatedFolderRow {
  id: string;
  parentId: string | null;
  name: string;
}

function findPath(nodes: FolderNode[], folderId: string, trail: string[]): string[] | null {
  for (const node of nodes ?? []) {
    const next = [...trail, node.name];
    if (node.id === folderId) return next;
    const found = findPath(node.children ?? [], folderId, next);
    if (found) return found;
  }
  return null;
}

/** 文件夹的完整层级路径；根目录或未知 ID 返回空串。 */
export function folderPathLabel(nodes: FolderNode[], folderId: string | null | undefined): string {
  if (!folderId) return "";
  return findPath(nodes, folderId, [])?.join(" / ") ?? "";
}

export interface FolderSelectOptions {
  rootLabel?: string;
  /** 排除该文件夹及其整棵子树（移动文件夹时防止循环层级）。 */
  excludeSubtreeId?: string | null;
}

/** 生成文件夹下拉选项：根目录在首位，随后按先序返回完整路径。 */
export function folderSelectOptions(nodes: FolderNode[], options: FolderSelectOptions = {}): FolderOption[] {
  const result: FolderOption[] = [
    { id: null, label: options.rootLabel ?? "根目录（未分类）", depth: 0 },
  ];
  const excludeId = options.excludeSubtreeId ?? null;
  const walk = (list: FolderNode[], trail: string[], depth: number): void => {
    for (const node of list ?? []) {
      if (excludeId !== null && node.id === excludeId) continue;
      const nextTrail = [...trail, node.name];
      result.push({ id: node.id, label: nextTrail.join(" / "), depth });
      walk(node.children ?? [], nextTrail, depth + 1);
    }
  };
  walk(nodes ?? [], [], 0);
  return result;
}

/** 移动素材时可选的目标文件夹（根目录 + 全部文件夹）。 */
export function assetMoveTargets(nodes: FolderNode[]): FolderOption[] {
  return folderSelectOptions(nodes, { rootLabel: "根目录（未分类）" });
}

/** 移动文件夹时可选的目标父级：排除自身与子树，根目录可作为顶层。 */
export function folderMoveTargets(nodes: FolderNode[], movingId: string): FolderOption[] {
  return folderSelectOptions(nodes, { rootLabel: "根目录（顶层）", excludeSubtreeId: movingId });
}

function findNodeById(list: FolderNode[], id: string): FolderNode | null {
  for (const node of list ?? []) {
    if (node.id === id) return node;
    const found = findNodeById(node.children ?? [], id);
    if (found) return found;
  }
  return null;
}

/** 移动目标归一化：空值、空串、空白与 "root" 都表示根目录，其余返回去除空白后的 ID。 */
export function normalizeMoveTarget(value: string | null | undefined): string | null {
  if (value === null || value === undefined) return null;
  const trimmed = String(value).trim();
  if (!trimmed || trimmed === "root") return null;
  return trimmed;
}

/** 目标与当前所在父级是否等价（用于在移动确认区禁用未变化的提交）。 */
export function isSameMoveTarget(
  currentParentId: string | null | undefined,
  targetId: string | null | undefined,
): boolean {
  return normalizeMoveTarget(currentParentId) === normalizeMoveTarget(targetId);
}

/** 在目录树中查找文件夹的当前父级 ID；根级文件夹或未知 ID 返回 null。 */
export function folderParentId(nodes: FolderNode[], folderId: string | null | undefined): string | null {
  if (!folderId) return null;
  const node = findNodeById(nodes ?? [], folderId);
  if (!node) return null;
  return node.parentId ?? null;
}

/**
 * 在目录树与本次会话新建记录中查找指定父级下的同名子文件夹，返回其 ID。
 * 导入时按路径逐级解析：已存在则复用，不存在则创建后写入 created。
 */
export function findChildFolderId(
  nodes: FolderNode[],
  created: CreatedFolderRow[],
  parentId: string | null,
  name: string,
): string | null {
  if (parentId === null) {
    const hit = (nodes ?? []).find(node => node.name === name);
    if (hit) return hit.id;
  } else {
    const parent = findNodeById(nodes, parentId);
    const hit = parent?.children?.find(node => node.name === name);
    if (hit) return hit.id;
  }
  const createdHit = (created ?? []).find(
    row => (row.parentId ?? null) === parentId && row.name === name,
  );
  return createdHit?.id ?? null;
}

/** 导入确认区的目标空间文案：与工作台/首页的归属文案保持一致。 */
export function describeImportTarget(
  scope: AssetScope,
  projectName: string | null | undefined,
): string {
  if (scope === "personal") return "个人素材库（仅自己可见）";
  const name = (projectName ?? "").trim();
  return name ? `项目素材库「${name}」（项目成员共享）` : "项目素材库（项目成员共享）";
}
