import type { Request } from "express";
import { realpath, stat } from "@toonflow/file";
import { isAbsolute, join, relative, sep } from "node:path";
import { currentContext } from "@/utils/context";

function dataDirectory() {
  return process.env.TOONFLOW_DATA_DIR ?? join(import.meta.dirname, "../../../../data");
}

async function resolveCanonicalPath(path: string) {
  if (!isAbsolute(path)) throw Object.assign(new Error("工作目录必须是绝对路径"), { status: 400 });
  return realpath(path).catch((err: NodeJS.ErrnoException) => {
    if (err.code === "ENOENT" || err.code === "ENOTDIR") throw Object.assign(new Error("工作目录不存在，请重新选择文件夹"), { status: 404 });
    throw err;
  });
}

export async function resolveProjectDirectory(path: string, data: string) {
  const directory = await resolveCanonicalPath(path);
  if (!(await stat(directory)).isDirectory()) throw Object.assign(new Error("工作目录不是文件夹，请重新选择"), { status: 404 });
  const root = await realpath(join(data, "workspaces")).catch((err: NodeJS.ErrnoException) => {
    if (err.code === "ENOENT") return null;
    throw err;
  });
  if (root) {
    const offset = relative(root, directory);
    if (offset && offset !== ".." && !offset.startsWith(`..${sep}`) && !isAbsolute(offset)) return directory;
  }
  throw Object.assign(new Error("服务器部署只能使用服务器工作区"), { status: 403 });
}

export async function resolveWorkspace(_req: Request, path: string) {
  const context = currentContext();
  if (!context.cwd) return resolveProjectDirectory(path, context.dataDirectory || dataDirectory());

  // 中间件已校验托管根目录。请求内只允许使用已绑定的项目，避免再次读取沙箱外的父目录。
  const directory = await resolveCanonicalPath(path);
  if (relative(context.cwd, directory)) throw Object.assign(new Error("只能操作当前工作区"), { status: 403 });
  return directory;
}
