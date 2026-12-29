import { appendFileSync, mkdirSync, readdirSync, rmSync, writeFileSync } from "node:fs";
import { basename, join } from "node:path";
import { readApiEvents } from "./apiTrace.ts";
import type { FullConfig, FullResult, Reporter, Suite, TestCase, TestError, TestResult, TestStep } from "@playwright/test/reporter";

function position(location: TestCase["location"] | undefined) {
  if (!location) return;
  return { file: basename(location.file), line: location.line, column: location.column };
}

// 用例标题来自仓库。步骤标题、错误正文、附件等含运行时实参，禁止直接序列化。
function describe(test: TestCase, result: TestResult) {
  return { ...position(test.location), title: test.title, retry: result.retry };
}

function stepsOf(steps: TestStep[]) {
  const events: object[] = [];
  function visit(step: TestStep) {
    events.push({ category: step.category, ...position(step.location), start: step.startTime,
      durationMs: step.duration, failed: Boolean(step.error) });
    step.steps.forEach(visit);
  }
  steps.forEach(visit);
  return events;
}

export default class BrowserProgress implements Reporter {
  private readonly directory: string;
  private readonly failures: object[] = [];
  private total = 0;
  private completed = 0;
  private skipped = 0;
  private errors = 0;

  constructor(options: { outputDir: string }) {
    this.directory = options.outputDir;
    mkdirSync(this.directory, { recursive: true });
    for (const file of readdirSync(this.directory)) {
      if (/^trace-\d+\.json$/.test(file)) rmSync(join(this.directory, file));
    }
    writeFileSync(join(this.directory, "progress.jsonl"), "");
    this.write("failures.json", []);
  }

  printsToStdio() { return true; }

  private write(file: string, data: unknown) {
    writeFileSync(join(this.directory, file), JSON.stringify(data, null, 2) + "\n");
  }

  private progress(event: string, data: object) {
    const line = JSON.stringify({ event, at: new Date(), total: this.total, completed: this.completed, ...data });
    appendFileSync(join(this.directory, "progress.jsonl"), line + "\n");
    process.stdout.write((process.env.E2E_REPORT_PREFIX ?? "[e2e] ") + line + "\n");
  }

  onBegin(_: FullConfig, suite: Suite) {
    this.total = suite.allTests().length;
    this.write("summary.json", { status: "running", total: this.total });
    this.progress("begin", {});
  }

  onTestBegin(test: TestCase, result: TestResult) {
    this.progress("start", describe(test, result));
  }

  onTestEnd(test: TestCase, result: TestResult) {
    this.completed++;
    const entry = { ...describe(test, result), status: result.status, durationMs: result.duration };
    if (result.status === "skipped") this.skipped++;
    else if (result.status !== test.expectedStatus) {
      const failure = { ...entry, errorAt: position(result.error?.location), trace: `trace-${this.completed}.json` };
      const requests = result.attachments.filter(item => item.name === "api-status")
        .flatMap(item => readApiEvents(item.body)).slice(-200);
      this.write(failure.trace, { ...entry, start: result.startTime, steps: stepsOf(result.steps),
        requests });
      this.failures.push(failure);
      this.write("failures.json", this.failures);
    }
    this.progress("finish", entry);
  }

  onError(error: TestError) {
    this.errors++;
    this.progress("error", { errorAt: position(error.location) });
    // 文件加载失败时没有用例级 error-context。仅在 BrowserIT 隔离了子进程原始输出时提供本机诊断。
    if (process.env.E2E_REPORT_PREFIX) process.stderr.write((error.stack ?? error.message ?? "Playwright error") + "\n");
  }

  onEnd(result: FullResult) {
    const summary = { status: result.status, total: this.total, completed: this.completed,
      passed: this.completed - this.skipped - this.failures.length, failed: this.failures.length,
      skipped: this.skipped, errors: this.errors, durationMs: result.duration };
    this.write("summary.json", summary);
    this.progress("end", summary);
  }
}
