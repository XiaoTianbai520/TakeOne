import { beforeEach, expect, it, vi } from "vitest";
import { accountStorage } from "@/lib/accountStorage";
import { ownerStorageKey } from "@/stores/auth";

beforeEach(() => {
  const data = new Map<string, string>();
  vi.stubGlobal("localStorage", {
    getItem: (key: string) => data.get(key) ?? null,
    setItem: (key: string, value: string) => data.set(key, value),
  });
});

it("两个账号使用同一个缓存键时各自保留自己的内容", () => {
  localStorage.setItem(ownerStorageKey, "alice");
  accountStorage.setItem("projects", "A");
  localStorage.setItem(ownerStorageKey, "bob");
  expect(accountStorage.getItem("projects")).toBeNull();
  accountStorage.setItem("projects", "B");
  localStorage.setItem(ownerStorageKey, "alice");
  expect(accountStorage.getItem("projects")).toBe("A");
});

it("未登录时忽略旧缓存且不保存匿名写入", () => {
  localStorage.setItem("projects", "旧缓存");
  accountStorage.setItem("projects", "匿名内容");
  expect(accountStorage.getItem("projects")).toBeNull();
  expect(localStorage.getItem("projects")).toBe("旧缓存");
});
