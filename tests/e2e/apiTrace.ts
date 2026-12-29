export type ApiEvent = {
  start: number;
  method: string;
  route: string;
  status: number | "pending" | "failed";
  durationMs?: number;
  code?: number;
  errorCode?: string;
};

const routes = ["ai/media/tasks/by-key", "ai/media/tasks", "agent/canvasResult", "agent/tasks",
  "workspaces/files/read", "workspaces/files/write", "workspaces", "auth", "settings", "providers",
  "asset-library", "ai", "agent"];
const methods = new Set(["GET", "POST", "PUT", "DELETE", "PATCH", "HEAD", "OPTIONS"]);
const codes = new Set(["FILE_VERSION_CONFLICT", "EEXIST", "ENOENT", "EACCES", "ENOTDIR", "ENOTEMPTY"]);

export function beginRequest(url: string, method: string): ApiEvent | undefined {
  const path = URL.parse(url, "http://localhost")?.pathname;
  if (!path?.startsWith("/api/")) return;
  const route = routes.find(route => path === "/api/" + route || path.startsWith("/api/" + route + "/"));
  return { start: Date.now(), status: "pending", route: route ?? "other", method: methods.has(method) ? method : "other" };
}

export function errorCodes(code: unknown, errorCode: unknown) {
  return {
    code: typeof code === "number" && Number.isInteger(code) && code >= 400 && code <= 599 ? code : undefined,
    errorCode: typeof errorCode === "string" && codes.has(errorCode) ? errorCode : undefined,
  };
}

// 同名附件可能由其他夹具写入。归档前逐字段重建，禁止透传未知对象或异常正文。
export function readApiEvents(body?: Buffer): ApiEvent[] {
  if (!body || body.length > 128 * 1024) return [];
  let items: unknown;
  try { items = JSON.parse(body.toString("utf8")); } catch { return []; }
  if (!Array.isArray(items)) return [];
  const events: ApiEvent[] = [];
  for (const item of items.slice(-200)) {
    if (!item || typeof item !== "object") continue;
    const { start, method, route, status, durationMs } = item;
    if (!Number.isSafeInteger(start) || start < 0 || (!methods.has(method) && method !== "other")
        || (!routes.includes(route) && route !== "other")
        || (status !== "pending" && status !== "failed" && !(Number.isInteger(status) && status >= 100 && status <= 599))) continue;
    const event: ApiEvent = { start, method, route, status, ...errorCodes(item.code, item.errorCode) };
    if (Number.isSafeInteger(durationMs) && durationMs >= 0) event.durationMs = durationMs;
    events.push(event);
  }
  return events;
}
