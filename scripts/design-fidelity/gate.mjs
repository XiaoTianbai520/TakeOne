import { readFileSync, readdirSync } from "node:fs";
import { basename, extname, join } from "node:path";
import { compare } from "./compare.mjs";

function approvedCases(root) {
  const { version, approved } = JSON.parse(readFileSync(join(root, "manifest.json"), "utf8"));
  if (version !== 1 || !Array.isArray(approved)) throw new Error("无效的视觉基准清单");
  const cases = new Set();
  for (const entry of approved) {
    for (const key of ["id", "approval", "source", "fixture"]) {
      if (typeof entry[key] !== "string" || !entry[key].trim()) throw new Error("缺少视觉基准字段 " + key);
    }
    if (!/^[a-z0-9][a-z0-9-]*$/.test(entry.id)) throw new Error("无效的视觉基准 id");
    if (cases.has(entry.id)) throw new Error("重复的视觉基准 " + entry.id);
    if (!Array.isArray(entry.exceptions) || entry.exceptions.some(item => typeof item !== "string"))
      throw new Error("请记录允许差异 exceptions");
    cases.add(entry.id);
  }
  // Deleting a registration must not silently disable a checked-in baseline.
  for (const file of readdirSync(root, { recursive: true })) {
    if (file !== "manifest.json" && /\.(png|json)$/i.test(file) && !cases.has(basename(file, extname(file))))
      throw new Error("未登记的视觉基准 " + file);
  }
  return cases;
}

export function verifyBaselines(root, actual, reports, captured) {
  const results = [];
  const failures = [];
  for (const id of approvedCases(root)) {
    if (!captured.has(id)) throw new Error("本次没有采集 " + id);
    const result = compare(join(root, process.platform, id), join(actual, id), join(reports, id), { title: "定稿对照 · " + id });
    results.push({ id, ...result });
    if (!result.passed) {
      const keys = [...new Set(result.differences.map(item => item.target + "." + item.property))];
      failures.push(id + " 像素差异 " + result.rate + " (" + result.changed + " px) " + keys.join("、"));
    }
  }
  if (failures.length) throw new Error("视觉还原检查失败\n" + failures.join("\n") + "\n" + reports);
  return results;
}
