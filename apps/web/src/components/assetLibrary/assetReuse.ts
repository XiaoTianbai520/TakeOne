import type { FolderNode } from "./types";

/** 把个人素材或项目素材加入画布的决策。服务端仍会独立校验，这里只决定交互与提示。 */
export type AssetAddPlan =
  | { mode: "copy"; targetProjectId: number }
  | { mode: "reference"; assetId: string }
  | { mode: "blocked"; reason: string };

export interface AssetAddIdentity {
  id: string;
  scope?: string;
  projectId?: number | null;
}

export function resolveAssetAdd(asset: AssetAddIdentity, activeProjectId: number | null | undefined): AssetAddPlan {
  const id = typeof asset.id === "string" ? asset.id.trim() : "";
  if (!id) return { mode: "blocked", reason: "素材缺少有效标识，无法加入画布" };
  if (typeof activeProjectId !== "number" || !Number.isSafeInteger(activeProjectId) || activeProjectId <= 0) {
    return { mode: "blocked", reason: "请先打开一个项目，再把素材加入画布" };
  }
  if (asset.scope === "project") {
    if (asset.projectId === activeProjectId) return { mode: "reference", assetId: id };
    return { mode: "blocked", reason: "该素材属于其他项目，不能加入当前项目画布" };
  }
  if (asset.scope !== "personal" || asset.projectId !== null) return { mode: "blocked", reason: "素材归属无效，请重新选择" };
  return { mode: "copy", targetProjectId: activeProjectId };
}

export function copyConfirmMessage(
  asset: { id?: string; name: string; mimeType?: string; mediaType?: string; scope?: string },
  projectName: string | undefined,
  projectId: number,
): string {
  const target = projectName?.trim() ? `「${projectName.trim()}」` : `项目 #${projectId}`;
  return `将把「${asset.name}」复制为${target}中的独立副本后再加入画布。`
    + `副本会保存在该项目素材库中，项目成员可见并可复用；你的个人原件不会被移动、改名或共享给项目。`;
}

export function canCopyPersonalAsset(
  asset: { scope: string; capabilities?: { canCopyToProject?: boolean } },
  activeProjectId: number | null | undefined,
  canUpload: boolean,
): boolean {
  return asset.scope === "personal"
    && asset.capabilities?.canCopyToProject === true
    && canUpload
    && typeof activeProjectId === "number"
    && Number.isSafeInteger(activeProjectId)
    && activeProjectId > 0;
}

export interface FolderSelectOption {
  id: string;
  label: string;
  depth?: number;
}

export const ROOT_FOLDER_LABEL = "根目录（不放入文件夹）";

export function flattenFolderTree(tree: FolderNode[]): FolderSelectOption[] {
  const out: FolderSelectOption[] = [];
  const seen = new Set<string>();
  const visit = (nodes: FolderNode[], prefix: string) => {
    for (const node of nodes) {
      if (!node || seen.has(node.id)) continue;
      seen.add(node.id);
      const label = prefix ? `${prefix} / ${node.name}` : node.name;
      out.push({ id: node.id, label });
      if (Array.isArray(node.children) && node.children.length) visit(node.children, label);
    }
  };
  visit(tree, "");
  return out;
}

export function folderSelectOptions(tree: FolderNode[]): FolderSelectOption[] {
  return [{ id: "", label: ROOT_FOLDER_LABEL }, ...flattenFolderTree(tree)];
}
