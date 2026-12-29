import test from "node:test";
import assert from "node:assert/strict";
import { mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import { PNG } from "pngjs";
import { compare } from "../../scripts/design-fidelity/compare.mjs";

function workspace(t) {
  const root = mkdtempSync(join(tmpdir(), "takeone-visual-"));
  t.after(() => rmSync(root, { recursive: true, force: true }));
  return root;
}

function snapshot(stem, { size = 10, pixels = 0, level = 0, x = 0, color = "black", hidden = false, theme = "dark" } = {}) {
  mkdirSync(dirname(stem), { recursive: true });
  const png = new PNG({ width: size, height: size });
  png.data.fill(255);
  for (let i = 0; i < pixels; i++) png.data[i * 4] = level;
  writeFileSync(stem + ".png", PNG.sync.write(png));
  writeFileSync(stem + ".json", JSON.stringify({
    environment: { platform: process.platform, browser: "chromium 1", width: size, height: size,
      theme, dpr: 1, locale: "zh-CN", timezone: "Asia/Shanghai", motion: "reduce" },
    targets: { 开始创作: hidden ? null : { box: { x, y: 0, width: 6, height: 4 }, style: { color } } },
  }));
  return stem;
}

test("静态图允许恰好 1% 的像素变化，超过则生成差异图和报告，保留原图", t => {
  const dir = workspace(t);
  const ref = snapshot(join(dir, "reference"));
  const before = readFileSync(ref + ".png");
  const report = join(dir, "report");
  assert.equal(compare(ref, snapshot(join(dir, "one"), { pixels: 1 }), report).passed, true);
  const result = compare(ref, snapshot(join(dir, "two"), { pixels: 2 }), report);
  assert.equal(result.passed, false);
  assert.equal(result.changed, 2);
  assert.equal(result.ratio, 0.02);
  assert.equal(PNG.sync.read(readFileSync(join(report, "diff.png"))).width, 10);
  assert.equal(JSON.parse(readFileSync(join(report, "result.json"))).passed, false);
  assert.match(readFileSync(join(report, "index.html"), "utf8"), /2\.00%/);
  assert.deepEqual(readFileSync(ref + ".png"), before);
});

test("关键按钮容许 2px 位移，超限、样式改变或按钮消失即使截图相同也不通过", t => {
  const dir = workspace(t);
  const ref = snapshot(join(dir, "reference"));
  const check = options => compare(ref, snapshot(join(dir, "actual"), options), join(dir, "out"));
  assert.equal(check({ x: 2 }).passed, true);
  for (const options of [{ x: 2.1 }, { color: "blue" }, { hidden: true }]) {
    const result = check(options);
    assert.equal(result.passed, false);
    assert.equal(result.differences[0].target, "开始创作");
  }
  assert.throws(() => check({ theme: "light" }), /theme/);
  assert.throws(() => compare(ref, ref, join(dir, "out")), /同一/);
});

test("单色阶偏差单独计数，但不会从严格像素阈值扣除", t => {
  const dir = workspace(t);
  const ref = snapshot(join(dir, "reference"));
  const actual = snapshot(join(dir, "actual"), { pixels: 20, level: 254 });
  const result = compare(ref, actual, join(dir, "out"));
  assert.equal(result.oneLevel, 20);
  assert.equal(result.ratio, 0.2);
  assert.equal(result.passed, false);
});

test("超过限值仅一个像素时，报告仍明确显示超限", t => {
  const dir = workspace(t);
  const ref = snapshot(join(dir, "reference"), { size: 200 });
  const actual = snapshot(join(dir, "actual"), { size: 200, pixels: 401 });
  const result = compare(ref, actual, join(dir, "out"));
  assert.equal(result.passed, false);
  assert.equal(result.rate, ">1.00%");
});

test("只核验登记过的定稿，不能用上次截图、缺失文件或未确认条目放行", async t => {
  const { verifyBaselines } = await import("../../scripts/design-fidelity/gate.mjs");
  const dir = workspace(t);
  const base = join(dir, "baselines");
  const actual = join(dir, "actual");
  const id = "home-dark-1600";
  const entry = { id, approval: "评审记录 12", source: "HomeView.tsx@123", fixture: "三个项目", exceptions: [] };
  mkdirSync(base);
  const register = approved => writeFileSync(join(base, "manifest.json"), JSON.stringify({ version: 1, approved }));
  const run = (captured = new Set([id])) => verifyBaselines(base, actual, join(dir, "reports"), captured);
  register([]);
  assert.equal(run().length, 0);
  register([{ ...entry, approval: "" }]);
  assert.throws(() => run(), /approval/);
  register([{ ...entry, id: "../home" }]);
  assert.throws(() => run(), /id/);
  register([entry, entry]);
  assert.throws(() => run(), /重复/);
  register([entry]);
  snapshot(join(actual, id));
  assert.throws(() => run(), /ENOENT/);
  snapshot(join(base, process.platform, id));
  assert.throws(() => run(new Set()), /本次/);
  assert.equal(run().length, 1);
  snapshot(join(actual, id), { x: 4 });
  assert.throws(() => run(), /home-dark-1600/);
  register([]);
  assert.throws(() => run(), /未登记/);
});

test("旧基准不能静默遗漏新控件或样式属性", t => {
  const dir = workspace(t);
  const ref = snapshot(join(dir, "reference"));
  const actual = snapshot(join(dir, "actual"));
  const meta = JSON.parse(readFileSync(actual + ".json", "utf8"));
  meta.targets.关闭 = meta.targets.开始创作;
  writeFileSync(actual + ".json", JSON.stringify(meta));
  assert.throws(() => compare(ref, actual, join(dir, "out")), /关闭/);
  delete meta.targets.关闭;
  meta.targets.开始创作.style.fontSize = "14px";
  writeFileSync(actual + ".json", JSON.stringify(meta));
  assert.throws(() => compare(ref, actual, join(dir, "out")), /fontSize/);
});
