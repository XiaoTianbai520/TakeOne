import axios, { type AxiosRequestConfig } from "axios";
import { isUnauthorized } from "@/stores/auth";

// v1.1 新增头统一使用 TakeOne 词根；工作区请求携带该标记，供网关区分流式与普通请求。
export const workspaceHeaders = { "x-takeone-workspace": "1" } as const;

// 会话 Cookie 失效后，首个 401 触发全局登出，其余并发请求不再重复跳转或弹窗。
// /auth/me 是守卫的登录态探针，未登录返回 401 属正常分支，不触发全局下线。
const sessionLess = /\/api\/auth\/(bootstrap|login|register|me)$/;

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

// 供 axios.create() 自建实例复用的同一把 401 闸门。
export async function guardAxiosError(error: unknown) {
  if (axios.isAxiosError(error) && error.response?.status === 401) await handleUnauthorized(error.config?.url ?? "");
  return Promise.reject(error);
}

// ACT: 项目内大量模块直接使用全局 axios；拦截器必须挂在默认实例上，
// 否则 /home、设置中心等页面的 401 不会触发全局下线。
axios.interceptors.response.use(undefined, guardAxiosError);

export async function requestData<T>(config: AxiosRequestConfig) {
  const { data } = await axios.request<{ code: number; data: T }>(config);
  if (data.code !== 200) throw new Error("请求未成功");
  return data.data;
}
