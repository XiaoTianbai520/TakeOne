import test from "node:test";
import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import { readFileSync } from "node:fs";
import { fileURLToPath } from "node:url";

const root = fileURLToPath(new URL("../../", import.meta.url));
const { scripts } = JSON.parse(readFileSync(new URL("../../package.json", import.meta.url)));
function run(...args) {
  return spawnSync(process.execPath, ["scripts/creationSmoke.mjs", ...args, "--list"],
    { cwd: root, encoding: "utf8", windowsHide: true, timeout: 15000 });
}

test("创作回归拒绝未知场景、空筛选和拼错的参数，混合筛选也不能漏跑", () => {
  for (const args of [["out", "writing,typo"], ["out", "typo"], ["out", ""], ["out", "writing,"], ["--matrx"]]) {
    const result = run(...args);
    assert.equal(result.status, 1, result.stderr);
    assert.match(result.stderr, /场景|Unknown option/);
  }
});

function list(name) {
  const command = scripts["test:" + name];
  assert.match(command, /^node scripts\/creationSmoke\.mjs /);
  const result = run(...command.split(" ").slice(2));
  assert.equal(result.status, 0, result.stderr);
  return JSON.parse(result.stdout);
}

test("创作快速回归覆盖所有场景，写作专项和发布矩阵复用同一份用例", () => {
  const quick = list("creation");
  const writing = list("writing");
  const matrix = list("creation:matrix");
  assert.deepEqual(quick.viewports, [[1280, 720, "dark"]]);
  assert.deepEqual(writing.viewports, quick.viewports);
  for (const name of ["writing", "writingSwitch", "saveLost", "stale", "visionReselect", "draftRefresh"]) {
    assert.ok(writing.cases.includes(name), name);
  }
  assert.ok(writing.cases.every(name => quick.cases.includes(name)));
  assert.ok(quick.cases.includes("recover") && !writing.cases.includes("recover"));
  assert.deepEqual(matrix.cases, quick.cases);
  assert.deepEqual(matrix.viewports, ["dark", "light"].flatMap(theme =>
    [[1280, 720, theme], [1600, 960, theme], [2560, 1440, theme]]));
  const custom = JSON.parse(run("out", "writing,stale", "--matrix").stdout);
  assert.deepEqual(custom.cases, ["writing", "stale"]);
  assert.deepEqual(custom.viewports, matrix.viewports);
});

test("GitHub Actions 在 Chromium 就绪后执行创作快速回归", () => {
  const ci = readFileSync(new URL("../../.github/workflows/ci.yml", import.meta.url), "utf8");
  assert.match(ci, /bunx playwright install chromium[\s\S]*\n +run: bun run test:creation\s*\n/);
});
