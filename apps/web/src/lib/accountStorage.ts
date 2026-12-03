import type { StorageLike } from "pinia-plugin-persistedstate";
import { ownerStorageKey } from "@/stores/auth";

// 跨账号隔离：除了缓存的归属标记，只放行当前账号写入的键；其余键既不读也不保留。
export const accountStorage: StorageLike = {
  getItem(key) {
    const owner = localStorage.getItem(ownerStorageKey);
    return owner ? localStorage.getItem(`${owner}:${key}`) : null;
  },
  setItem(key, value) {
    const owner = localStorage.getItem(ownerStorageKey);
    if (owner) localStorage.setItem(`${owner}:${key}`, value);
  },
};