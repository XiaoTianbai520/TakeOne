import type { AssetQuery } from "./types";

/** 构造 /assets 查询串：数组用重复参数，避免标签内的逗号被后端按 CSV 拆分。 */
export function buildAssetQueryString(query: AssetQuery): string {
  const params = new URLSearchParams();
  const set = (key: string, value: string | number | null | undefined) => {
    if (value === null || value === undefined) return;
    const text = String(value);
    if (text.length > 0) params.set(key, text);
  };
  set("scope", query.scope);
  set("projectId", query.projectId);
  if (query.folderId && query.folderId !== "all") set("folderId", query.folderId);
  set("profileId", query.profileId);
  set("view", query.view);
  for (const type of query.mediaTypes ?? []) params.append("mediaTypes", type);
  for (const tag of query.tags ?? []) params.append("tags", tag);
  set("q", query.q?.trim());
  set("sort", query.sort);
  set("cursor", query.cursor);
  set("page", query.page);
  set("size", query.size);
  return params.toString();
}
