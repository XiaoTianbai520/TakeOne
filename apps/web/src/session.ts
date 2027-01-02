import { QueryClient, useQuery } from "@tanstack/react-query";
import axios, { type AxiosRequestConfig } from "axios";

export type AuthUser = {
  id: number;
  username: string;
  nickname: string;
  role: "admin" | "user";
  status: "active";
  createdAt: string;
  lastLoginAt: string | null;
  helloCompleted: boolean;
};

export const queryClient = new QueryClient({
  defaultOptions: { queries: { retry: false } },
});
const sessionKey = ["session"] as const;
export const api = axios.create({ headers: { "x-takeone-workspace": "1" } });

// 同源标签页只广播会话变化，不传输账号资料或凭据。
const sessionChannel = new BroadcastChannel("takeOne.session");
sessionChannel.onmessage = () => {
  setSession(null, false);
  void refreshSession();
};

function clearReviewDrafts(user: AuthUser | null) {
  // 刷新时保留同账号草稿；退出或切换账号后清除私人副本。
  try {
    if (typeof sessionStorage === "undefined") return;
    for (const key of Object.keys(sessionStorage)) {
      if (key.startsWith("takeOne.review.") && (!user || !key.startsWith("takeOne.review." + user.id + "."))) {
        sessionStorage.removeItem(key);
      }
    }
  } catch { /* 禁用存储时仍允许登录与退出。 */ }
}

export function setSession(user: AuthUser | null, announce = true) {
  void queryClient.cancelQueries({ queryKey: sessionKey });
  const previous = queryClient.getQueryData<AuthUser | null>(sessionKey);
  if (previous?.id !== user?.id) {
    clearReviewDrafts(user);
    queryClient.removeQueries({ predicate: query => query.queryKey[0] !== "session" });
    queryClient.getMutationCache().clear();
  }
  queryClient.setQueryData(sessionKey, user);
  if (announce && previous?.id !== user?.id) sessionChannel.postMessage("changed");
}

api.interceptors.response.use(undefined, async error => {
  // 下载成功返回文件，接口错误仍采用与普通请求相同的 JSON 结构。
  if (axios.isAxiosError(error) && error.response?.data instanceof Blob &&
      error.response.data.type.includes("application/json")) {
    const response = error.response;
    try {
      response.data = JSON.parse(await response.data.text());
    } catch {
      // 非法错误正文保留原始响应，仍按 HTTP 状态处理会话。
    }
  }
  // 被其他管理员降级时登录仍有效，重新读取系统角色并卸载管理面板。
  if (axios.isAxiosError(error) && error.response?.status === 403 &&
      error.response.data?.data?.code === "FORBIDDEN_ROLE" && error.config?.url !== "/api/auth/me" &&
      queryClient.getQueryData<AuthUser>(sessionKey)?.role === "admin") {
    void refreshSession();
  }
  if (axios.isAxiosError(error) && error.response?.status === 401 &&
      !(error.config?.url === "/api/auth/password" && error.response.data?.data?.code === "INVALID_CREDENTIALS") &&
      !["/api/auth/login", "/api/auth/register", "/api/auth/me"].includes(error.config?.url ?? "")) {
    setSession(null);
  }
  return Promise.reject(error);
});

export function errorText(error: unknown) {
  if (axios.isAxiosError(error)) return String(error.response?.data?.message || "网络异常，请重试");
  return error instanceof Error ? error.message : "请求失败，请重试";
}

export async function request<T>(config: AxiosRequestConfig): Promise<T> {
  const { data } = await api.request<{ code: number; data: T; message?: string }>(config);
  if (data.code !== 200) throw new Error(data.message || "请求失败");
  return data.data;
}

export function useSession() {
  return useQuery({
    queryKey: sessionKey,
    queryFn: async ({ signal }) => {
      try {
        const user = await request<AuthUser>({ url: "/api/auth/me", signal });
        if (!signal.aborted) clearReviewDrafts(user);
        return user;
      } catch (error) {
        if (axios.isAxiosError(error) && error.response?.status === 401) {
          clearReviewDrafts(null);
          queryClient.removeQueries({ predicate: query => query.queryKey[0] !== "session" });
          queryClient.getMutationCache().clear();
          return null;
        }
        throw error;
      }
    },
    staleTime: Infinity,
    refetchOnWindowFocus: "always",
  });
}

export function useUser(): AuthUser {
  const { data } = useSession();
  if (!data) throw new Error("登录已失效");
  return data;
}

export async function refreshSession() {
  await queryClient.invalidateQueries({ queryKey: sessionKey });
}

export async function logout() {
  await request({ method: "POST", url: "/api/auth/logout" });
  setSession(null);
}
