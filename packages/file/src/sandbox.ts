import { isAbsolute, relative, resolve, sep, dirname } from "node:path";
import { lstatSync, mkdirSync } from "node:fs";
import { AsyncLocalStorage } from "node:async_hooks";

/** 入站文件沙箱：所有入站路径必须落在任一 root 内，且不得落在 deny 内（如他人的 Agent 会话目录）。 */
export type FileSandbox = {
  roots: string[];
  readOnly?: string[];
  deny?: string[];
  /**
   * 可创建的父目录：仅用于首次落盘时（个人空间、本人会话目录）缺目录自动建，
   * 其余越界路径一律拒绝。目录名含 Windows 设备名等不可创建项时跳过，交由底层报错。
   */
  prepare?: string[];
};

// ACT: 单进程内按异步调用链隔离的入站文件沙箱；未注册时与直接调用原生 fs 行为一致。
// 只做路径形态与归属校验，realpath/符号链接边界仍由调用方负责。
const storage = new AsyncLocalStorage<FileSandbox | undefined>();

export function activeSandbox() {
  return storage.getStore();
}

export function runInSandbox<T>(sandbox: FileSandbox | undefined, callback: () => T): T {
  return storage.run(sandbox, callback);
}

export function runInSandboxAsync<T>(sandbox: FileSandbox | undefined, callback: () => Promise<T>): Promise<T> {
  return storage.run(sandbox, callback);
}

function within(root: string, path: string) {
  const offset = relative(root, path);
  return offset !== ".." && !offset.startsWith(`..${sep}`) && !isAbsolute(offset);
}

function contains(root: string, path: string) {
  const target = resolve(root);
  const value = resolve(path);
  return process.platform === "win32"
    ? within(target.toLowerCase(), value.toLowerCase())
    : within(target, value);
}

function creatable(path: string) {
  return path.split(/[\\/]/).every(part => !part || !/^(?:con|prn|aux|nul|com[1-9¹²³]|lpt[1-9¹²³])(?:\.|$)/i.test(part.trimEnd()));
}

/**
 * 写操作前补建缺失的父目录：等价于「允许为个人空间与本人会话目录首次落盘」，
 * 已存在（含指向其他位置的符号链接）时保留原样，由真实写入与后续 realpath 校验兜底。
 */
function prepareDirectory(sandbox: FileSandbox, path: string) {
  const roots = sandbox.prepare ?? [];
  if (!roots.length) return;
  const target = resolve(path);
  if (!roots.some(root => within(resolve(root), target))) return;
  for (let parent = dirname(target); ; parent = dirname(parent)) {
    if (roots.some(root => resolve(root) === parent)) break;
    let exists = true;
    try { exists = lstatSync(parent).isDirectory(); }
    catch (error) { if ((error as NodeJS.ErrnoException).code !== "ENOENT") throw error; exists = false; }
    if (exists) break;
    if (!creatable(parent)) break;
    try { mkdirSync(parent, { recursive: true }); break; }
    catch (error) { if ((error as NodeJS.ErrnoException).code !== "ENOENT") throw error; }
  }
}

export function assertFileSandbox(path: string, kind: "read" | "write" | "metadata" = "read") {
  const sandbox = activeSandbox();
  // 空根表示明确不限制（进程内直调），只有声明了受控根才启用校验。
  if (!sandbox?.roots?.length) return;
  // 解析本人会话的真实路径需要核对共同父目录；目录枚举和修改仍然受限。
  if (sandbox.deny?.some(deny => contains(deny, path) || (kind !== "metadata" && contains(path, deny)))) {
    throw Object.assign(new Error("禁止访问该目录"), { code: "EACCES", path });
  }
  const readOnly = sandbox.readOnly?.some(root => contains(root, path));
  if ((kind === "write" && readOnly) || (!readOnly && !sandbox.roots.some(root => contains(root, path)))) {
    throw Object.assign(new Error("只能操作当前授权范围内的文件"), { code: "EACCES", path });
  }
  if (kind === "write") prepareDirectory(sandbox, path);
}
