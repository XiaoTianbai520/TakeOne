import { spawnSync } from "node:child_process";
import { mkdirSync, writeFileSync } from "node:fs";
import { stripVTControlCharacters } from "node:util";

// 只折叠 Vite 逐文件的体积清单。保留警告、错误和构建统计，失败时保存原始输出。
const result = spawnSync("bun", ["run", "--cwd", "apps/web", "build", ...process.argv.slice(2)], {
  encoding: "utf8", windowsHide: true, maxBuffer: 64 * 1024 * 1024,
});
for (const line of (result.stdout || "").split(/\r?\n/)) {
  if (line && !/^\.\.\/\.\.\/build\/web\/.+\s+[\d,.]+\s+kB\b/.test(stripVTControlCharacters(line))) console.log(line);
}
if (result.stderr) process.stderr.write(result.stderr);
if (result.status !== 0) {
  const log = ".tmp/web-build.log";
  mkdirSync(".tmp", { recursive: true });
  writeFileSync(log, [result.stdout, result.stderr, result.error?.stack].filter(Boolean).join("\n"));
  if (result.error) console.error(result.error.message);
  console.error("Web 构建失败，日志见 " + log);
  process.exitCode = result.status ?? 1;
}
