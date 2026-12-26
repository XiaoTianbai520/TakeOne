import { request } from "../session";
import type { ProjectFiles } from "../canvas/files";

export type Entry = { name: string; path: string } & (
  | { type: "directory"; kind: "directory" }
  | { type: "file"; id: string; revision: string; kind: "document" | "canvas" | "image" | "video" | "audio" | "binary"; sizeBytes: number }
);

export async function list(files: ProjectFiles, signal: AbortSignal, path = "", recursive = true) {
  const { entries } = await request<{ entries: Entry[] }>({
    url: "/api/workspaces/files/list",
    params: { projectId: files.projectId, path, recursive },
    signal,
  });
  return entries.filter((item) => !/^\.(?:agent|toonflow)(?:\/|$)/i.test(item.path));
}
