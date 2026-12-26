import { useQuery } from "@tanstack/react-query";
import { createContext, useContext } from "react";
import { type AuthUser, queryClient, request, useUser } from "../session";

export type Settings = Record<string, unknown> & {
  ui?: Record<string, unknown>;
  general?: Record<string, unknown>;
};

const settingsKey = (userId: number) => ["settings", userId] as const;
const readSettings = (signal?: AbortSignal) => request<Settings>({ url: "/api/settings/get", signal });

export const SettingsContext = createContext<Settings | null>(null);

export function useSettings() {
  const value = useContext(SettingsContext);
  if (!value) throw new Error("尚未加载个人设置");
  return value;
}

export function useSettingsQuery() {
  const user = useUser();
  return useQuery({
    queryKey: settingsKey(user.id),
    queryFn: ({ signal }) => readSettings(signal),
    staleTime: Infinity,
  });
}

// /settings/save 整份覆盖。串行读取并合并最新设置，切换账号后不再提交旧表单。
let saveQueue = Promise.resolve();
export function saveSettings(update: (current: Settings) => Partial<Settings>): Promise<void> {
  const owner = queryClient.getQueryData<AuthUser>(["session"])?.id;
  function checkOwner() {
    if (!owner || owner !== queryClient.getQueryData<AuthUser>(["session"])?.id) {
      throw new Error("登录账号已变更，请重新打开设置");
    }
    return owner;
  }

  const task = saveQueue.then(async () => {
    const key = settingsKey(checkOwner());
    const current = await readSettings();
    checkOwner();
    const settings = { ...current, ...update(current) };
    await request({ method: "PUT", url: "/api/settings/save", data: { settings } });
    checkOwner();
    queryClient.setQueryData(key, settings);
  });
  saveQueue = task.catch(() => undefined);
  return task;
}
