import { describe, expect, it } from "vitest";
import { buildAssetQueryString } from "@/components/assetLibrary/assetQuery";

describe("assetQuery", () => {
  it("省略空参数并编码数组与搜索词", () => {
    const query = buildAssetQueryString({
      scope: "project",
      projectId: 3,
      folderId: "all",
      view: "favorites",
      mediaTypes: ["image", "video"],
      tags: ["角色,设定", "夜景"],
      q: "  海报 ",
      sort: "updated_desc",
      cursor: null,
      page: null,
      size: 40,
    });
    const params = new URLSearchParams(query);
    expect(params.get("scope")).toBe("project");
    expect(params.get("projectId")).toBe("3");
    expect(params.get("folderId")).toBeNull();
    expect(params.get("view")).toBe("favorites");
    expect(params.getAll("mediaTypes")).toEqual(["image", "video"]);
    expect(params.getAll("tags")).toEqual(["角色,设定", "夜景"]);
    expect(params.get("q")).toBe("海报");
    expect(params.get("sort")).toBe("updated_desc");
    expect(params.get("cursor")).toBeNull();
    expect(params.get("page")).toBeNull();
    expect(params.get("size")).toBe("40");
  });

  it("保留根目录与分页参数", () => {
    const params = new URLSearchParams(
      buildAssetQueryString({ scope: "personal", folderId: "root", view: "recent", page: 2, size: 20 }),
    );
    expect(params.get("folderId")).toBe("root");
    expect(params.get("view")).toBe("recent");
    expect(params.get("page")).toBe("2");
    expect(params.get("projectId")).toBeNull();
  });

  it("组合创作资产档案分组过滤且空值省略", () => {
    const grouped = new URLSearchParams(
      buildAssetQueryString({
        scope: "personal",
        profileId: "p-30",
        view: "favorites",
        mediaTypes: ["image"],
        tags: ["角色"],
        q: "林夏",
      }),
    );
    expect(grouped.get("profileId")).toBe("p-30");
    expect(grouped.get("view")).toBe("favorites");
    expect(grouped.getAll("mediaTypes")).toEqual(["image"]);
    expect(grouped.getAll("tags")).toEqual(["角色"]);
    expect(grouped.get("q")).toBe("林夏");
    const omitted = new URLSearchParams(buildAssetQueryString({ scope: "personal", profileId: "" }));
    expect(omitted.get("profileId")).toBeNull();
  });
});
