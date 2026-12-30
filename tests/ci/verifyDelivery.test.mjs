import { test } from "node:test";
import assert from "node:assert/strict";
import { execFileSync, spawnSync } from "node:child_process";
import { mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { fileURLToPath } from "node:url";

function fixture(t) {
  const cwd = mkdtempSync(join(tmpdir(), "takeone-delivery-"));
  t.after(() => rmSync(cwd, { recursive: true, force: true }));
  const env = Object.fromEntries(Object.entries(process.env).filter(([name]) => !/^GIT_/i.test(name)));
  env.GIT_CONFIG_GLOBAL = process.platform === "win32" ? "NUL" : "/dev/null";
  const opts = { cwd, env, windowsHide: true, encoding: "utf8" };
  const git = (...args) => execFileSync("git", args, opts).trim();
  git("init", "-q", "-b", "main");
  git("config", "user.name", "Tests");
  git("config", "core.autocrlf", "false");
  git("config", "user.email", "tests@example.com");
  writeFileSync(join(cwd, "package.json"), JSON.stringify({ scripts: { verify: "node verify.mjs" } }));
  writeFileSync(join(cwd, "verify.mjs"), `
    import { execFileSync } from "node:child_process";
    if (process.env.MOVE_BASE) execFileSync("git", ["branch", "-f", "main", "HEAD"]);
    if (process.env.FAIL) process.exit(1);
    console.log("ran fixture");
  `);
  git("add", ".");
  git("commit", "-qm", "base");
  git("switch", "-qc", "topic");
  writeFileSync(join(cwd, "feature.txt"), "new");
  git("add", ".");
  git("commit", "-qm", "feature");
  const sha = git("rev-parse", "HEAD");
  const run = (...args) => spawnSync(process.execPath, [
    fileURLToPath(new URL("../../scripts/verifyDelivery.mjs", import.meta.url)),
    "--expect", sha, "--base", "main", ...args,
  ], opts);
  return { run, env, sha, cwd, git };
}

test("交付预检列出实际差异、目标和矩阵，不运行测试或声称验收通过", t => {
  const { run, sha } = fixture(t);
  const result = run("--web", "--matrix", "--list");
  assert.equal(result.status, 0, result.stderr);
  for (const text of [sha, "main", "topic", "feature.txt", "test:gate", "build", "test:creation:matrix"]) {
    assert.ok(result.stdout.includes(text), text);
  }
  assert.doesNotMatch(result.stdout, /通过|ran fixture/);
});

test("交付验证只接受干净的指定提交，基线移动后原结果失效", t => {
  const { run, env, sha, cwd } = fixture(t);
  const ok = run();
  assert.equal(ok.status, 0, ok.stderr);
  assert.match(ok.stdout, /ran fixture/);
  assert.ok(ok.stdout.includes(sha));
  env.FAIL = "1";
  assert.notEqual(run().status, 0);
  delete env.FAIL;
  writeFileSync(join(cwd, "dirty"), "untracked");
  const dirty = run();
  assert.notEqual(dirty.status, 0);
  assert.doesNotMatch(dirty.stdout, /ran fixture/);
  rmSync(join(cwd, "dirty"));
  env.MOVE_BASE = "1";
  const moved = run();
  assert.notEqual(moved.status, 0);
  assert.match(moved.stderr, /基线/);
});

test("交付提交前移时拒绝使用旧 SHA 验证，即使原基线仍然有效", t => {
  const { git, run } = fixture(t);
  git("commit", "-qm", "next", "--allow-empty");
  const changed = run();
  assert.notEqual(changed.status, 0);
  assert.match(changed.stderr, /目标 SHA/);
  assert.doesNotMatch(changed.stdout, /ran fixture/);
});
