import { afterAll, beforeAll, describe, expect, test } from "bun:test";
import { mkdtemp, rm, mkdir, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import type { Server } from "node:http";

const token = "runtime-test-internal-token";
let dataDirectory: string;
let app: Awaited<ReturnType<typeof import("@/app").createApp>>;
let server: Server;
let baseUrl: string;

beforeAll(async () => {
  dataDirectory = await mkdtemp(join(tmpdir(), "takeone-runtime-auth-"));
  process.env.TOONFLOW_INTERNAL_TOKEN = token;
  const { createApp } = await import("@/app");
  app = await createApp({ dataDirectory });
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

async function request(path: string, headers: Record<string, string>) {
  const response = await fetch(baseUrl + path, { headers });
  return { status: response.status, body: (await response.json().catch(() => null)) as any };
}

describe("internalAuthentication", () => {
  test("缺失内部令牌返回 403", async () => {
    const result = await request("/api/ai/media/models", { "X-TakeOne-User-Id": "1" });
    expect(result.status).toBe(403);
    expect(result.body.code).toBe(403);
  });

  test("错误内部令牌返回 403", async () => {
    const result = await request("/api/ai/media/models", {
      "X-Toonflow-Internal-Token": "wrong-token", "X-TakeOne-User-Id": "1",
    });
    expect(result.status).toBe(403);
  });

  test("未配置令牌时一律 403", async () => {
    const saved = process.env.TOONFLOW_INTERNAL_TOKEN;
    delete process.env.TOONFLOW_INTERNAL_TOKEN;
    try {
      const result = await request("/api/ai/media/models", {
        "X-Toonflow-Internal-Token": token, "X-TakeOne-User-Id": "1",
      });
      expect(result.status).toBe(403);
    } finally {
      process.env.TOONFLOW_INTERNAL_TOKEN = saved;
    }
  });
});

describe("trustedUserContext", () => {
  test("缺失用户头返回 401", async () => {
    const result = await request("/api/ai/media/models", { "X-Toonflow-Internal-Token": token });
    expect(result.status).toBe(401);
    expect(result.body.data.code).toBe("UNAUTHENTICATED");
  });

  test("非法用户头返回 401", async () => {
    // " 1" / "1 " 会被 HTTP 头规范去除首尾空白，属于传输层行为，不在此断言。
    for (const userId of ["0", "-1", "abc", "1.5", "01", "1e2", "+1"]) {
      const result = await request("/api/ai/media/models", {
        "X-Toonflow-Internal-Token": token, "X-TakeOne-User-Id": userId,
      });
      expect(result.status).toBe(401);
    }
  });

  test("合法令牌与用户头放行", async () => {
    const result = await request("/api/ai/media/models", {
      "X-Toonflow-Internal-Token": token, "X-TakeOne-User-Id": "1",
    });
    expect(result.status).toBe(200);
    expect(result.body.code).toBe(200);
  });
});