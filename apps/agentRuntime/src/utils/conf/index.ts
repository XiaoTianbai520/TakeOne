import { createHash } from "node:crypto";
import { lstatSync, readFileSync } from "@toonflow/file";
import { join } from "node:path";
import { currentContext } from "@/utils/context";

type Snapshot = {
  settings: Record<string, unknown>;
  disabledSkills: string[];
  toolConfigs: Record<string, Record<string, unknown>>;
};

// ACT: 按用户隔离的快照缓存，每次核对 SHA-256 摘要，成本为 O(快照字节数)；超过上限时淘汰最久未用的用户。
const cache = new Map<string, { revision?: string; snapshot: Partial<Snapshot> }>();
const maxUsers = 1000;
const fallbackDataDirectory = process.env.TOONFLOW_DATA_DIR ?? join(import.meta.dirname, "../../../../../data");

function cacheFor(userId: string) {
  let entry = cache.get(userId);
  if (entry) {
    cache.delete(userId);
    cache.set(userId, entry);
    return entry;
  }
  entry = { snapshot: {} };
  cache.set(userId, entry);
  while (cache.size > maxUsers) cache.delete(cache.keys().next().value!);
  return entry;
}

function refresh(userId: string, dataDirectory: string) {
  const entry = cacheFor(userId);
  const path = join(dataDirectory, "users", userId, "settings.json");
  let source: string;
  try {
    const info = lstatSync(path);
    if (!info.isFile() || info.isSymbolicLink()) throw new Error("配置快照必须是非符号链接的普通文件");
    source = readFileSync(path, "utf8");
  } catch (cause) {
    if ((cause as NodeJS.ErrnoException).code !== "ENOENT") throw cause;
    entry.revision = undefined;
    entry.snapshot = {};
    return entry.snapshot;
  }
  const currentRevision = createHash("sha256").update(source).digest("hex");
  if (entry.revision === currentRevision) return entry.snapshot;
  let current: unknown;
  try { current = JSON.parse(source.replace(/^\uFEFF/, "")); }
  catch (cause) { throw new Error("配置快照 JSON 无效", { cause }); }
  if (!current || typeof current !== "object" || Array.isArray(current)) throw new Error("配置快照必须是 JSON 对象");
  const value = current as Record<string, unknown>;
  if (Object.hasOwn(value, "settings") && (!value.settings || typeof value.settings !== "object" || Array.isArray(value.settings))) {
    throw new Error("settings 必须是 JSON 对象");
  }
  // 接受原 conf 包装快照及直接保存的 settings 对象。
  entry.snapshot = Object.hasOwn(value, "settings") ? value : { settings: value };
  entry.revision = currentRevision;
  return entry.snapshot;
}

function get<K extends keyof Snapshot>(key: K, defaultValue: Snapshot[K]): Snapshot[K];
function get(key: string): unknown;
function get(key: string, defaultValue?: unknown): unknown {
  const { userId, dataDirectory } = currentContext();
  if (!userId) throw Object.assign(new Error("缺少可信用户身份"), { status: 401 });
  let value: unknown = refresh(userId, dataDirectory);
  for (const part of key.split(".")) {
    if (!value || typeof value !== "object" || !Object.hasOwn(value, part)) return defaultValue;
    value = (value as Record<string, unknown>)[part];
  }
  return value === undefined ? defaultValue : structuredClone(value);
}

const config = {
  /** 旧版共享快照路径，仅用于无法确定用户时的目录推导；配置读取要求可信用户。 */
  get path() { return join(fallbackDataDirectory, "settings.json"); },
  get,
};

export default config;