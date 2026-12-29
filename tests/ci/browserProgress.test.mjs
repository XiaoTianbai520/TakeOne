import assert from "node:assert/strict";
import { EventEmitter } from "node:events";
import { createServer } from "node:http";
import { mkdtempSync, readFileSync, readdirSync, rmSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import test from "node:test";

const taskUrl = "http://127.0.0.1/api/ai/media/tasks/by-key?projectId=9&idempotencyKey=target";
const missing = { code: 404, data: null, message: "媒体生成任务不存在" };
const running = { code: 200, data: { mediaType: "audio", status: "running" } };

function response(body, status = 200, url = taskUrl) {
  return { url: () => url, status: () => status, json: async () => body };
}

function pageWith(...responses) {
  return { async waitForResponse(matches) {
    for (const item of responses) if (await matches(item)) return item;
    throw new Error("未等到任务");
  } };
}

test("入队前仅同项目、同幂等键的任务不存在回执可放行，继续等该任务开始", async () => {
  const { waitForTaskStart } = await import("../e2e/mediaTask.ts");
  const page = pageWith(
    response(missing, 404, taskUrl.replace("=9", "=10")),
    response(missing, 404, taskUrl.replace("target", "other")),
    response(missing, 404),
    response(missing, 404),
    response(running, 200, taskUrl.replace("target", "other")),
    response(running),
  );
  let released = 0;
  const hit = await waitForTaskStart(page, {
    projectId: 9, idempotencyKey: Promise.resolve("target"), mediaType: "audio",
    beforeSubmission: () => released++,
  });
  assert.equal(hit.url(), taskUrl);
  assert.equal(released, 1);
});

test("生成任务提交供应商期间也属于活动任务", async () => {
  const { waitForTaskStart } = await import("../e2e/mediaTask.ts");
  const submitting = response({ code: 200, data: { mediaType: "audio", status: "submitting" } });
  assert.equal(await waitForTaskStart(pageWith(submitting), {
    projectId: 9, idempotencyKey: "target", mediaType: "audio",
  }), submitting);
});

test("匹配任务的异常 404、空成功体、错误码和终态立即失败，不得靠下一次响应掩盖", async () => {
  const { waitForTaskStart } = await import("../e2e/mediaTask.ts");
  const options = { projectId: 9, idempotencyKey: "target", mediaType: "audio" };
  for (const invalid of [
    response({ ...missing, message: "项目不存在" }, 404),
    response({ code: 200, data: null }),
    response({ ...running, code: 403 }),
    response(running, 503),
    response({ code: 200, data: { mediaType: "audio", status: "failed" } }),
  ]) {
    await assert.rejects(waitForTaskStart(pageWith(invalid, response(running)), {
      ...options, beforeSubmission() { assert.fail("异常响应不可放行"); },
    }), /任务查询/);
  }
  await assert.rejects(waitForTaskStart(pageWith(response(missing, 404), response(running)), options), /404/);
});

test("主动查询只按项目与幂等键等待已提交任务，返回首次完成的产物，404 或 200 空值立即失败", async () => {
  const { waitForCompletedTask } = await import("../e2e/mediaTask.ts");
  const identity = { projectId: 9, idempotencyKey: "target" };
  const done = { ...running.data, status: "completed", resultFiles: ["voice"], resultAssets: [{ assetId: "a" }] };
  function requests(...responses) {
    return { async get(route, { params }) {
      assert.equal(route, "/api/ai/media/tasks/by-key");
      assert.deepEqual(params, identity);
      return responses.shift() ?? response({ code: 200, data: done });
    } };
  }
  assert.deepEqual(await waitForCompletedTask(requests(response(running)), identity), done);
  for (const invalid of [{ resultFiles: [] }, { resultAssets: [] }, { resultFiles: ["a", "b"] },
    { resultAssets: [{ assetId: "a" }, { assetId: "b" }] }]) {
    const malformed = response({ code: 200, data: { ...done, ...invalid } });
    await assert.rejects(waitForCompletedTask(requests(malformed), identity), /生成任务查询未返回完成的产物/);
  }
  await assert.rejects(waitForCompletedTask(requests(response(missing, 404)), identity), /404/);
  await assert.rejects(waitForCompletedTask(requests(response({ code: 200, data: null })), identity), /任务查询/);
});

test("用例执行中可读进度，失败清单与汇总含定位、耗时，禁写原始异常与步骤参数", async t => {
  const { default: Reporter } = await import("../e2e/browserProgress.ts");
  const outputDir = mkdtempSync(join(tmpdir(), "e2e-report-"));
  t.after(() => rmSync(outputDir, { recursive: true, force: true }));
  const read = file => readFileSync(join(outputDir, file), "utf8");
  const progress = () => read("progress.jsonl").trim().split("\n").map(line => JSON.parse(line));
  const reporter = new Reporter({ outputDir });
  const location = { file: join("PRIVATE", "sample.spec.ts"), line: 17, column: 5 };
  const item = { location, title: "助手等待回执", id: "sample", expectedStatus: "passed" };
  const result = { startTime: new Date(), duration: 120, status: "failed", retry: 0,
    attachments: [], error: { message: "PRIVATE", location }, steps: [] };
  reporter.onBegin({}, { allTests: () => [item] });
  reporter.onTestBegin(item, result);
  assert.equal(progress().at(-1).event, "start");
  assert.equal(progress().at(-1).total, 1);
  result.steps.push({ category: "pw:api", title: "page.fill PRIVATE", startTime: new Date(),
    location, duration: 42, steps: [], error: result.error });
  const event = { start: 100, method: "GET", route: "ai/media/tasks/by-key", status: 404, code: 404 };
  result.attachments.push({ name: "api-status", body: Buffer.from(JSON.stringify([
    { ...event, url: "PRIVATE", cookie: "PRIVATE", body: "PRIVATE", errorCode: "PRIVATE" },
    { ...event, route: "PRIVATE", method: "PRIVATE", status: "PRIVATE" },
  ])) }, { name: "api-status", body: Buffer.from("PRIVATE") });
  reporter.onTestEnd(item, result);
  assert.equal(progress().at(-1).status, "failed");
  const [failure] = JSON.parse(read("failures.json"));
  assert.equal(failure.file, "sample.spec.ts");
  assert.equal(failure.line, 17);
  assert.equal(failure.durationMs, 120);
  assert.equal(JSON.parse(read(failure.trace)).steps[0].durationMs, 42);
  assert.deepEqual(JSON.parse(read(failure.trace)).requests, [event]);
  reporter.onEnd({ status: "failed", duration: 144 });
  const summary = JSON.parse(read("summary.json"));
  assert.equal(summary.status, "failed");
  assert.equal(summary.failed, 1);
  assert.equal(summary.durationMs, 144);
  for (const file of readdirSync(outputDir)) assert.doesNotMatch(read(file), /PRIVATE/);
});

test("TypeScript 加载异常只在 BrowserIT 捕获的原始流保留详情，共享日志只含位置", async t => {
  const { default: Reporter } = await import("../e2e/browserProgress.ts");
  const outputDir = mkdtempSync(join(tmpdir(), "e2e-error-"));
  t.after(() => rmSync(outputDir, { recursive: true, force: true }));
  const previous = process.env.E2E_REPORT_PREFIX;
  process.env.E2E_REPORT_PREFIX = "isolated-run ";
  t.after(() => {
    if (previous === undefined) delete process.env.E2E_REPORT_PREFIX;
    else process.env.E2E_REPORT_PREFIX = previous;
  });
  const stderr = t.mock.method(process.stderr, "write", () => true);
  const stdout = t.mock.method(process.stdout, "write", () => true);
  const reporter = new Reporter({ outputDir });
  reporter.onError({ message: "SyntaxError PRIVATE", location: { file: "bad.spec.ts", line: 2, column: 4 } });
  assert.match(stderr.mock.calls[0].arguments[0], /SyntaxError PRIVATE/);
  assert.doesNotMatch(stdout.mock.calls[0].arguments[0], /PRIVATE/);
  const line = readFileSync(join(outputDir, "progress.jsonl"), "utf8");
  assert.equal(JSON.parse(line).errorAt.file, "bad.spec.ts");
  assert.doesNotMatch(line, /PRIVATE/);
});

test("保留 API 请求状态、响应错误码和失败事件，丢弃 URL、凭据、正文与任意错误字段", async () => {
  const { networkTrace } = await import("../e2e/browserTest.ts");
  const context = new EventEmitter();
  const browser = new EventEmitter();
  const trace = networkTrace(browser);
  browser.emit("context", context);
  const request = {
    url: () => "http://PRIVATE/api/ai/media/tasks/by-key?idempotencyKey=PRIVATE",
    method: () => "GET", headers: () => ({ cookie: "PRIVATE" }), postData: () => "PRIVATE",
  };
  const failed = { ...request, method: () => "PRIVATE", url: () => "http://PRIVATE/api/workspaces/PRIVATE" };
  context.emit("request", request);
  context.emit("response", {
    request: () => request, status: () => 409, headers: () => ({ "content-type": "application/json" }),
    json: async () => ({ code: 409, message: "PRIVATE", data: { code: "FILE_VERSION_CONFLICT", key: "PRIVATE" } }),
  });
  context.emit("request", failed);
  context.emit("requestfailed", failed);
  const events = await trace.finish();
  assert.equal(events[0].status, 409);
  assert.equal(events[0].code, 409);
  assert.equal(events[0].errorCode, "FILE_VERSION_CONFLICT");
  assert.equal(events[1].status, "failed");
  assert.doesNotMatch(JSON.stringify(events), /PRIVATE|http|idempotencyKey|cookie/);
});

test("主动 API 请求和任务轮询同样保留失败状态，原始请求与响应不入轨迹", async t => {
  const { request } = await import("@playwright/test");
  const { networkTrace } = await import("../e2e/browserTest.ts");
  const { waitForCompletedTask } = await import("../e2e/mediaTask.ts");
  const server = createServer((req, res) => {
    res.writeHead(404, { "content-type": "application/json" });
    res.end(JSON.stringify({ ...missing, message: "PRIVATE" }));
  });
  await new Promise(resolve => server.listen(0, "127.0.0.1", resolve));
  t.after(() => server.close());
  const api = await request.newContext({ baseURL: "http://127.0.0.1:" + server.address().port });
  t.after(() => api.dispose());
  const browser = new EventEmitter();
  const trace = networkTrace(browser);
  browser.emit("context", Object.assign(new EventEmitter(), { request: api }));
  const result = await api.post("/api/ai/media/tasks", { data: { prompt: "PRIVATE" } });
  assert.equal((await result.json()).message, "PRIVATE");
  await assert.rejects(waitForCompletedTask(api, { projectId: 9, idempotencyKey: "PRIVATE" }), /404/);
  const events = await trace.finish();
  assert.deepEqual(events.map(e => [e.method, e.route, e.status, e.code]), [
    ["POST", "ai/media/tasks", 404, 404], ["GET", "ai/media/tasks/by-key", 404, 404],
  ]);
  assert.doesNotMatch(JSON.stringify(events), /PRIVATE|http|idempotencyKey/);
});

test("全部浏览器用例通过共享 fixture 采集失败请求", () => {
  const root = new URL("../e2e/", import.meta.url);
  for (const file of readdirSync(root, { recursive: true }).filter(file => file.endsWith(".spec.ts"))) {
    const code = readFileSync(new URL(file, root), "utf8");
    assert.doesNotMatch(code, /from\s+["']@playwright\/test["']/, file);
    assert.match(code, /from\s+["'][.]+\/browserTest["']/, file);
  }
});
