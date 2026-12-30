import test from "node:test";
import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import { mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { fileURLToPath } from "node:url";

test("Web 构建保留警告、隐藏资源列表，失败可读取完整日志", t => {
  const cwd = mkdtempSync(join(tmpdir(), "takeone-build-"));
  t.after(() => rmSync(cwd, { recursive: true, force: true }));
  const web = join(cwd, "apps/web");
  mkdirSync(web, { recursive: true });
  writeFileSync(join(web, "package.json"), JSON.stringify({ scripts: { build: "node fake.mjs" } }));
  writeFileSync(join(web, "fake.mjs"), `
    console.log("../../build/web/assets/example.svg  7 kB");
    console.warn("chunk warning");
    await new Promise(resolve => setTimeout(resolve, 80));
    console.log("built in 1s");
    if (process.argv.includes("--fail")) { console.error("build failed"); process.exit(1); }
  `);
  const { scripts } = JSON.parse(readFileSync(new URL("../../package.json", import.meta.url)));
  assert.equal(scripts.build, "node scripts/buildWeb.mjs");
  const run = (...args) => spawnSync(process.execPath,
    [fileURLToPath(new URL("../../scripts/buildWeb.mjs", import.meta.url)), ...args],
    { cwd, encoding: "utf8", windowsHide: true });
  const ok = run();
  assert.equal(ok.status, 0, ok.stderr);
  assert.doesNotMatch(ok.stdout, /example.svg/);
  assert.match(ok.stdout, /built in/);
  assert.match(ok.stderr, /chunk warning/);
  const failed = run("--fail");
  assert.equal(failed.status, 1);
  assert.match(failed.stderr, /build failed/);
  assert.match(failed.stderr, /web-build\.log/);
  const log = readFileSync(join(cwd, ".tmp/web-build.log"), "utf8");
  assert.match(log, /example.svg/);
  assert.match(log, /chunk warning[\s\S]*built in 1s[\s\S]*build failed/);
});
