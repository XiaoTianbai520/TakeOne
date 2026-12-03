import { afterAll, beforeAll, describe, expect, test } from "bun:test";
import { mkdtemp, rm, mkdir, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import type { Server } from "node:http";

const token = "runtime-test-balance-token";
let dataDirectory: string;
let server: Server;
let baseUrl: string;

// 带 getBalance 钩子的最小媒体供应商：余额查询不触网。
const providerSource = `export default {
  id: "demo",
  label: "演示供应商",
  models: [{ id: "m1", label: "M1", type: "image" }],
  rules: [{ field: "apiKey", value: "" }],
  getBalance() { return { balance: 42, unit: "CNY" }; },
};`;

beforeAll(async () => {
  dataDirectory = await mkdtemp(join(tmpdir(), "takeone-runtime-balance-"));
  process.env.TOONFLOW_INTERNAL_TOKEN = token;
  for (const userId of ["1", "2"]) {
    const directory = join(dataDirectory, "users", userId);
    await mkdir(join(directory, "providers"), { recursive: true });
    await writeFile(join(directory, "settings.json"), JSON.stringify({
      settings: { mediaProviderConfigs: { demo: { apiKey: "key-" + userId } } }, toolConfigs: {}, disabledSkills: [],
    }));
    await writeFile(join(directory, "providers", "demo.ts"), providerSource);
  }
  const { createApp } = await import("@/app");
  const app = await createApp({ dataDirectory });
  server = app.listen(0, "127.0.0.1");
  await new Promise<void>(resolve => server.once("listening", resolve));
  const address = server.address();
  baseUrl = `http://127.0.0.1:${typeof address === "object" && address ? address.port : 0}`;
});

afterAll(async () => {
  server?.close();
  await rm(dataDirectory, { recursive: true, force: true });
  delete process.env.TOONFLOW_INTERNAL_TOKEN;
});

async function balance(userId: string) {
  const response = await fetch(baseUrl + "/api/ai/media/balance", {
    method: "POST",
    headers: { "Content-Type": "application/json", "X-Toonflow-Internal-Token": token, "X-TakeOne-User-Id": userId },
    body: JSON.stringify({ providerId: "demo" }),
  });
  return { status: response.status, body: (await response.json()) as any };
}

async function subscribe(userId: string, accountId: string) {
  const response = await fetch(`${baseUrl}/api/ai/media/balanceEvents?accountIds=${accountId}`, {
    headers: { "X-Toonflow-Internal-Token": token, "X-TakeOne-User-Id": userId },
  });
  // SSE 成功时保持连接；这里只关心状态码，立即取消读取避免挂起。
  if (response.status === 200) await response.body?.cancel();
  return response.status;
}

describe("第三方余额临时 accountId 跨用户隔离", () => {
  test("本人订阅成功，跨用户订阅返回 404", async () => {
    const first = await balance("1");
    expect(first.status).toBe(200);
    const accountId = first.body.data.accountId as string;
    expect(accountId).toMatch(/^[a-f0-9]{64}$/);
    expect(first.body.data.balance.balance).toBe(42);
    // 创建者本人订阅放行。
    expect(await subscribe("1", accountId)).toBe(200);
    // 另一用户即使拿到同一 accountId 也按失效处理。
    expect(await subscribe("2", accountId)).toBe(404);
  });

  test("不同用户派生的 accountId 互不相同", async () => {
    const a = await balance("1");
    const b = await balance("2");
    expect(a.body.data.accountId).not.toBe(b.body.data.accountId);
    expect(await subscribe("2", b.body.data.accountId)).toBe(200);
    expect(await subscribe("1", b.body.data.accountId)).toBe(404);
  });

  test("未知 accountId 订阅返回 404", async () => {
    expect(await subscribe("1", "f".repeat(64))).toBe(404);
  });
});