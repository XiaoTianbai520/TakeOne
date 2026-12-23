import { describe, expect, it } from "vitest";
import {
  assetMoveTargets,
  describeImportTarget,
  findChildFolderId,
  folderMoveTargets,
  folderParentId,
  folderPathLabel,
  folderSelectOptions,
  isSameMoveTarget,
  normalizeMoveTarget,
} from "@/components/assetLibrary/assetFolders";
import type { FolderNode } from "@/components/assetLibrary/types";

function folder(
  id: string,
  name: string,
  parentId: string | null,
  children: FolderNode[] = [],
  assetCount = 0,
): FolderNode {
  return {
    id,
    scope: "project",
    ownerUserId: 1,
    projectId: 7,
    parentId,
    name,
    assetCount,
    createdAt: "2026-12-22T00:00:00Z",
    updatedAt: "2026-12-22T00:00:00Z",
    children,
  };
}

/** 分镜(f1) → [镜头 A(f2) → [补拍(f4)], 镜头 B(f3)], 素材(f5) */
function tree(): FolderNode[] {
  const f4 = folder("f4", "补拍", "f2");
  const f2 = folder("f2", "镜头 A", "f1", [f4]);
  const f3 = folder("f3", "镜头 B", "f1");
  const f1 = folder("f1", "分镜", null, [f2, f3]);
  const f5 = folder("f5", "素材", null);
  return [f1, f5];
}

describe("文件夹路径与下拉选项", () => {
  it("计算完整层级路径，根目录/未知 ID 返回空串", () => {
    expect(folderPathLabel(tree(), "f1")).toBe("分镜");
    expect(folderPathLabel(tree(), "f2")).toBe("分镜 / 镜头 A");
    expect(folderPathLabel(tree(), "f4")).toBe("分镜 / 镜头 A / 补拍");
    expect(folderPathLabel(tree(), "f5")).toBe("素材");
    expect(folderPathLabel(tree(), null)).toBe("");
    expect(folderPathLabel(tree(), "missing")).toBe("");
    expect(folderPathLabel([], "f1")).toBe("");
  });

  it("移动素材的目标列表包含根目录与全部文件夹的完整路径", () => {
    expect(assetMoveTargets(tree())).toEqual([
      { id: null, label: "根目录（未分类）", depth: 0 },
      { id: "f1", label: "分镜", depth: 0 },
      { id: "f2", label: "分镜 / 镜头 A", depth: 1 },
      { id: "f4", label: "分镜 / 镜头 A / 补拍", depth: 2 },
      { id: "f3", label: "分镜 / 镜头 B", depth: 1 },
      { id: "f5", label: "素材", depth: 0 },
    ]);
    expect(folderSelectOptions([])).toEqual([{ id: null, label: "根目录（未分类）", depth: 0 }]);
  });

  it("移动文件夹时排除自身及整棵子树，防止循环层级", () => {
    expect(folderMoveTargets(tree(), "f1")).toEqual([
      { id: null, label: "根目录（顶层）", depth: 0 },
      { id: "f5", label: "素材", depth: 0 },
    ]);
    expect(folderMoveTargets(tree(), "f2")).toEqual([
      { id: null, label: "根目录（顶层）", depth: 0 },
      { id: "f1", label: "分镜", depth: 0 },
      { id: "f3", label: "分镜 / 镜头 B", depth: 1 },
      { id: "f5", label: "素材", depth: 0 },
    ]);
    expect(folderMoveTargets(tree(), "f3")).toEqual([
      { id: null, label: "根目录（顶层）", depth: 0 },
      { id: "f1", label: "分镜", depth: 0 },
      { id: "f2", label: "分镜 / 镜头 A", depth: 1 },
      { id: "f4", label: "分镜 / 镜头 A / 补拍", depth: 2 },
      { id: "f5", label: "素材", depth: 0 },
    ]);
    // 未知 ID 只排除自身（不影响已有树）
    expect(folderMoveTargets(tree(), "missing").length).toBe(6);
  });
});

describe("移动目标的归一化与当前父级判定", () => {
  it("空串、root 与 null 都表示根目录，其余 ID 去除空白后保留", () => {
    expect(normalizeMoveTarget(undefined)).toBeNull();
    expect(normalizeMoveTarget(null)).toBeNull();
    expect(normalizeMoveTarget("")).toBeNull();
    expect(normalizeMoveTarget("   ")).toBeNull();
    expect(normalizeMoveTarget("root")).toBeNull();
    expect(normalizeMoveTarget(" root ")).toBeNull();
    expect(normalizeMoveTarget("f2")).toBe("f2");
    expect(normalizeMoveTarget("  f2  ")).toBe("f2");
    expect(normalizeMoveTarget("all")).toBe("all");
  });

  it("目标与当前父级等价时视为未变化，避免无意义的移动请求", () => {
    expect(isSameMoveTarget(null, "")).toBe(true);
    expect(isSameMoveTarget("root", null)).toBe(true);
    expect(isSameMoveTarget("f1", "f1")).toBe(true);
    expect(isSameMoveTarget(" f1 ", "f1")).toBe(true);
    expect(isSameMoveTarget("f1", "f2")).toBe(false);
    expect(isSameMoveTarget(null, "f1")).toBe(false);
    expect(isSameMoveTarget("f1", "root")).toBe(false);
  });

  it("从目录树中解析文件夹的当前父级，根级/未知文件夹返回 null", () => {
    expect(folderParentId(tree(), "f1")).toBeNull();
    expect(folderParentId(tree(), "f2")).toBe("f1");
    expect(folderParentId(tree(), "f3")).toBe("f1");
    expect(folderParentId(tree(), "f4")).toBe("f2");
    expect(folderParentId(tree(), "f5")).toBeNull();
    expect(folderParentId(tree(), "missing")).toBeNull();
    expect(folderParentId([], "f1")).toBeNull();
  });
});

describe("导入时按目录名复用或新建子文件夹", () => {
  it("先查已有树，再查本次会话已创建的文件夹", () => {
    expect(findChildFolderId(tree(), [], null, "分镜")).toBe("f1");
    expect(findChildFolderId(tree(), [], null, "素材")).toBe("f5");
    expect(findChildFolderId(tree(), [], "f1", "镜头 B")).toBe("f3");
    expect(findChildFolderId(tree(), [], "f2", "补拍")).toBe("f4");
    expect(findChildFolderId(tree(), [], "f3", "补拍")).toBeNull();
    expect(findChildFolderId(tree(), [], "f1", "素材")).toBeNull();
    expect(findChildFolderId(tree(), [], null, "不存在")).toBeNull();

    const created = [
      { id: "c1", parentId: "f3", name: "新镜头" },
      { id: "c2", parentId: "c1", name: "补拍" },
      { id: "c3", parentId: null, name: "新项目" },
    ];
    expect(findChildFolderId(tree(), created, "f3", "新镜头")).toBe("c1");
    expect(findChildFolderId(tree(), created, "c1", "补拍")).toBe("c2");
    expect(findChildFolderId(tree(), created, null, "新项目")).toBe("c3");
    expect(findChildFolderId(tree(), created, "f1", "新项目")).toBeNull();
    expect(findChildFolderId([], created, "c1", "补拍")).toBe("c2");
  });
});

describe("导入目标空间文案", () => {
  it("个人空间仅自己可见，项目空间带项目名并标注成员共享", () => {
    expect(describeImportTarget("personal", "冒烟演示项目")).toBe("个人素材库（仅自己可见）");
    expect(describeImportTarget("personal", null)).toBe("个人素材库（仅自己可见）");
    expect(describeImportTarget("project", "冒烟演示项目")).toBe("项目素材库「冒烟演示项目」（项目成员共享）");
    expect(describeImportTarget("project", "  素材复用  ")).toBe("项目素材库「素材复用」（项目成员共享）");
    expect(describeImportTarget("project", null)).toBe("项目素材库（项目成员共享）");
    expect(describeImportTarget("project", "   ")).toBe("项目素材库（项目成员共享）");
  });
});
