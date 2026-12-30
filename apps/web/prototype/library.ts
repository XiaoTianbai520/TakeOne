type Row = Record<string, any>;
import data from "./items.json";
import { clips } from "./media";
import type { ListedProject } from "@/projects";
import { projectStore } from "./canvas";
import { nextAssetName } from "@/canvas/nodeTypes";
import { inferMimeType } from "@/components/assetLibrary/assetFormat";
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
// 仅本次页面内可用。用浏览器本地地址预览，刷新后自动释放。
export function previewUpload(projectId: number, file: File, key?: string) {
  const existing = key && items.find(item => item.projectId === projectId && item.key === key);
  if (existing) return existing;
  const mimeType = inferMimeType(file.name, file.type);
  const mediaType = mimeType.split("/")[0];
  if (!file.size || !["image", "video", "audio"].includes(mediaType)) throw Error("请选择非空的图片、视频或音频文件。");
  const url = URL.createObjectURL(file);
  const row = {
    projectId, key, id: crypto.randomUUID(), version: 1, tab: "uploads", kind: mediaType, mediaType, mimeType,
    name: file.name, displayName: file.name, fileName: file.name, sizeBytes: file.size, url,
    poster: mediaType === "image" ? url : undefined, hasThumbnail: mediaType === "image",
    uploadedAt: new Date().toISOString(), uploader: "我（离线预览）", canDelete: false,
  };
  items.unshift(row);
  return row;
}
const plans = new Map<string, Row>();
function placement(body: Row, projects: ListedProject[], members: (project: ListedProject) => string[]) {
  const plan = body.confirm ? plans.get(body.token) : body;
  const project = projects.find(p => p.id === plan?.projectId);
  if (!plan || !project || !plan.sources?.length) throw Error("请重新选择项目和素材。");
  const rows: Row[] = plan.sources.map((key: Row) => {
    const row = items.find(item => item.id === key.id && item.version === key.version);
    if (!row || (row.tab !== "saved" && !projects.some(p => p.id === row.projectId))) throw Error("素材已变化，请重新选择。");
    return row;
  });
  const store = projectStore(project.id);
  const current = store.canvases.get(plan.path);
  if (plan.create ? current : !current || current.id !== plan.expectedFileId || String(current.revision) !== plan.expectedRevision)
    throw Error("画布已变化或存在同名画布，请重新选择。");
  if (!body.confirm) {
    const token = crypto.randomUUID();
    plans.set(token, plan);
    return {
      token, projectName: project.name, path: plan.path, memberCount: project.memberCount, members: members(project),
      names: rows.map(row => row.displayName), references: [],
      sharing: rows.some(row => row.tab !== "history" || row.projectId !== project.id),
    };
  }
  plans.delete(body.token);
  const file = current ?? store.add(plan.path, { toonflowCanvas: true, nodes: [], edges: [], viewport: { x: 0, y: 0, zoom: 1 } });
  const { nodes } = file.doc;
  const left = nodes.reduce((x: number, n: Row) => Math.max(x, n.position.x + (n.data?.cardWidth ?? 360) + 70), 0);
  const nodeIds = rows.map((row, index) => {
    const id = crypto.randomUUID();
    const k = row.mediaType;
    const data = row.cuts
      ? { cuts: row.cuts, ratio: row.ratio, mute: row.mute, origin: "composed" }
      : { outputs: { [k]: { dataType: k.toUpperCase(), value: { url: row.url, mimeType: row.mimeType } } } };
    nodes.push({
      id, type: k + "Node", position: { x: left + index * 422, y: 100 },
      data: { ...data, label: nextAssetName(nodes, row.displayName) },
    });
    return id;
  });
  store.pending.set(plan.path, nodeIds);
  return { projectId: project.id, path: plan.path, nodeIds, revision: String(++file.revision) };
}

export function offlineLibrary(method: string, path: string, body: Row, q: Row, projects: ListedProject[], members: (project: ListedProject) => string[]) {
  const [, group, id] = path.slice("/api/asset-library".length).split("/");
  if (group === "placements") return placement(body, projects, members);
  if (group === "my-uploads" && method === "post") throw Error("离线演示不支持上传");
  const visible = items.filter(i => i.tab === "saved" || projects.some(p => p.id === i.projectId));
  const display = (item: Row) => ({ ...item, projectName: projects.find(p => p.id === item.projectId)?.name ?? item.projectName });
  if (group === "folders") {
    if (method === "get") return { items: folders };
    if (method === "post") {
      const f = { id: crypto.randomUUID(), name: body.name, parentId: null };
      folders.push(f);
      return f;
    }
  }
  if (method === "get" && id) {
    const item = visible.find(i => i.id === id);
    if (!item) throw Error("未找到素材。");
    return display(item);
  }
  if (method === "patch" && group === "assets") {
    const item = visible.find(i => i.id === id && i.tab === "saved");
    if (!item || item.version !== body.expectedVersion) throw Error("素材已更新，请重新选择。");
    item.name = item.displayName = body.name;
    item.folderId = body.folderId;
    item.folderName = folders.find(f => f.id === body.folderId)?.name;
    item.version++;
    return display(item);
  }
  if (method === "post" && group === "saved" && id === "move") {
    const target = folders.find(f => f.id === body.folderId);
    if (!target && body.folderId !== "root") throw Error("目标文件夹已不存在。");
    const moving = body.items.map((key: Row) => {
      const row = visible.find((i) => i.id === key.id && i.tab === "saved");
      if (!row || row.version !== key.expectedVersion) throw Error("素材已变更，请重新选择。");
      return row;
    });
    const names = new Set(visible.filter(i => i.tab === "saved" && (i.folderId ?? "root") === body.folderId &&
      !moving.includes(i)).map(i => i.displayName));
    for (const row of moving) {
      if (names.has(row.displayName)) throw Error("目标文件夹有同名素材，本次未移动任何素材。");
      names.add(row.displayName);
    }
    for (const row of moving) {
      row.folderId = body.folderId;
      row.folderName = target?.name;
      row.version++;
    }
    return null;
  }
  if (method === "post" && group === "saved" && !id && body.sources) {
    for (const source of body.sources) {
      const row = visible.find((i) => i.id === source.id);
      if (!row) throw Error("未找到来源素材。");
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
  const list = visible.filter((i) => {
    if (group === "subjects" ? i.kind !== "subject" : i.kind === "subject") return false;
    if (i.tab !== (group === "generation-history" ? "history" : group === "my-uploads" ? "uploads" : "saved")) return false;
    return (
      (!q.projectId || i.projectId === q.projectId) &&
      (!q.mediaType || i.mediaType === q.mediaType) &&
      (!q.folderId || q.folderId === "all" || (i.folderId ?? "root") === q.folderId) &&
      (!q.category || i.category === q.category) &&
      (!q.origin || i.origin === q.origin) &&
      i.name.toLowerCase().includes((q.q ?? "").toLowerCase())
    );
  });
  const page = q.page ?? 0;
  return { items: list.slice(page * 36, (page + 1) * 36).map(display), total: list.length, page, size: 36 };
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
