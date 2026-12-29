import axios from "axios";
import { createWorkspaceFileClient, workspaceTransport } from "@/lib/workspaceFileClient";
import { isCanvasFile } from "@/pages/workspace/canvasFile";
import { queryClient, setSession, type AuthUser } from "../session";

export { readCanvasDocument, writeCanvasDocument, type CanvasDocument, type CanvasNode, type CanvasEdge } from "@/lib/canvasDocument";
export type ProjectFiles = ReturnType<typeof projectFiles>;

export function projectFiles(projectId: number, userId: number) {
  function checkUser() {
    if (queryClient.getQueryData<AuthUser>(["session"])?.id !== userId) throw new Error("登录账号已变更，请重新打开画布");
  }
  const transport = workspaceTransport(async error => {
    if (axios.isAxiosError(error) && error.response?.status === 401) setSession(null);
    throw error;
  }, async (input, init) => {
    checkUser();
    const response = await fetch(input, init);
    if (response.status === 401) setSession(null);
    return response;
  });
  transport.client.interceptors.request.use(config => {
    checkUser();
    return config;
  });
  return { projectId, ...createWorkspaceFileClient(projectId, transport) };
}

export async function createCanvas(files: ProjectFiles, path: string) {
  await files.writeJson(path, { toonflowCanvas: true, nodes: [], edges: [], viewport: { x: 0, y: 0, zoom: 1 } }, true);
}

export async function firstCanvas(files: ProjectFiles, signal: AbortSignal, initialPath = "画布1.json") {
  const paths = await listCanvases(files, signal);
  if (paths.length) return paths;
  for (let i = 1; ; i++) {
    signal.throwIfAborted();
    const path = i === 1 ? initialPath : "画布" + i + ".json";
    try {
      await createCanvas(files, path);
      return [path];
    } catch (error) {
      if (!axios.isAxiosError(error) || error.response?.status !== 409 || error.response.data?.data?.code !== "EEXIST") throw error;
      if (await isCanvasFile(files, path, signal)) return [path];
    }
  }
}

export async function listCanvases(files: ProjectFiles, signal: AbortSignal) {
  return (await canvasEntries(files, signal)).map(entry => entry.path);
}

export async function canvasEntries(files: ProjectFiles, signal: AbortSignal) {
  const paths = [];
  const folders = [""];
  for (const folder of folders) {
    for (const entry of (await files.list(folder, signal)).entries) {
      if (entry.type === "directory") {
        if (entry.name.toLowerCase() !== "assets") folders.push(entry.path);
      } else if (/\.json$/i.test(entry.name) && await isCanvasFile(files, entry.path, signal)) {
        paths.push(entry);
      }
    }
  }
  return paths.sort((a, b) => a.path.localeCompare(b.path, "zh", { numeric: true }));
}
