import test from "node:test";
import assert from "node:assert/strict";
import { execFileSync, spawnSync } from "node:child_process";
import { mkdirSync, mkdtempSync, readFileSync, renameSync, rmSync, symlinkSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { fileURLToPath } from "node:url";
import { violations } from "../../scripts/checkArchitecture.mjs";

test("架构检查跳过未暂存删除，继续检查改名和新增文件", t => {
  const cwd = mkdtempSync(join(tmpdir(), "takeone-architecture-"));
  t.after(() => rmSync(cwd, { recursive: true, force: true }));
  const env = Object.fromEntries(Object.entries(process.env).filter(([name]) => !/^GIT_/i.test(name)));
  const git = (...args) => execFileSync("git", args, { cwd, env, windowsHide: true });
  const run = () => spawnSync(process.execPath, [fileURLToPath(new URL("../../scripts/checkArchitecture.mjs", import.meta.url))],
    { cwd, env, encoding: "utf8", windowsHide: true });
  git("init", "-q");
  git("config", "core.autocrlf", "false");
  mkdirSync(join(cwd, "apps"));
  const source = name => join(cwd, "apps", name);
  writeFileSync(source("old.ts"), "agentRuntime");
  writeFileSync(source("removed.ts"), "agentRuntime");
  git("add", "apps");
  renameSync(source("old.ts"), source("new name.ts"));
  rmSync(source("removed.ts"));
  writeFileSync(source("added.ts"), "agentRuntime");
  const failure = run();
  assert.equal(failure.status, 1);
  assert.match(failure.stderr, /ADR 0008 apps\/new name.ts/);
  assert.match(failure.stderr, /ADR 0008 apps\/added.ts/);
  assert.doesNotMatch(failure.stderr, /ENOENT/);
  writeFileSync(source("new name.ts"), "export {}");
  writeFileSync(source("added.ts"), "export {}");
  const success = run();
  assert.equal(success.status, 0, success.stderr);
  // Git 未报告删除的路径即使读取失败也不能被忽略。
  if (process.platform !== "win32") {
    symlinkSync("missing", source("broken.ts"));
    const broken = run();
    assert.notEqual(broken.status, 0);
    assert.match(broken.stderr, /ENOENT/);
  }
});

test("构建和测试都经过工作树锁，长驻开发服务单独编译", () => {
  const read = path => readFileSync(new URL("../../" + path, import.meta.url), "utf8");
  const { scripts } = JSON.parse(read("package.json"));
  for (const name of ["test:server", "test:integration", "test:e2e:built", "verify"]) {
    assert.match(scripts[name], /(?:^|&& )node scripts\/maven\.mjs /, name);
  }
  for (const [name, command] of Object.entries(scripts)) {
    assert.doesNotMatch(command, /(?:^|\s)mvn(?:\.cmd)?\s/, name);
  }
  for (const script of ["scripts/devStack.ps1", "start.bat"]) {
    assert.match(read(script), /-Ptakeone-dev spring-boot:run/, script);
  }
  assert.match(read("apps/server/pom.xml"), /<id>takeone-dev<\/id>\s*<build>\s*<directory>[^<]*\/\.tmp\/dev-stack\/target<\/directory>/);
  assert.match(read("scripts/ops/run.mjs"), /scripts\/maven\.mjs/);
});

test("四类业务回归和按改动选测均可从仓库根运行", () => {
  const { scripts } = JSON.parse(readFileSync(new URL("../../package.json", import.meta.url), "utf8"));
  for (const group of ["permissions", "consistency", "generation", "autonomy", "changed"]) {
    assert.equal(scripts["test:" + group], "node scripts/regression.mjs " + group);
  }
});

test("ADR 0008 covers executable skills, runtime configuration, migrations and aliases", () => {
  for (const [path, content] of [
    ["packages/skills/workflow/SKILL.md", "breezeTtsLocal"],
    ["apps/web/src/foo.ts", "qwenImage21Local"],
    ["apps/server/src/main/db/V3.sql", "comfyui_legacy_model_alias"],
    ["apps/server/src/main/Foo.java", '@JsonAlias("old")'],
    ["deploy/compose.yaml", "TOONFLOW_AGENT_ENGINE"],
    ["apps/agentRuntime/src/index.ts", "start()"],
  ]) assert.ok(violations(path, content).length, path);
});

test("technical names, archives and rejection tests remain valid", () => {
  for (const path of ["docs/archive/example.md", "apps/server/src/test/Reject.java", "packages/x/a.test.ts"]) {
    assert.deepEqual(violations(path, "h3Local3060"), []);
  }
  assert.deepEqual(violations("apps/web/src/a.ts", "@toonflow/web toonflowCanvas TOONFLOW_STORAGE_ENDPOINT"), []);
});
