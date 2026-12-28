import { requireProjectId } from "./projectId";
import axios from "axios";

// v1.1 新增头统一使用 TakeOne 词根；工作区请求携带该标记，供网关区分流式与普通请求。
export const workspaceHeaders = { "x-takeone-workspace": "1" } as const;

type WorkspaceEntry = { id: string; revision: string; name: string; path: string; type: "file" | "directory" };
export type TextSnapshot = { fileId?: string; text: string; revision: string; encoding: "utf-8" | "utf-8-bom" | "utf-16le" | "utf-16be" };
type FileIdentity = { projectId: number };

export function workspaceTransport(
  guardAxiosError?: (error: unknown) => Promise<never>,
  guardedFetch: (input: RequestInfo | URL, init?: RequestInit) => Promise<Response> = fetch,
) {
  const client = axios.create({ baseURL: "/api/workspaces/files", headers: { ...workspaceHeaders } });
  if (guardAxiosError) client.interceptors.response.use(undefined, guardAxiosError);
  return { client, guardedFetch };
}

const fileUrls = new Map<string, { directory: string; path: string; url: Promise<string>; users: number }>();

function cachePath(path: string) {
  return path.replaceAll("\\", "/").split("/").filter(part => part && part !== ".").join("/").toLowerCase();
}

function invalidateUrls(directory: string, path: string) {
  // ACT: 仅失效时保守合并路径写法；实际读取仍交服务端校验，区分大小写的文件最多多读一次。
  directory = cachePath(directory);
  path = cachePath(path);
  for (const [key, entry] of fileUrls) {
    const entryPath = cachePath(entry.path);
    if (cachePath(entry.directory) === directory && (entryPath === path || entryPath.startsWith(`${path}/`))) fileUrls.delete(key);
  }
}

function toIdentity(value: number | string | undefined): FileIdentity {
  if (value === undefined || value === "") throw new Error("请先选择工作目录");
  return { projectId: requireProjectId(value) };
}

export function isWorkspaceRevisionConflict(error: unknown) {
  if (!axios.isAxiosError<{ data?: { code?: string } }>(error) || error.response?.status !== 409) return false;
  const code = error.response.data?.data?.code;
  return code === "FILE_VERSION_CONFLICT";
}

// 跨异步步骤传入固定项目 ID。仅在单次操作内解析现有工作台的动态目录。
export function createWorkspaceFileClient(
  directory: number | string | (() => number | string | undefined),
  { client, guardedFetch } = workspaceTransport(),
) {
  function getIdentity(): FileIdentity {
    return toIdentity(typeof directory === "function" ? directory() : directory);
  }

  async function list(path = "", signal?: AbortSignal) {
    const identity = getIdentity();
    const { data } = await client.get<{ data: { empty: boolean; entries: WorkspaceEntry[] } }>("/list", { params: { ...identity, path }, signal });
    return { ...data.data, directory: String(identity.projectId) };
  }

  async function stat(path: string, signal?: AbortSignal) {
    const { data } = await client.get<{
      data: {
        id: string;
        revision: string;
        sha256?: string;
        type?: "file" | "directory";
        name?: string;
        path?: string;
        kind?: "document" | "canvas" | "image" | "video" | "audio" | "binary";
      };
    }>("/stat", {
      params: { ...getIdentity(), path }, signal,
    });
    return data.data;
  }

  async function read(path: string, signal?: AbortSignal, expected?: { id: string; revision: string }) {
    const { data } = await client.get<ArrayBuffer>("/read", { params: { ...getIdentity(), path, expectedFileId: expected?.id, expectedRevision: expected?.revision }, responseType: "arraybuffer", signal });
    return data;
  }

  async function importImage(url: string) {
    const { data } = await client.post<{ data: { path: string; mimeType: string } }>("/importImage", { ...getIdentity(), url });
    return data.data;
  }

  function acquireUrl(path: string, mimeType?: string) {
    const identity = getIdentity();
    const directory = String(identity.projectId);
    const key = JSON.stringify([identity, path, mimeType]);
    let entry = fileUrls.get(key);
    if (!entry) {
      // 媒体流由原生 fetch 读取，会话失效时同样触发全局 401 下线。
      const query = new URLSearchParams({ ...Object.fromEntries(Object.entries(identity).map(([name, value]) => [name, String(value)])), path });
      const url = guardedFetch(`${client.defaults.baseURL}/read?${query}`, { cache: "no-store" })
        .then(async response => {
          if (!response.ok) throw new Error(`读取文件失败（${response.status}）`);
          return mimeType ? new Blob([await response.arrayBuffer()], { type: mimeType }) : response.blob();
        })
        .then(blob => URL.createObjectURL(blob));
      entry = { directory, path, url, users: 0 };
      fileUrls.set(key, entry);
      const current = entry;
      void url.catch(() => { if (fileUrls.get(key) === current) fileUrls.delete(key); });
    }
    const current = entry;
    current.users++;
    let released = false;
    return {
      url: current.url,
      release() {
        if (released) return;
        released = true;
        if (--current.users) return;
        if (fileUrls.get(key) === current) fileUrls.delete(key);
        // 等待中的读取也要在最后一个使用者离开后释放，不撤销其他节点仍使用的 URL。
        void current.url.then(url => URL.revokeObjectURL(url), () => {});
      },
    };
  }

  async function readText(path: string, maxBytes?: number, signal?: AbortSignal) {
    if (maxBytes !== undefined && (!Number.isSafeInteger(maxBytes) || maxBytes < 1)) throw new Error("读取字节数必须为正整数");
    try {
      const { data } = await client.get<string>("/read", {
        params: { ...getIdentity(), path }, responseType: "text", transformResponse: [], signal,
        headers: maxBytes === undefined ? undefined : { Range: `bytes=0-${maxBytes - 1}` },
      });
      return data;
    } catch (error) {
      if (maxBytes !== undefined && axios.isAxiosError(error) && error.response?.status === 416 && error.response.headers["content-range"] === "bytes */0") return "";
      throw error;
    }
  }

  async function readJson<T = unknown>(path: string, signal?: AbortSignal): Promise<T> {
    const text = await readText(path, undefined, signal);
    signal?.throwIfAborted();
    return JSON.parse(text);
  }

  async function readTextSnapshot(path: string, options?: { maxBytes?: number; signal?: AbortSignal; expectedFileId?: string; expectedRevision?: string }): Promise<TextSnapshot> {
    if (options?.maxBytes !== undefined && (!Number.isSafeInteger(options.maxBytes) || options.maxBytes < 1)) throw new Error("读取字节数必须为正整数");
    const { data } = await client.get<{ data: TextSnapshot }>("/read", {
      params: { ...getIdentity(), path, snapshot: true, maxBytes: options?.maxBytes,
        expectedFileId: options?.expectedFileId, expectedRevision: options?.expectedRevision }, signal: options?.signal,
    });
    return data.data;
  }

  async function writeTextSnapshot(path: string, text: string, snapshot: Pick<TextSnapshot, "revision" | "encoding" | "fileId">) {
    const identity = getIdentity();
    const key = String(identity.projectId);
    const { data } = await client.put<{ data: { revision: string } }>("/write", text, {
      params: { ...identity, path, expectedRevision: snapshot.revision, expectedFileId: snapshot.fileId, encoding: snapshot.encoding },
      headers: { "Content-Type": "application/octet-stream" },
    });
    invalidateUrls(key, path);
    return data.data.revision;
  }

  async function putFile(path: string, content: string | Blob | ArrayBuffer, exclusive: boolean, signal?: AbortSignal) {
    const identity = getIdentity();
    const key = String(identity.projectId);
    const response = await client.put<{ data: { id: string; revision: string } }>("/write", content, { params: { ...identity, path, exclusive }, signal, headers: { "Content-Type": "application/octet-stream" } });
    invalidateUrls(key, path);
    return response;
  }

  async function createScript(canvas: { path: string; fileId: string; revision: string }, nodeId: string, text: string, signal: AbortSignal) {
    const response = await client.post<{ data: {fileId: string; revision: string; canvasRevision: string} }>(
      "/script", { ...canvas, ...getIdentity(), nodeId, text }, { signal });
    return response.data.data;
  }

  async function createBinary(path: string, content: Blob | ArrayBuffer, signal?: AbortSignal) {
    return (await putFile(path, content, true, signal)).data.data;
  }

  async function write(path: string, content: string | Blob | ArrayBuffer, exclusive = false, signal?: AbortSignal) {
    await putFile(path, content, exclusive, signal);
  }

  function writeJson(path: string, data: unknown, exclusive = false) {
    return write(path, `${JSON.stringify(data, null, 2)}\n`, exclusive);
  }

  // 乐观锁写入：携带读取时的 revision，服务端内容已变化时返回 409 FILE_VERSION_CONFLICT，由调用方提示冲突而不是静默覆盖。
  async function writeJsonSnapshot(path: string, data: unknown, revision: string, fileId?: string) {
    return writeTextSnapshot(path, `${JSON.stringify(data, null, 2)}\n`, { revision, fileId, encoding: "utf-8" });
  }

  // 判断 409 是否为 revision 乐观锁冲突（而非同名占用等其他 409）。
  const isRevisionConflict = isWorkspaceRevisionConflict;

  async function rename(path: string, target: string) {
    const identity = getIdentity();
    const key = String(identity.projectId);
    await client.post("/rename", { ...identity, path, target });
    invalidateUrls(key, path);
    invalidateUrls(key, target);
  }

  async function copy(path: string, target: string) {
    const identity = getIdentity();
    const key = String(identity.projectId);
    await client.post("/copy", { ...identity, path, target });
    invalidateUrls(key, target);
  }

  async function remove(path: string, recursive = false, expected?: { id: string; revision: string }) {
    const identity = getIdentity();
    const key = String(identity.projectId);
    await client.delete("/remove", { data: { ...identity, path, recursive, expectedRevision: expected?.revision, expectedFileId: expected?.id } });
    invalidateUrls(key, path);
  }

  async function mkdir(path: string) {
    await client.post("/mkdir", { ...getIdentity(), path });
  }

  // ACT: 当前目录逐次读取；跨 await 或防抖的操作传入目录字符串，固定本次目标。
  return { list, stat, read, importImage, acquireUrl, readText, readJson, readTextSnapshot, writeTextSnapshot, write, createScript, createBinary, writeJson, writeJsonSnapshot, isRevisionConflict, rename, copy, remove, mkdir };
}
