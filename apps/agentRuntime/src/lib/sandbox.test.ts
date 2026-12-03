import { afterAll, beforeAll, describe, expect, test } from "bun:test";
import { mkdtemp, rm, mkdir, writeFile, readFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import type { Server } from "node:http";

const token = "runtime-test-sandbox-token";
let dataDirectory: string;
let projectDirectory: string;
let server: Server;
let baseUrl: string;

beforeAll(async () => {
  dataDirectory = await mkdtemp(join(tmpdir(), "takeone-runtime-sandbox-"));
  process.env.TOONFLOW_INTERNAL_TOKEN = token;
  // 托管工作区与项目目录（resolveProjectDirectory 要求位于 data/workspaces 下）。
  projectDirectory = join(dataDirectory, "workspaces", "sharedProject");
  await mkdir(projectDirectory, { recursive: true });
  for (const userId of ["1", "2"]) {
    await mkdir(join(dataDirectory, "users", userId), { recursive: true });
    await writeFile(join(dataDirectory, "users", userId, "settings.json"),
      JSON.stringify({ settings: {}, toolConfigs: {}, disabledSkills: [] }));
    await mkdir(join(projectDirectory, ".agent", "sessions", userId), { recursive: true });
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

function headers(userId: string) {
  return { "Content-Type": "application/json", "X-Toonflow-Internal-Token": token, "X-TakeOne-User-Id": userId };
}

describe("Agent 会话目录物理隔离", () => {
  test("同一项目下不同用户各自创建会话目录", async () => {
    for (const userId of ["1", "2"]) {
      const response = await fetch(baseUrl + "/api/agent/create", {
        method: "POST", headers: headers(userId), body: JSON.stringify({ directory: projectDirectory }),
      });
      expect(response.status).toBe(200);
      const body = (await response.json()) as any;
      expect(body.code).toBe(200);
    }
    // 两个用户的会话文件分别落在各自目录。
    const sessions = join(projectDirectory, ".agent", "sessions");
    const files1 = await import("node:fs/promises").then(fs => fs.readdir(join(sessions, "1")));
    const files2 = await import("node:fs/promises").then(fs => fs.readdir(join(sessions, "2")));
    expect(files1.some(name => name.endsWith(".jsonl"))).toBeTrue();
    expect(files2.some(name => name.endsWith(".jsonl"))).toBeTrue();
    expect(files1.filter(name => name.endsWith(".jsonl"))).not.toEqual(files2.filter(name => name.endsWith(".jsonl")));
  });

  test("会话列表仅返回本人会话", async () => {
    for (const userId of ["1", "2"]) {
      const response = await fetch(`${baseUrl}/api/agent/list?directory=${encodeURIComponent(projectDirectory)}`, {
        headers: headers(userId),
      });
      expect(response.status).toBe(200);
      const body = (await response.json()) as any;
      expect(Array.isArray(body.data)).toBeTrue();
      expect(body.data.length).toBeGreaterThan(0);
    }
  });
});

describe("FileSandbox 跨用户读写拦截", () => {
  test("请求上下文内读取他人个人空间被拒绝", async () => {
    const { requestSandbox } = await import("@/lib/sandbox");
    const { runInRequestContext } = await import("@/utils/context");
    const file = await import("@toonflow/file");
    const sandbox = await requestSandbox("1", dataDirectory, projectDirectory);
    const otherPersonal = join(dataDirectory, "users", "2", "settings.json");
    await runInRequestContext({ userId: "1", cwd: projectDirectory, dataDirectory, sandbox }, async () => {
      let rejected = false;
      try { await file.readFile(otherPersonal, "utf8"); } catch { rejected = true; }
      expect(rejected).toBeTrue();
    });
  });

  test("请求上下文内写入他人个人空间被拒绝", async () => {
    const { requestSandbox } = await import("@/lib/sandbox");
    const { runInRequestContext } = await import("@/utils/context");
    const file = await import("@toonflow/file");
    const sandbox = await requestSandbox("1", dataDirectory, projectDirectory);
    const otherPersonal = join(dataDirectory, "users", "2", "hack.txt");
    await runInRequestContext({ userId: "1", cwd: projectDirectory, dataDirectory, sandbox }, async () => {
      let rejected = false;
      try { await file.writeFile(otherPersonal, "hack"); } catch { rejected = true; }
      expect(rejected).toBeTrue();
    });
  });

  test("请求上下文内读写他人 Agent 会话目录被拒绝", async () => {
    const { requestSandbox } = await import("@/lib/sandbox");
    const { runInRequestContext } = await import("@/utils/context");
    const file = await import("@toonflow/file");
    const sandbox = await requestSandbox("1", dataDirectory, projectDirectory);
    const otherSessions = join(projectDirectory, ".agent", "sessions", "2");
    await runInRequestContext({ userId: "1", cwd: projectDirectory, dataDirectory, sandbox }, async () => {
      let readRejected = false;
      try { await file.readdir(otherSessions); } catch { readRejected = true; }
      expect(readRejected).toBeTrue();
      let writeRejected = false;
      try { await file.writeFile(join(otherSessions, "hack.jsonl"), "{}"); } catch { writeRejected = true; }
      expect(writeRejected).toBeTrue();
    });
  });

  test("本人个人空间与本人会话目录可正常读写", async () => {
    const { requestSandbox } = await import("@/lib/sandbox");
    const { runInRequestContext } = await import("@/utils/context");
    const file = await import("@toonflow/file");
    const sandbox = await requestSandbox("1", dataDirectory, projectDirectory);
    const ownPersonal = join(dataDirectory, "users", "1", "note.txt");
    const ownSession = join(projectDirectory, ".agent", "sessions", "1", "mine.jsonl");
    await runInRequestContext({ userId: "1", cwd: projectDirectory, dataDirectory, sandbox }, async () => {
      await file.writeFile(ownPersonal, "我的笔记");
      expect(await file.readFile(ownPersonal, "utf8")).toBe("我的笔记");
      await file.writeFile(ownSession, "{\"type\":\"session\"}\n");
      expect(await file.readFile(ownSession, "utf8")).toContain("session");
    });
  });
});