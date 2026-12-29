import assert from "node:assert/strict";
import { execFile, spawn, spawnSync } from "node:child_process";
import { once } from "node:events";
import { copyFileSync, existsSync, mkdirSync, mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { delimiter, dirname, join } from "node:path";
import test from "node:test";
import { setTimeout as delay } from "node:timers/promises";
import { fileURLToPath } from "node:url";
import { promisify } from "node:util";

function worktree(t) {
  const cwd = mkdtempSync(join(tmpdir(), "takeone maven "));
  t.after(() => rmSync(cwd, { recursive: true, force: true }));
  mkdirSync(join(cwd, "scripts"));
  copyFileSync(new URL("../../scripts/maven.mjs", import.meta.url), join(cwd, "scripts/maven.mjs"));
  copyFileSync(new URL("../../scripts/maven.ps1", import.meta.url), join(cwd, "scripts/maven.ps1"));
  writeFileSync(join(cwd, "maven.cjs"), `
    const fs = require("node:fs");
    if (process.argv.includes("cancelled")) fs.writeFileSync("cancelled-ran", "");
    console.error("maven stderr");
    console.log(JSON.stringify(process.argv.slice(2)));
    process.exitCode = Number(process.env.EXIT_CODE);
    if (process.argv.includes("hold")) {
      const started = Date.now();
      const timer = setInterval(() => {
        if (fs.existsSync("release") || Date.now() - started > 10000) clearInterval(timer);
      }, 25);
    }
  `);
  if (process.platform === "win32") {
    writeFileSync(join(cwd, "mvn.cmd"),
      "@echo off\r\nset MAVEN_CMD_LINE_ARGS=%*\r\nnode maven.cjs %MAVEN_CMD_LINE_ARGS%\r\n");
  } else {
    writeFileSync(join(cwd, "mvn"), '#!/bin/sh\nexec node maven.cjs "$@"\n', { mode: 0o755 });
  }

  return (args, exitCode = 0, opsTimeout) => {
    const argv = ["scripts/maven.mjs", ...args];
    const env = { ...process.env, PATH: cwd + delimiter + process.env.PATH, EXIT_CODE: String(exitCode) };
    if (opsTimeout) {
      return spawnSync(process.execPath, argv, {
        cwd, windowsHide: true, timeout: opsTimeout, encoding: "utf8",
        env: { ...env, TAKEONE_OPS_MAVEN: "1" },
      });
    }
    const child = spawn(process.execPath, argv, { cwd, windowsHide: true, timeout: 15000, env });
    const run = {
      stdout: "", stderr: "", done: once(child, "close").then(([code]) => code),
      async cancel() {
        child.kill("SIGTERM");
        await once(child, "exit");
      },
      release: () => writeFileSync(join(cwd, "release"), ""),
      cancelledRan: () => existsSync(join(cwd, "cancelled-ran")),
      async waitForOutput() {
        for (let i = 0; i < 200; i++) {
          if (run.stdout || run.stderr.includes("waiting")) return;
          if (child.exitCode !== null) break;
          await delay(25);
        }
        assert.fail("No progress from Maven: " + run.stderr);
      },
    };
    child.stdout.setEncoding("utf8").on("data", data => { run.stdout += data; });
    child.stderr.setEncoding("utf8").on("data", data => { run.stderr += data; });
    return run;
  };
}

test("Maven receives literal arguments and returns its output and exit code", async t => {
  const mvn = worktree(t);
  const args = ["-B", "-f", "apps/server/pom.xml", "test", "-De2e.grep=图片|视频 & 用户",
    '-Dname="中 文" & echo injection', "-Denv=%PATH%!USER! $(echo hi)", "C:\\folder name\\", ""];
  const run = mvn(args, 37);
  assert.equal(await run.done, 37, run.stderr);
  assert.deepEqual(JSON.parse(run.stdout), args);
  assert.match(run.stderr, /maven stderr/);
});

test("Maven waits within the same worktree, releasing the lock on failure", async t => {
  const mvn = worktree(t);
  const first = mvn(["hold"], 17);
  await first.waitForOutput();
  assert.match(first.stdout, /hold/);
  const queued = mvn(["clean", "package"]);
  try {
    await queued.waitForOutput();
    assert.equal(queued.stdout, "");
    assert.match(queued.stderr, /waiting/);
    const independent = worktree(t)(["test"]);
    assert.equal(await independent.done, 0, independent.stderr);
    assert.equal(queued.stdout, "");
  } finally {
    first.release();
    await Promise.all([first.done, queued.done]);
  }
  assert.equal(await first.done, 17);
  assert.equal(await queued.done, 0, queued.stderr);
  assert.deepEqual(JSON.parse(queued.stdout), ["clean", "package"]);
});

test("cancelled waiters never start and an interrupted wrapper leaves no stale lock", async t => {
  const mvn = worktree(t);
  const active = mvn(["hold"]);
  await active.waitForOutput();
  const waiter = mvn(["cancelled"]);
  await waiter.waitForOutput();
  assert.match(waiter.stderr, /waiting/);
  await waiter.cancel();
  await active.cancel();
  // A surviving Maven process must finish before its inherited lock can be released.
  active.release();
  const next = mvn(["test"]);
  assert.equal(await next.done, 0, next.stderr);
  await Promise.all([active.done, waiter.done]);
  assert.equal(active.cancelledRan(), false);
  assert.equal(waiter.stdout, "");
  assert.deepEqual(JSON.parse(next.stdout), ["test"]);
});

test("an ops timeout stops only its own Windows Maven tree and releases the lock", {
  skip: process.platform !== "win32",
}, async t => {
  const mvn = worktree(t);
  const other = worktree(t);
  const active = other(["hold"], 17);
  await active.waitForOutput();
  try {
    const timed = mvn(["hold"], 0, 2000);
    assert.match(timed.stdout, /hold/, timed.stderr);
    assert.equal(timed.error?.code, "ETIMEDOUT");
    const next = mvn(["clean"], 37, 3000);
    assert.equal(next.status, 37, next.stderr);
    const queued = other(["cancelled"], 0, 1500);
    assert.equal(queued.error?.code, "ETIMEDOUT");
    assert.match(queued.stderr, /waiting/);
    assert.equal(queued.stdout, "");
  } finally {
    active.release();
    assert.equal(await active.done, 17);
  }
  assert.equal(await other(["test"]).done, 0);
  assert.equal(active.cancelledRan(), false);
});

function opsFixture(t) {
  const cwd = mkdtempSync(join(tmpdir(), "takeone ops "));
  t.after(() => rmSync(cwd, { recursive: true, force: true }));
  const script = fileURLToPath(new URL("../../scripts/ops/run.mjs", import.meta.url));
  writeFileSync(join(cwd, ".env.local"), ["STORAGE_ENDPOINT", "STORAGE_BUCKET", "STORAGE_ACCESS_KEY",
    "STORAGE_SECRET_KEY", "DB_URL", "DB_USERNAME", "DB_PASSWORD"].map(key => "TOONFLOW_" + key + "=fixture").join("\n"));
  writeFileSync(join(cwd, "commands.cjs"), `
    const fs = require("node:fs");
    const assert = require("node:assert/strict");
    require("node:child_process").spawnSync = (command, args, options) => {
      if (command === process.execPath && args[0] === "scripts/maven.mjs") {
        const file = args.find(a => a.startsWith("-Dmdep.outputFile=")).slice("-Dmdep.outputFile=".length);
        console.log(file);
        if (process.env.OPS_SCENARIO === "timeout") {
          assert.equal(options.timeout, 300000);
          if (process.platform === "win32") assert.equal(options.env.TAKEONE_OPS_MAVEN, "1");
          return { status: null, error: { code: "ETIMEDOUT" } };
        }
        fs.writeFileSync(file, "path with spaces.jar");
      } else {
        assert.equal(command, "java");
        const file = args[0].slice(1);
        assert.equal(fs.readFileSync(file, "utf8"), '-cp "path with spaces.jar"');
        console.log(file);
      }
      return { status: 0 };
    };
    require("node:module").syncBuiltinESMExports();
  `);
  return (scenario = "success") => promisify(execFile)(process.execPath, ["--require", "./commands.cjs", script, "data"],
    { cwd, windowsHide: true, env: { ...process.env, OPS_SCENARIO: scenario } });
}

test("parallel ops commands isolate and clean the Maven classpath and Java argument file", async t => {
  const ops = opsFixture(t);
  const results = await Promise.all([ops(), ops()]);
  const paths = results.map(result => result.stdout.trim().split(/\r?\n/));
  for (const [classpath, args] of paths) {
    const directory = dirname(classpath);
    assert.equal(dirname(directory), tmpdir());
    assert.equal(dirname(args), directory);
    assert.equal(existsSync(directory), false);
  }
  assert.notEqual(dirname(paths[0][0]), dirname(paths[1][0]));
});

test("ops reports the five-minute Maven timeout including lock waits and removes temporary files", async t => {
  const ops = opsFixture(t);
  await assert.rejects(ops("timeout"), error => {
    assert.match(error.stderr, /mvn timed out.*300.*lock/);
    assert.equal(existsSync(dirname(error.stdout.trim())), false);
    return true;
  });
});
