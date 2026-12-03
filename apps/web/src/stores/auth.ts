import { ref } from "vue";
import axios from "axios";
import { workspaceHeaders } from "@/lib/http";

export type SystemRole = "admin" | "user";

// 与契约 3.7 的 AuthUserProfile / CurrentUserData 对齐。
export type AuthUser = {
  id: number;
  username: string;
  nickname: string;
  role: SystemRole;
  status: "active";
  createdAt: string;
  lastLoginAt: string | null;
  helloCompleted: boolean;
};

type ApiEnvelope<T> = { code: number; data: T; message?: string };

export const currentUser = ref<AuthUser | null>(null);
export const bootstrapState = ref<{ hasUsers: boolean; allowRegistration: boolean } | null>(null);

// ACT: 服务端快照按用户隔离，前端只做缓存镜像；切换账号时必须整体清空，避免串号。
const accountStorageKeys = ["toonflow.projectList", "toonflow.developer"];
export const ownerStorageKey = "takeOne.account.owner";
let storageOwner: string | null = null;

export function clearAccountCaches() {
  // 旧版本的键没有账号命名空间，无法判断归属，直接删除；不扫描浏览器里任意缓存键。
  for (const key of accountStorageKeys) localStorage.removeItem(key);
  // 当前账号命名空间下的镜像缓存随账号失效一起清除，避免在共享电脑上被下一个登录者读到。
  if (storageOwner) for (const key of accountStorageKeys) localStorage.removeItem(`${storageOwner}:${key}`);
  localStorage.removeItem(ownerStorageKey);
  storageOwner = null;
}

export function markAccountCachesOwner(userId: number) {
  if (storageOwner === String(userId)) return;
  // 旧版本留下的无主缓存无法判断归属，直接丢弃，避免上一账号的项目列表泄漏给新账号。
  if (storageOwner !== null) clearAccountCaches();
  localStorage.setItem(ownerStorageKey, storageOwner = String(userId));
}

let pendingCurrentUser: Promise<AuthUser> | null = null;
let accountRevision = 0;

export async function fetchCurrentUser() {
  const revision = accountRevision;
  const { data } = await axios.get<ApiEnvelope<Omit<AuthUser, "helloCompleted"> & { helloCompleted?: boolean }>>("/api/auth/me", {
    headers: { "Cache-Control": "no-cache", ...workspaceHeaders },
  });
  if (data.code !== 200 || !data.data) throw new Error(data.message || "无法确认登录状态");
  if (revision !== accountRevision) {
    if (currentUser.value) return currentUser.value;
    throw new Error("登录状态已变更");
  }
  markAccountCachesOwner(data.data.id);
  currentUser.value = { ...data.data, helloCompleted: data.data.helloCompleted === true };
  return currentUser.value;
}

// ACT: 仅用于路由守卫；并发导航合并为一次 /api/auth/me，避免每次跳转都重复请求。
// 登录/注册直接写入 currentUser，不经过这里，避免与守卫中尚未返回的旧请求互相覆盖。
export function ensureCurrentUser() {
  if (currentUser.value) return Promise.resolve(currentUser.value);
  pendingCurrentUser ??= fetchCurrentUser().finally(() => { pendingCurrentUser = null; });
  return pendingCurrentUser;
}

// 账号状态在服务端被修改（如完成 /hello 引导）后必须刷新快照，否则守卫会继续使用登录时的旧值。
export async function refreshCurrentUser() {
  pendingCurrentUser = null;
  return fetchCurrentUser();
}

export function forgetCurrentUser() {
  accountRevision++;
  pendingCurrentUser = null;
  currentUser.value = null;
  bootstrapState.value = null;
}

export async function fetchBootstrap() {
  const { data } = await axios.get<ApiEnvelope<{ hasUsers: boolean; allowRegistration: boolean }>>("/api/auth/bootstrap", {
    headers: { "Cache-Control": "no-cache" },
  });
  if (data.code !== 200 || !data.data) throw new Error(data.message || "读取登录配置失败");
  bootstrapState.value = data.data;
  return data.data;
}

export async function login(input: { username: string; password: string; rememberMe: boolean }) {
  const { data } = await axios.post<ApiEnvelope<AuthUser>>("/api/auth/login", input);
  if (data.code !== 200 || !data.data) throw new Error(data.message || "登录失败");
  accountRevision++;
  clearAccountCaches();
  markAccountCachesOwner(data.data.id);
  currentUser.value = { ...data.data, helloCompleted: data.data.helloCompleted === true };
  return currentUser.value;
}

export async function register(input: { username: string; nickname?: string; password: string; rememberMe: boolean }) {
  const { data } = await axios.post<ApiEnvelope<AuthUser>>("/api/auth/register", input);
  if (data.code !== 200 || !data.data) throw new Error(data.message || "注册失败");
  accountRevision++;
  clearAccountCaches();
  markAccountCachesOwner(data.data.id);
  currentUser.value = { ...data.data, helloCompleted: data.data.helloCompleted === true };
  return currentUser.value;
}

export async function logout() {
  // 即使服务端会话已失效，也要让本地回到登录页。
  await axios.post("/api/auth/logout").catch(() => undefined);
  clearAccountCaches();
  forgetCurrentUser();
}

export async function updateProfile(nickname: string) {
  const { data } = await axios.patch<ApiEnvelope<AuthUser>>("/api/auth/profile", { nickname });
  if (data.code !== 200 || !data.data) throw new Error(data.message || "个人资料更新失败");
  if (currentUser.value) currentUser.value = { ...currentUser.value, ...data.data, helloCompleted: currentUser.value.helloCompleted };
  return currentUser.value;
}

export async function changePassword(oldPassword: string, newPassword: string) {
  const { data } = await axios.put<ApiEnvelope<null>>("/api/auth/password", { oldPassword, newPassword });
  if (data.code !== 200) throw new Error(data.message || "密码修改失败");
}

export function isNewPasswordValid(password: string) {
  const length = Array.from(password).length;
  return length >= 8 && length <= 72 && !/[\uD800-\uDFFF]/u.test(password);
}

// 全局 401：会话过期、账号被禁用或被管理员重置密码时立即退回登录页。
// ACT: 并发请求同时 401 时只放行第一个跳转，其余复用同一次下线，避免守卫反复触发 /auth/me 形成 401 循环。
let pendingUnauthorized: Promise<void> | null = null;
export function isUnauthorized() {
  if (window.location.hash.startsWith("#/login")) return Promise.resolve();
  pendingUnauthorized ??= (async () => {
    clearAccountCaches();
    forgetCurrentUser();
    const { default: router } = await import("@/router");
    const current = router.currentRoute.value;
    await router.replace({ path: "/login", query: { redirect: current.fullPath.startsWith("/login") ? undefined : current.fullPath } });
  })().finally(() => { pendingUnauthorized = null; });
  return pendingUnauthorized;
}

export function isAdmin() {
  return currentUser.value?.role === "admin";
}

export function displayName(user: { nickname?: string; username: string }) {
  return user.nickname && user.nickname !== user.username ? `${user.nickname} (${user.username})` : user.username;
}
