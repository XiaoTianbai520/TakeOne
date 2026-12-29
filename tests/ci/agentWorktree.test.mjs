import assert from "node:assert/strict";
import { execFileSync, spawn, spawnSync } from "node:child_process";
import { once } from "node:events";
import { existsSync, mkdirSync, mkdtempSync, readFileSync, realpathSync, rmSync, symlinkSync, utimesSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import test from "node:test";
import { fileURLToPath } from "node:url";
import { jsonCli } from "./jsonCli.mjs";

const script = fileURLToPath(new URL("../../scripts/agentWorktree.mjs", import.meta.url));
// A test launched inside a Git hook must never inherit its index or checkout.
const env = Object.fromEntries(Object.entries(process.env).filter(([key]) => !/^GIT_/i.test(key)));
env.GIT_CONFIG_GLOBAL = process.platform === "win32" ? "NUL" : "/dev/null";
const git = (cwd, ...args) => execFileSync("git", args, { cwd, env, encoding: "utf8", windowsHide: true }).trim();

function fixture(t) {
  const temp = realpathSync.native(tmpdir());
  const root = mkdtempSync(join(temp, "takeone trees "));
  t.after(() => {
    assert.equal(dirname(realpathSync.native(root)), temp);
    rmSync(root, { recursive: true, maxRetries: 3 });
  });
  const repo = join(root, "repo");
  git(root, "init", "-q", "-b", "main", repo);
  git(repo, "config", "user.email", "trees@example.com");
  git(repo, "config", "user.name", "Tests");
  git(repo, "config", "core.autocrlf", "false");
  writeFileSync(join(repo, ".gitignore"), ".env*\n.tmp/\nnode_modules/\nbuild/\ntarget/\noutput/\n");
  git(repo, "add", ".");
  git(repo, "commit", "-qm", "base");
  return { repo, root, ...jsonCli(script, { cwd: repo, env }) };
}

test("worktree creation pins the agreed baseline, leaving the dirty primary checkout untouched", t => {
  const { repo, ok, fails } = fixture(t);
  writeFileSync(join(repo, ".gitignore"), "user changes");
  fails(/baseline/, "create", "51-api", "--expect", "0".repeat(40));
  const sha = git(repo, "rev-parse", "HEAD");
  const issue = ok("create", "51-api", "--expect", sha);
  assert.equal(issue.tree, join(repo + ".agents", "trees", "51-api"));
  assert.equal(git(issue.tree, "branch", "--show-current"), "agent/51-api");
  assert.equal(git(issue.tree, "rev-parse", "HEAD"), sha);
  assert.equal(ok("status", "51-api").baseline, sha);
  fails(/exists/, "create", "51-api");
  assert.equal(readFileSync(join(repo, ".gitignore"), "utf8"), "user changes");
  assert.equal(git(repo, "branch", "--show-current"), "main");
});

test("planned dependencies require the merged tip on the actual baseline", t => {
  const { repo, ok, fails } = fixture(t);
  const first = ok("create", "api");
  ok("plan", "ui", "--depends", "api");
  fails(/dependency/, "plan", "self", "--depends", "self");
  assert.deepEqual(ok("status").find(item => item.id === "ui").blockedBy, ["api"]);
  fails(/blocked/, "create", "ui");
  git(first.tree, "commit", "-qm", "api done", "--allow-empty");
  const tip = git(first.tree, "rev-parse", "HEAD");
  git(repo, "branch", "old-base");
  fails(/merged/, "merged", "api");
  git(repo, "merge", "--ff-only", "agent/api");
  fails(/merged/, "merged", "api", "--sha", first.baseline);
  assert.equal(ok("merged", "api", "--sha", tip).merge.sha, tip);
  assert.deepEqual(ok("status", "ui").blockedBy, []);
  fails(/dependency/, "create", "ui", "--base", "old-base");
  assert.equal(ok("create", "ui").baseline, tip);
});

async function cleanup(ok, id) {
  assert.equal(ok("cleanup", id).cleanup.state, "running");
  for (let i = 0; i < 120; i++) {
    await new Promise(resolve => setTimeout(resolve, 100));
    const result = ok("status", id).cleanup;
    if (result.state !== "running") return result;
  }
  assert.fail("cleanup did not finish");
}

test("background cleanup rechecks merge, branch and ignored files, leaving unrelated worktrees intact", async t => {
  const { root, repo, ok, fails } = fixture(t);
  const other = join(root, "unmanaged");
  git(repo, "worktree", "add", "-q", "-b", "other", other);
  const { tree } = ok("create", "one");
  fails(/merged/, "cleanup", "one");
  ok("merged", "one");
  git(tree, "switch", "-qc", "different");
  assert.match((await cleanup(ok, "one")).error, /branch/);
  git(tree, "switch", "-q", "agent/one");
  git(tree, "commit", "-qm", "later", "--allow-empty");
  assert.match((await cleanup(ok, "one")).error, /tip/);
  git(repo, "merge", "--ff-only", "agent/one");
  ok("merged", "one");
  writeFileSync(join(tree, ".env.local"), "sensitive");
  assert.match((await cleanup(ok, "one")).error, /unmanaged/);
  assert.equal(readFileSync(join(tree, ".env.local"), "utf8"), "sensitive");
  rmSync(join(tree, ".env.local"));
  writeFileSync(join(tree, "draft"), "note");
  assert.match((await cleanup(ok, "one")).error, /unmanaged/);
  rmSync(join(tree, "draft"));
  assert.equal((await cleanup(ok, "one")).state, "done");
  assert.equal(existsSync(tree), false);
  assert.equal(git(other, "branch", "--show-current"), "other");
  assert.equal(git(repo, "rev-parse", "agent/one"), git(repo, "rev-parse", "main"));
});

test("archives explicit outputs outside the tree and only cleans files matching those snapshots", async t => {
  const { ok, fails } = fixture(t);
  const { tree } = ok("create", "proof");
  const folders = [".tmp", "build", "apps/server/target", "output/playwright"];
  for (const folder of folders) {
    mkdirSync(join(tree, folder), { recursive: true });
    writeFileSync(join(tree, folder, "proof.png"), "image");
  }
  writeFileSync(join(tree, ".tmp", ".env"), "user credentials");
  fails(/unsafe/, "archive", "proof", "--file", ".tmp");
  rmSync(join(tree, ".tmp", ".env"));
  fails(/unsafe/, "archive", "proof", "--file", ".tmp/../../other");
  fails(/unsafe/, "archive", "proof", "--file", ".git");
  const proof = ok("archive", "proof", ...folders.flatMap(folder => ["--file", folder])).archives[0];
  const shot = join(proof.path, ".tmp", "proof.png");
  assert.equal(readFileSync(shot, "utf8"), "image");
  ok("merged", "proof");
  writeFileSync(join(tree, ".tmp", "proof.png"), "new image");
  assert.match((await cleanup(ok, "proof")).error, /unmanaged/);
  const newer = ok("archive", "proof", "--file", ".tmp/proof.png").archives[1];
  assert.equal((await cleanup(ok, "proof")).state, "done");
  assert.equal(readFileSync(shot, "utf8"), "image");
  assert.equal(readFileSync(join(newer.path, ".tmp", "proof.png"), "utf8"), "new image");
});

test("offline workspace installs use a shared cache, private modules and reject later user files", async t => {
  const { repo, ok, fails } = fixture(t);
  mkdirSync(join(repo, "packages", "local"), { recursive: true });
  writeFileSync(join(repo, "packages/local/package.json"), JSON.stringify({ name: "only-local", version: "1.0.0" }));
  writeFileSync(join(repo, "package.json"), JSON.stringify({
    name: "test-install", workspaces: ["packages/*"], dependencies: { "only-local": "workspace:*" },
  }));
  execFileSync("bun", ["install", "--lockfile-only", "--ignore-scripts"], { cwd: repo, env, windowsHide: true });
  git(repo, "add", ".");
  git(repo, "commit", "-qm", "install fixture");
  const { tree } = ok("create", "one");
  const other = ok("create", "two");
  const a = ok("install", "one");
  const b = ok("install", "two");
  assert.equal(a.install.cache, b.install.cache);
  assert.ok(existsSync(join(tree, "node_modules/only-local/package.json")));
  assert.ok(existsSync(join(other.tree, "node_modules/only-local/package.json")));
  writeFileSync(join(tree, "node_modules/notes"), "user");
  assert.equal(existsSync(join(other.tree, "node_modules/notes")), false);
  fails(/unmanaged/, "install", "one");
  ok("merged", "one");
  assert.match((await cleanup(ok, "one")).error, /unmanaged/);
  rmSync(join(tree, "node_modules/notes"));
  const cache = "apps/web/node_modules/.vite/vitest";
  const run = join(tree, cache, "da39a3ee5e6b4b0d3255bfef95601890afd80709");
  mkdirSync(run, { recursive: true });
  writeFileSync(join(run, "results.json"), "{}");
  assert.match((await cleanup(ok, "one")).error, /unmanaged/);
  writeFileSync(join(run, "draft"), "keep");
  fails(/unsafe/, "archive", "one", "--file", cache);
  rmSync(join(run, "draft"));
  ok("archive", "one", "--file", cache);
  assert.equal((await cleanup(ok, "one")).state, "done");
  assert.ok(existsSync(join(other.tree, "node_modules/only-local/package.json")));
});

test("concurrent callers cannot claim one ID twice or lose independent registrations", async t => {
  const { repo, ok } = fixture(t);
  async function create(id) {
    const child = spawn(process.execPath, [script, "create", id], { cwd: repo, env, windowsHide: true, stdio: ["ignore", "ignore", "pipe"] });
    let error = "";
    child.stderr.setEncoding("utf8").on("data", chunk => { error += chunk; });
    const [code, signal] = await once(child, "close");
    return { id, code, signal, error: error.trim() };
  }
  const ids = ["a", "b", "c", "d"];
  const results = await Promise.all(["a", ...ids].map(create));
  const details = JSON.stringify(results, null, 2);
  assert.deepEqual(results.filter(x => x.code === 0).map(x => x.id), ids, details);
  const rejected = results.find(x => x.code !== 0);
  assert.equal(rejected.code, 1, details);
  assert.match(rejected.error, /ticket exists|a\.json\.lock/, details);
  assert.deepEqual(ok("status").map(x => x.id).sort(), ids);
});

test("rejects traversal, dangerous branches and junctions, including links below an output directory", t => {
  const { root, repo, ok, fails } = fixture(t);
  fails(/invalid/, "create", "../other");
  fails(/invalid/, "create", "con");
  fails(/invalid/, "create", "ordinary", "--base", "main;echo");
  const outside = join(root, "outside");
  mkdirSync(outside);
  writeFileSync(join(outside, "note"), "private");
  symlinkSync(outside, repo + ".agents", "junction");
  fails(/unsafe/, "create", "ordinary");
  assert.deepEqual(readFileSync(join(outside, "note"), "utf8"), "private");
  rmSync(repo + ".agents");
  const { tree } = ok("create", "ordinary");
  symlinkSync(outside, join(tree, ".tmp"), "junction");
  fails(/unsafe/, "archive", "ordinary", "--file", ".tmp/note");
});

test("a manually recreated checkout on the same branch never inherits cleanup authorization", async t => {
  const { repo, ok } = fixture(t);
  const { tree, branch } = ok("create", "reused");
  ok("merged", "reused");
  git(repo, "worktree", "remove", tree);
  git(repo, "worktree", "add", "-q", tree, branch);
  assert.equal((await cleanup(ok, "reused")).state, "blocked");
  assert.ok(existsSync(join(tree, ".git")));
});

test("PowerShell forwards the public command and reports errors", { skip: process.platform !== "win32" }, t => {
  const { repo } = fixture(t);
  const ps = (...args) => spawnSync("powershell.exe", [
    "-NoProfile", "-ExecutionPolicy", "Bypass", "-File", script.replace(/mjs$/, "ps1"), ...args,
  ], { cwd: repo, env, windowsHide: true, encoding: "utf8" });
  const created = ps("create", "entry", "--base", "main");
  assert.equal(created.status, 0, created.stderr);
  assert.equal(JSON.parse(created.stdout).branch, "agent/entry");
  assert.equal(ps("create", "../out").status, 1);
});

test("install rejects a pre-existing modules junction before writing dependencies", t => {
  const { root, ok, fails } = fixture(t);
  const { tree } = ok("create", "unsafe");
  const outside = join(root, "outside");
  mkdirSync(outside);
  symlinkSync(outside, join(tree, "node_modules"), "junction");
  fails(/unsafe|unmanaged/, "install", "unsafe");
});

test("cleanup refuses staged edits, hidden edits, or a merge target that has changed", async t => {
  const { repo, ok } = fixture(t);
  const { tree } = ok("create", "protected");
  git(repo, "branch", "landing");
  ok("merged", "protected", "--target", "landing");
  git(tree, "update-index", "--assume-unchanged", ".gitignore");
  writeFileSync(join(tree, ".gitignore"), "private");
  assert.match((await cleanup(ok, "protected")).error, /unsafe index/);
  git(tree, "update-index", "--no-assume-unchanged", ".gitignore");
  git(tree, "add", ".gitignore");
  assert.equal((await cleanup(ok, "protected")).state, "blocked");
  assert.equal(git(tree, "show", ":.gitignore"), "private");
  git(repo, "branch", "-m", "landing", "moved");
  assert.match((await cleanup(ok, "protected")).error, /landing/);
});

test("cleanup blocks a same-size rewrite of an ignored file during Git's tracked-file check", async t => {
  const { repo, ok } = fixture(t);
  writeFileSync(join(repo, ".gitattributes"), "tracked filter=concurrent\n");
  writeFileSync(join(repo, "tracked"), "original\n");
  // Git runs the clean filter when refreshing a touched but unchanged file.
  // This provides a deterministic writer without timing assumptions.
  writeFileSync(join(repo, "writer.cjs"), `
    require("node:fs").writeFileSync(".tmp/proof.png", "after!");
    process.stdin.pipe(process.stdout);
  `);
  git(repo, "add", ".");
  git(repo, "commit", "-qm", "concurrent writer");
  const { tree } = ok("create", "race");
  mkdirSync(join(tree, ".tmp"));
  const shot = join(tree, ".tmp", "proof.png");
  writeFileSync(shot, "before");
  ok("archive", "race", "--file", ".tmp");
  ok("merged", "race");
  git(repo, "config", "filter.concurrent.clean", "node writer.cjs");
  utimesSync(join(tree, "tracked"), 1, 1);
  const result = await cleanup(ok, "race");
  assert.equal(result.state, "blocked", JSON.stringify(result));
  assert.match(result.error, /changed during cleanup/);
  assert.equal(readFileSync(shot, "utf8"), "after!");
});

test("a failed worker launch leaves a blocked ticket that can be retried", async t => {
  const { repo, ok } = fixture(t);
  const { tree } = ok("create", "failure");
  ok("merged", "failure");
  writeFileSync(join(repo, "missing.cjs"), 'process.execPath = require("node:path").resolve("missing-node");');
  const result = spawnSync(process.execPath, ["--require", "./missing.cjs", script, "cleanup", "failure"], {
    cwd: repo, env, encoding: "utf8", windowsHide: true,
  });
  assert.equal(result.status, 1, result.stderr);
  const { cleanup: failed } = ok("status", "failure");
  assert.equal(failed.state, "blocked");
  assert.match(failed.error, /ENOENT/);
  assert.ok(existsSync(tree));
  assert.equal((await cleanup(ok, "failure")).state, "done");
});

test("recover only releases the exact interrupted job and leaves removal to an explicit retry", async t => {
  const { repo, ok, fails } = fixture(t);
  const { tree } = ok("create", "stopped");
  ok("merged", "stopped");
  // Pause the background Node process before its entry point, then simulate a crash.
  writeFileSync(join(repo, "halt.cjs"), `
    const fs = require("node:fs");
    if (process.env.TAKEONE_WORKTREE_JOB) {
      fs.writeFileSync("worker", String(process.pid));
      const stop = Date.now() + 60000;
      while (Date.now() < stop && !fs.existsSync("stop")) Atomics.wait(new Int32Array(new SharedArrayBuffer(4)), 0, 0, 20);
      process.exit(17);
    }
  `);
  const result = spawnSync(process.execPath, [script, "cleanup", "stopped"], {
    cwd: repo, env: { ...env, NODE_OPTIONS: "--require=./halt.cjs" }, encoding: "utf8", windowsHide: true,
  });
  assert.equal(result.status, 0, result.stderr);
  const { cleanup: job } = JSON.parse(result.stdout);
  try {
    assert.equal(typeof job.pid, "number");
    assert.equal(ok("status", "stopped").cleanup.pid, job.pid);
    fails(/alive/, "recover", "stopped", "--job", job.job);
    fails(/busy/, "cleanup", "stopped");
  } finally {
    writeFileSync(join(repo, "stop"), "");
  }
  fails(/job/, "recover", "stopped", "--job", "wrong");
  for (let attempt = 0; attempt < 200; attempt++) {
    try {
      process.kill(job.pid, 0);
    } catch (error) {
      if (error.code === "ESRCH") break;
      throw error;
    }
    await new Promise(resolve => setTimeout(resolve, 25));
  }
  const restored = ok("recover", "stopped", "--job", job.job);
  assert.equal(restored.cleanup.state, "blocked");
  assert.equal(restored.cleanup.pid, Number(readFileSync(join(repo, "worker"))));
  assert.ok(existsSync(tree));
  assert.equal((await cleanup(ok, "stopped")).state, "done");
});

test("cleanup --wait completes synchronously and status --brief omits verbose archive and digest fields", t => {
  const { ok } = fixture(t);
  const { tree } = ok("create", "sync-clean");
  mkdirSync(join(tree, ".tmp"), { recursive: true });
  writeFileSync(join(tree, ".tmp", "proof.png"), "image");
  ok("archive", "sync-clean", "--file", ".tmp");
  ok("merged", "sync-clean");
  const before = ok("status", "--brief");
  assert.equal(before.length, 1);
  assert.deepEqual(before[0], {
    id: "sync-clean",
    state: "merged",
    base: "main",
    branch: "agent/sync-clean",
    blockedBy: [],
  });
  const done = ok("cleanup", "sync-clean", "--wait");
  assert.equal(done.state, "removed");
  assert.equal(done.cleanup.state, "done");
  assert.equal(existsSync(tree), false);
  const after = ok("status", "sync-clean", "--brief");
  assert.deepEqual(after, {
    id: "sync-clean",
    state: "removed",
    base: "main",
    branch: "agent/sync-clean",
    cleanup: { state: "done" },
    blockedBy: [],
  });
});
