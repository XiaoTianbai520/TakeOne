import { mkdirSync, readFileSync, realpathSync, writeFileSync } from "node:fs";
import { createRequire } from "node:module";
import { dirname, join, resolve } from "node:path";
import { pathToFileURL } from "node:url";
import { htmlReport } from "./report.mjs";

// Resolve the consuming project's locked dependency even when run from a global skill.
const { PNG } = createRequire(resolve("package.json"))("pngjs");

function readSnapshot(stem) {
  const bytes = readFileSync(stem + ".png");
  const { environment, targets } = JSON.parse(readFileSync(stem + ".json", "utf8"));
  const image = PNG.sync.read(bytes);
  if (environment.width !== image.width || environment.height !== image.height || environment.dpr !== 1)
    throw new Error("截图尺寸和视口不一致或 DPR 非 1");
  return { environment, targets, bytes, image };
}

function compareTargets(expected, actual) {
  const differences = [];
  if (!Object.keys(expected).length) throw new Error("基准缺少关键元素");
  for (const key of Object.keys(actual)) {
    if (!Object.hasOwn(expected, key)) throw new Error("基准未覆盖关键元素 " + key);
  }
  for (const [target, ref] of Object.entries(expected)) {
    if (!ref || !Object.keys(ref.style).length) throw new Error("无效的基准元素 " + target);
    const current = Object.hasOwn(actual, target) ? actual[target] : null;
    if (!current) {
      differences.push({ target, property: "可见性", expected: "可见", actual: "缺失或不可见" });
      continue;
    }
    for (const property of ["x", "y", "width", "height"]) {
      const a = ref.box[property], b = current.box[property];
      if (!Number.isFinite(a) || !Number.isFinite(b)) throw new Error("无效的元素尺寸 " + target);
      if (Math.abs(a - b) > 2) differences.push({ target, property, expected: a, actual: b });
    }
    for (const property of Object.keys(current.style)) {
      if (!Object.hasOwn(ref.style, property)) throw new Error("基准未覆盖样式 " + target + "." + property);
    }
    for (const [property, value] of Object.entries(ref.style)) {
      if (value !== current.style[property])
        differences.push({ target, property, expected: value, actual: current.style[property] });
    }
  }
  return differences;
}

export function compare(reference, actual, output, { title = "候选对照 · 未定稿", note = "" } = {}) {
  if (realpathSync(reference + ".png") === realpathSync(actual + ".png")) throw new Error("不能对比同一张截图");
  mkdirSync(output, { recursive: true });
  if ([reference, actual].some(stem => realpathSync(dirname(stem)) === realpathSync(output)))
    throw new Error("报告须使用独立输出目录");
  const expected = readSnapshot(reference);
  const observed = readSnapshot(actual);
  const { width, height, data } = expected.image;
  for (const key of ["platform", "browser", "width", "height", "theme", "locale", "timezone", "motion"]) {
    const value = expected.environment[key];
    if (!value || value !== observed.environment[key]) throw new Error("截图环境不一致 " + key);
  }
  const differences = compareTargets(expected.targets, observed.targets);
  const diff = new PNG({ width, height });
  const other = observed.image.data;
  let changed = 0, oneLevel = 0;
  for (let i = 0; i < data.length; i += 4) {
    const delta = Math.max(Math.abs(data[i] - other[i]), Math.abs(data[i + 1] - other[i + 1]),
      Math.abs(data[i + 2] - other[i + 2]), Math.abs(data[i + 3] - other[i + 3]));
    if (delta) changed++;
    if (delta === 1) oneLevel++;
    const gray = 35 + Math.floor((data[i] + data[i + 1] + data[i + 2]) / 9);
    diff.data[i] = delta ? 255 : gray;
    diff.data[i + 1] = delta === 1 ? 199 : delta ? 68 : gray;
    diff.data[i + 2] = delta ? 115 : gray;
    diff.data[i + 3] = 255;
  }
  const ratio = changed / (width * height);
  const rounded = (ratio * 100).toFixed(2);
  const rate = ratio > 0.01 && rounded === "1.00" ? ">1.00%" : rounded + "%";
  const result = { title, note, environment: expected.environment, changed, oneLevel, ratio, rate, differences,
    passed: ratio <= 0.01 && !differences.length };
  const pixels = PNG.sync.write(diff);
  writeFileSync(join(output, "diff.png"), pixels);
  writeFileSync(join(output, "result.json"), JSON.stringify(result, null, 2));
  writeFileSync(join(output, "index.html"), htmlReport(result, expected.bytes, observed.bytes, pixels));
  return result;
}

if (process.argv[1] && pathToFileURL(process.argv[1]).href === import.meta.url) {
  try {
    const [, , reference, actual, output] = process.argv;
    if (!output) throw new Error("用法: node compare.mjs <reference stem> <actual stem> <report dir>");
    const result = compare(reference, actual, output);
    console.log(join(output, "index.html"), "像素差异", result.rate, "关键差异", result.differences.length);
    if (!result.passed) process.exitCode = 1;
  } catch (error) {
    console.error(error.message);
    process.exitCode = 2;
  }
}
