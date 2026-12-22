import { describe, expect, it } from "vitest";
import {
  canCopyPersonalAsset,
  copyConfirmMessage,
  flattenFolderTree,
  folderSelectOptions,
  resolveAssetAdd,
} from "@/components/assetLibrary/assetReuse";
import type { FolderNode } from "@/components/assetLibrary/types";

function folder(id: string, name: string, parentId: string | null, children: FolderNode[] = []): FolderNode {
  return {
    id,
    scope: "personal",
    ownerUserId: 1,
    projectId: null,
    parentId,
    name,
    assetCount: 0,
    createdAt: "2026-01-01T00:00:00Z",
    updatedAt: "2026-01-01T00:00:00Z",
    children,
  };
}

describe("素材复用的作用域决策", () => {
  it("个人素材加入项目画布必须走独立副本", () => {
    expect(resolveAssetAdd({ id: "p1", scope: "personal", projectId: null }, 7)).toEqual({
      mode: "copy",
      targetProjectId: 7,
    });
  });

  it("缺少作用域的旧载荷按个人素材处理，需要确认副本", () => {
    expect(resolveAssetAdd({ id: "legacy", projectId: null }, 3)).toEqual({ mode: "copy", targetProjectId: 3 });
  });

  it("当前项目的素材按稳定素材 ID 引用，不再复制", () => {
    expect(resolveAssetAdd({ id: "a1", scope: "project", projectId: 7 }, 7)).toEqual({
      mode: "reference",
      assetId: "a1",
    });
  });

  it("未打开项目或无素材标识时拒绝加入", () => {
    expect(resolveAssetAdd({ id: "p1", scope: "personal" }, null).mode).toBe("blocked");
    expect(resolveAssetAdd({ id: "p1", scope: "project", projectId: 7 }, null).mode).toBe("blocked");
    expect(resolveAssetAdd({ id: "p1", scope: "personal" }, 0).mode).toBe("blocked");
    expect(resolveAssetAdd({ id: " ", scope: "personal" }, 7).mode).toBe("blocked");
  });

  it("其他项目的素材不能加入当前项目", () => {
    const plan = resolveAssetAdd({ id: "a2", scope: "project", projectId: 9 }, 7);
    expect(plan.mode).toBe("blocked");
    if (plan.mode === "blocked") expect(plan.reason).toContain("其他项目");
  });

  it("复制确认文案明确目标项目、独立副本与共享范围", () => {
    const text = copyConfirmMessage({ id: "p1", name: "角色.png", mimeType: "image/png", mediaType: "image", scope: "personal" }, "星海计划", 7);
    expect(text).toContain("角色.png");
    expect(text).toContain("星海计划");
    expect(text).toContain("独立副本");
    expect(text).toContain("成员");
    expect(text).toContain("个人原件");
  });

  it("只有个人素材且当前用户可上传时才显示复制到项目", () => {
    const base = { scope: "personal", capabilities: { canCopyToProject: true } };
    expect(canCopyPersonalAsset(base, 7, true)).toBe(true);
    expect(canCopyPersonalAsset(base, null, true)).toBe(false);
    expect(canCopyPersonalAsset(base, 7, false)).toBe(false);
    expect(canCopyPersonalAsset({ scope: "project", capabilities: { canCopyToProject: true } }, 7, true)).toBe(false);
    expect(canCopyPersonalAsset({ scope: "personal", capabilities: { canCopyToProject: false } }, 7, true)).toBe(false);
  });
});

describe("保存对话框的文件夹选项", () => {
  const tree = [
    folder("f1", "角色", null, [
      folder("f1a", "主角", "f1", [folder("f1a1", "草图", "f1a")]),
      folder("f1b", "配角", "f1"),
    ]),
    folder("f2", "场景", null),
  ];

  it("深度优先生成带完整路径的选项", () => {
    expect(flattenFolderTree(tree)).toEqual([
      { id: "f1", label: "角色" },
      { id: "f1a", label: "角色 / 主角" },
      { id: "f1a1", label: "角色 / 主角 / 草图" },
      { id: "f1b", label: "角色 / 配角" },
      { id: "f2", label: "场景" },
    ]);
  });

  it("首项为根目录，便于不放入任何文件夹", () => {
    const options = folderSelectOptions(tree);
    expect(options[0]).toEqual({ id: "", label: "根目录（不放入文件夹）" });
    expect(options.slice(1)).toEqual(flattenFolderTree(tree));
  });

  it("空树只返回根目录", () => {
    expect(folderSelectOptions([])).toEqual([{ id: "", label: "根目录（不放入文件夹）" }]);
  });
});
