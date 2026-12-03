import axios from "axios";
import { isUnauthorized } from "@/stores/auth";

// v1.1 新增头统一使用 TakeOne 词根；工作区请求携带该标记，供网关区分流式与普通请求。
export const workspaceHeaders = { "x-takeone-workspace": "1" } as const;

// 会话 Cookie 失效后，首个 401 触发全局登出，其余并发请求不再重复跳转或弹窗。
const sessionLess = /\/api\/auth\/(bootstrap|login|register)$/;

async function handleUnauthorized(url: string) {
  if (sessionLess.test(url.split("?")[0]!)) return false;
  await isUnauthorized();
  return true;
}

// 原生 fetch（NDJSON / SSE）与 axios 共用同一把 401 闸门。
export async function guardedFetch(input: RequestInfo | URL, init?: RequestInit) {
  const response = await fetch(input, init);
  if (response.status === 401) await handleUnauthorized(typeof input === "string" ? input : input instanceof URL ? input.pathname : input.url);
  return response;
}

export const http = axios.create();

http.interceptors.response.use(undefined, async error => {
  if (axios.isAxiosError(error) && error.response?.status === 401) await handleUnauthorized(error.config?.url ?? "");
  return Promise.reject(error);
});