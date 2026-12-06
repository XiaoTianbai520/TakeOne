import { lstat, realpath, readdir, stat } from "@toonflow/file";
import { dirname, join, relative } from "node:path";
import type { FileSandbox } from "@toonflow/file";
import { sessionDirectory } from "@/utils/context";
import { builtinSkillDirectories } from "@/utils/skills/files";

async function optionalDirectory(path: string) {
  const info = await lstat(path).catch((cause: NodeJS.ErrnoException) => {
    if (cause.code === "ENOENT" || cause.code === "ENOTDIR") return null;
    throw cause;
  });
  return info?.isDirectory() && !info.isSymbolicLink() ? realpath(path) : undefined;
}

/**
 * 沿最近的真实祖先解析路径；首次落盘时父目录还不存在，也能发现链路上的符号链接。
 * 链路上出现符号链接时返回 undefined（不纳入可创建白名单），由写入与后续 realpath 校验拒绝。
 */
async function resolveLike(path: string): Promise<string | undefined> {
  const info = await lstat(path).catch((cause: NodeJS.ErrnoException) => {
    if (cause.code === "ENOENT" || cause.code === "ENOTDIR") return null;
    throw cause;
  });
  if (info) {
    if (info.isSymbolicLink()) return undefined;
    return realpath(path);
  }
  let parent = dirname(path);
  for (;;) {
    const ancestor = await lstat(parent).catch((cause: NodeJS.ErrnoException) => {
      if (cause.code === "ENOENT" || cause.code === "ENOTDIR") return null;
      throw cause;
    });
    if (ancestor?.isSymbolicLink()) return undefined;
    if (ancestor) return join(await realpath(parent), relative(parent, path));
    parent = dirname(parent);
  }
}

async function isDirectory(path: string) {
  return stat(path).then(value => value.isDirectory(), () => false);
}

/**
 * 网关已在 Spring Boot 完成登录与项目成员校验；Runtime 只信任内部头确立用户，
 * 并把文件访问收窄到该用户个人空间（data/users/<userId>）、当前项目及其本人会话目录。
 * 项目内的数据根只开放 users/<userId>：data/workspaces 与其他用户目录不在此根下，自然拒绝。
 */
export async function requestSandbox(userId: string, dataDirectory: string, cwd: string | undefined): Promise<FileSandbox> {
  const data = (await optionalDirectory(dataDirectory)) ?? dataDirectory;
  const roots = [join(data, "users", userId), join(data, "ffmpeg")];
  const deny: string[] = [];
  // 首次使用时尚无个人空间与本项目会话目录：允许写操作补建这两处父目录，其余越界路径仍拒绝。
  const prepare = [join(data, "users", userId)];
  if (!cwd) return { roots, deny, prepare };
  const sessions = join(cwd, ".agent", "sessions");
  const own = join(cwd, ".agent", "sessions", userId);
  roots.push(cwd, own);
  for (const path of [sessions, own]) {
    const actual = await resolveLike(path);
    if (actual && (await isDirectory(actual))) prepare.push(path);
  }
  const names = (await optionalDirectory(sessions)) ? await readdir(sessions) : [];
  deny.push(...names.filter(name => name !== userId).map(name => join(sessions, name)));
  return { roots, readOnly: builtinSkillDirectories, deny, prepare };
}
