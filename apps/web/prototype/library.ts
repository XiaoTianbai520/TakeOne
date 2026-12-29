type Row = Record<string, any>;
import data from "./items.json";
import { clips } from "./media";
const folders = ["角色参考", "海岸线"].map((name) => ({ name, id: name, parentId: null }));
const items: Row[] = data
  .filter((i) => i.kind !== "subject")
  .map((i) => {
    const saved = i.tab === "saved",
      uploaded = i.tab === "uploads";
    const time = i.date + "T" + i.time + ":00";
    return {
      ...i,
      url: clips[i.url],
      poster: i.poster && clips[i.poster],
      version: 1,
      displayName: i.name,
      hasThumbnail: !!i.poster,
      origin: i.source,
      mimeType: i.mime,
      mediaType: i.kind,
      projectId: Number(i.projectId.slice(1)),
      sizeBytes: i.size,
      canDelete: false,
      references: [],
      durationMs: i.duration ? Number(i.duration.split(":")[1]) * 1000 : null,
      ...(saved
        ? { savedAt: time, folderName: i.folder, folderId: i.folder, ...(i.kind === "subject" ? { parts: ["image"] } : {}) }
        : uploaded
          ? { fileName: i.name, uploadedAt: time, uploader: i.creator }
          : { generatedAt: time, parameters: {}, modelLabel: i.model, originalPrompt: "" }),
    };
  });
export const cover = (id: string) => items.find((i) => i.id === id)?.poster;
export const raw = (id: string) => items.find((i) => i.id === id)?.url;
export function offlineLibrary(method: string, path: string, body: Row, q: Row) {
  const [, group, id] = path.slice("/api/asset-library".length).split("/");
  if (group === "folders") {
    if (method === "get") return { items: folders };
    if (method === "post") {
      const f = { id: crypto.randomUUID(), name: body.name, parentId: null };
      folders.push(f);
      return f;
    }
  }
  if (method === "get" && id) return items.find((i) => i.id === id);
  if (method === "post" && group === "saved" && id === "move") {
    for (const key of body.items) {
      const row = items.find((i) => i.id === key.id)!;
      row.folderId = body.folderId;
      row.folderName = folders.find((f) => f.id === row.folderId)?.name;
      row.version++;
    }
    return null;
  }
  if (method === "post" && group === "saved" && !id && body.sources) {
    for (const source of body.sources) {
      const row = items.find((i) => i.id === source.id)!;
      items.unshift({
        ...row,
        id: crypto.randomUUID(),
        version: 1,
        name: source.name,
        displayName: source.name,
        tab: "saved",
        savedAt: new Date().toISOString(),
        folderId: body.folderId,
        folderName: folders.find((f) => f.id === body.folderId)?.name,
      });
    }
    return [];
  }
  if (method !== "get") throw new Error("离线版仅用于浏览、搜索、保存与移动示例素材。");
  const list = items.filter((i) => {
    if (group === "subjects" ? i.kind !== "subject" : i.kind === "subject") return false;
    if (i.tab !== (group === "generation-history" ? "history" : group === "my-uploads" ? "uploads" : "saved")) return false;
    return (
      (!q.projectId || i.projectId === q.projectId) &&
      (!q.mediaType || i.mediaType === q.mediaType) &&
      (!q.folderId || q.folderId === "all" || i.folderId === q.folderId) &&
      (!q.category || i.category === q.category) &&
      (!q.origin || i.origin === q.origin) &&
      i.name.toLowerCase().includes((q.q ?? "").toLowerCase())
    );
  });
  return { items: list, total: list.length, page: 0, size: 36 };
}

export const availableMedia = (type: string, project: number) =>
  items.filter((item) => item.mediaType === type && (item.projectId === project || item.tab === "saved"));
export function recordResult(
  projectId: number,
  name: string,
  type: string,
  path: string,
  tab: string,
  cuts?: import("./splice").Cut[],
  ratio?: number,
  mute?: boolean,
) {
  const time = new Date().toISOString();
  const sample = items.find((i) => i.kind === type && i.tab === tab) ?? items.find((i) => i.kind === type);
  const url = clips[path.split("/").pop()!] ?? path;
  items.unshift({
    ...sample,
    tab,
    id: crypto.randomUUID(),
    name,
    displayName: name,
    kind: type,
    mediaType: type,
    projectId,
    url,
    sizeBytes: undefined,
    poster: type === "image" ? url : undefined,
    hasThumbnail: type === "image",
    ...(tab === "saved" ? { savedAt: time } : { generatedAt: time }),
    folderId: null,
    folderName: null,
    source: cuts ? "composed" : "generated",
    origin: cuts ? "composed" : "generated",
    cuts,
    ratio,
    mute,
    durationMs: cuts ? cuts.reduce((d, c) => d + c.end - c.start, 0) * 1000 : null,
  });
}
