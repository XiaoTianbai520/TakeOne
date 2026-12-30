import assert from "node:assert/strict";
import { execFileSync } from "node:child_process";
import { mkdirSync, mkdtempSync, readFileSync, rmSync, utimesSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join, resolve } from "node:path";
import { test } from "node:test";
import { checkMain, verifyRelease, waitForMain } from "../../scripts/releaseGate.mjs";

const sha = "a".repeat(40);
const other = "b".repeat(40);
const run = {
  id: 7, run_attempt: 2, event: "push", head_branch: "main", head_sha: sha,
  status: "completed", conclusion: "success", html_url: "https://github.com/example/run/7",
};
const job = {
  name: "TakeOne / verify", conclusion: "success",
  steps: [{ name: "Build and inspect production image", conclusion: "success" }],
};

function github({ runs = [run], jobs = [job], head = sha } = {}) {
  return async path => {
    if (path === `actions/workflows/ci.yml/runs?branch=main&event=push&head_sha=${sha}&per_page=1`) return { workflow_runs: runs };
    if (path === "actions/runs/7/attempts/2/jobs") return { jobs };
    assert.equal(path, "git/ref/heads/main");
    return { object: { sha: head } };
  };
}

test("只接受目标提交最近一次成功的 main 检查", async () => {
  assert.equal(await checkMain(sha, github()), run.html_url);
  for (const runs of [[], [{ ...run, head_sha: other }], [{ ...run, event: "pull_request" }],
    [{ ...run, status: "queued" }], [{ ...run, conclusion: "failure" }, run]]) {
    await assert.rejects(checkMain(sha, github({ runs })), /缺少成功/);
  }
});

test("检查缺失、跳过镜像预检或 GitHub 不可达时拒绝发布", async () => {
  await assert.rejects(checkMain(sha, github({ jobs: [] })), /镜像检查/);
  const steps = [{ ...job.steps[0], conclusion: "skipped" }];
  await assert.rejects(checkMain(sha, github({ jobs: [{ ...job, steps }] })), /镜像检查/);
  await assert.rejects(checkMain(sha, async () => { throw new Error("offline"); }), /offline/);
});

test("GitHub Actions 仍在排队或执行时轮询等待成功后再放行", async () => {
  const responses = [
    { ...run, status: "queued", conclusion: null },
    { ...run, status: "in_progress", conclusion: null },
    run,
  ];
  let index = 0;
  const fallback = github();
  const read = async path => path.startsWith("actions/workflows/ci.yml/runs")
    ? { workflow_runs: [responses[Math.min(index++, responses.length - 1)]] }
    : fallback(path);
  const waits = [];
  assert.equal(await waitForMain(sha, read, ms => waits.push(ms)), run.html_url);
  assert.equal(index, 4);
  assert.deepEqual(waits, [15000, 15000]);
});

test("GitHub Actions 等待超时则拒绝发布", async () => {
  const pending = { ...run, status: "in_progress", conclusion: null };
  const read = async path => path.startsWith("actions/workflows/ci.yml/runs")
    ? { workflow_runs: [pending] }
    : assert.fail(`不应在完成前查询 ${path}`);
  let clock = 0;
  const waits = [];
  await assert.rejects(waitForMain(sha, read, ms => {
    waits.push(ms);
    clock += ms;
  }, { timeoutMs: 30000, pollMs: 15000, now: () => clock }), /等待 GitHub Actions 完成超时（status=in_progress）/);
  assert.deepEqual(waits, [15000, 15000]);
});

test("Jenkins 只归档本次构建的脱敏浏览器报告及 Surefire 结果", t => {
  const pipeline = readFileSync(new URL("../../Jenkinsfile", import.meta.url), "utf8");
  assert.match(pipeline, /bash deploy\/ci\/reports.sh \$\{currentBuild.startTimeInMillis\}/);
  assert.match(pipeline, /archiveArtifacts\(artifacts: reports, followSymlinks: false/);
  const cwd = mkdtempSync(join(tmpdir(), "takeone-reports-"));
  t.after(() => rmSync(cwd, { recursive: true, force: true }));
  const bash = process.platform === "win32"
    ? resolve(execFileSync("git", ["--exec-path"], { encoding: "utf8" }).trim(), "../../../bin/bash.exe")
    : "bash";
  const collect = () => execFileSync(bash, [resolve("deploy/ci/reports.sh"), "1700000000000"],
    { cwd, encoding: "utf8" }).trim();
  assert.equal(collect(), "");
  const browser = "output/playwright/";
  const java = "apps/server/target/surefire-reports/";
  for (const dir of [browser, java]) mkdirSync(join(cwd, dir), { recursive: true });
  const current = ["playwright.log", "progress.jsonl", "summary.json", "failures.json", "trace-2.json"]
    .map(file => browser + file).concat(java + "TEST-Example.xml", java + "Example.txt");
  for (const file of [...current, browser + "trace-PRIVATE.json", browser + "image.png", java + "a,b.xml"]) {
    writeFileSync(join(cwd, file), "");
  }
  for (const file of [browser + "trace-1.json", java + "Previous.txt"]) {
    writeFileSync(join(cwd, file), "");
    utimesSync(join(cwd, file), 1000, 1000);
  }
  assert.deepEqual(collect().split(",").sort(), current.sort());
});

test("verify:all 在构建后依次运行 UI 冒烟、创作矩阵、集成与端到端测试，任一步失败即停止", () => {
  const { scripts } = JSON.parse(readFileSync(new URL("../../package.json", import.meta.url), "utf8"));
  assert.deepEqual(scripts["verify:all"].split(/\s*&&\s*/), [
    "bun run verify",
    "bun run test:ui-smoke",
    "bun run test:creation:matrix",
    "bun run test:integration",
    "bun run test:e2e:built",
  ]);
  assert.equal(scripts["test:ui-smoke"], "bun scripts/uiSmoke.mjs");
});

test("完整验证期间 main 前移则旧结果失效", async () => {
  const commands = [];
  const check = () => checkMain(sha, github({ head: commands.length ? other : sha }));
  await assert.rejects(verifyRelease(sha, () => {}, check, (cmd, args) => commands.push([cmd, ...args])), /main 已变更/);
  assert.deepEqual(commands, [["bun", "install", "--frozen-lockfile"], ["bun", "run", "verify:all"]]);
});

test("工作区不干净或完整测试失败时终止", async () => {
  await assert.rejects(verifyRelease(sha, () => { throw new Error("dirty"); }, assert.fail, assert.fail), /dirty/);
  await assert.rejects(verifyRelease(sha, () => {}, () => checkMain(sha, github()), (_, args) => {
    if (args.includes("verify:all")) throw new Error("tests failed");
  }), /tests failed/);
});

test("依赖下载校验失败时重新执行冻结安装，成功后才进入完整验证", async () => {
  let installs = 0;
  const commands = [];
  const waits = [];
  await verifyRelease(sha, () => {}, () => checkMain(sha, github()), (cmd, args) => {
    commands.push([cmd, ...args]);
    if (args.includes("--frozen-lockfile")) {
      installs += 1;
      if (installs === 1) throw new Error("IntegrityCheckFailed");
    }
  }, ms => waits.push(ms));
  assert.equal(installs, 2);
  assert.deepEqual(commands, [
    ["bun", "install", "--frozen-lockfile"],
    ["bun", "install", "--frozen-lockfile"],
    ["bun", "run", "verify:all"],
  ]);
  assert.deepEqual(waits, [15000]);
});

test("依赖安装连续失败三次后终止，不进入完整验证", async () => {
  let installs = 0;
  let verified = false;
  await assert.rejects(verifyRelease(sha, () => {}, () => checkMain(sha, github()), (_, args) => {
    if (args.includes("--frozen-lockfile")) {
      installs += 1;
      throw new Error("IntegrityCheckFailed");
    }
    verified = true;
  }, () => {}), /IntegrityCheckFailed/);
  assert.equal(installs, 3);
  assert.equal(verified, false);
});
