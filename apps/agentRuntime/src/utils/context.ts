import { AsyncLocalStorage } from "node:async_hooks";
import { join } from "node:path";
import type { FileSandbox } from "@toonflow/file";
import { runInSandbox } from "@toonflow/file";

export type RequestContext = { userId: string; cwd?: string; dataDirectory: string; sandbox: FileSandbox };

// 网关注入的可信用户与文件沙箱只在当前请求的异步调用链内可见；缓存键同样来自这里，不跨请求共享。
const storage = new AsyncLocalStorage<RequestContext>();
// 没有请求上下文时（进程内直接调用）不启用访问控制，保持既有行为。
const unrestricted: RequestContext = { userId: "", dataDirectory: "", sandbox: { roots: [] } };

export const currentContext = () => storage.getStore() ?? unrestricted;

export function currentUserId() {
  const userId = storage.getStore()?.userId;
  // 只有请求链上确实没有用户时才算匿名；空字符串是进程内调用的占位身份。
  if (userId === undefined) throw Object.assign(new Error("缺少可信用户身份"), { status: 401 });
  return userId;
}

/** 当前请求的数据根目录 data/；请求上下文由中间件注入。 */
export function dataRoot() {
  return currentContext().dataDirectory;
}

/** 用户个人空间：data/users/<userId>，严格隔离，不与其他成员共享。 */
export const userDirectory = () => join(dataRoot(), "users", currentUserId());

/** 项目内按成员隔离的 Agent 会话目录；子 Agent 会话与主会话同目录。 */
export const sessionDirectory = (cwd: string, userId = currentUserId()) => join(cwd, ".agent", "sessions", userId);

export function runInRequestContext<T>(context: RequestContext | undefined, callback: () => T): T {
  return storage.run(context ?? unrestricted, () => runInSandbox(context?.sandbox, callback));
}

/** 跨入口的缓存键必须带上用户与作用域，避免不同用户或不同工作区的同路径互相命中。 */
export function cacheKey(scope: string, path: string) {
  const normalized = process.platform === "win32" ? path.toLowerCase() : path;
  return `${scope}\u0000${normalized}`;
}