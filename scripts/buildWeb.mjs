import { spawn } from "node:child_process";
import { closeSync, mkdirSync, openSync, renameSync, unlinkSync, writeFileSync } from "node:fs";
import { createInterface } from "node:readline";
import { stripVTControlCharacters } from "node:util";

// 两个流按收到的次序写入本地日志。只在终端折叠逐文件体积，警告和失败状态照常传递。
mkdirSync(".tmp", { recursive: true });
const temp = ".tmp/web-build-" + process.pid + ".log";
const fd = openSync(temp, "wx");
const child = spawn("bun", ["run", "--cwd", "apps/web", "build", ...process.argv.slice(2)], {
  windowsHide: true, stdio: ["ignore", "pipe", "pipe"],
});
for (const stream of [child.stdout, child.stderr]) {
  stream.on("data", chunk => writeFileSync(fd, chunk));
}
child.stderr.pipe(process.stderr, { end: false });
createInterface({ input: child.stdout }).on("line", line => {
  if (!/^\.\.\/\.\.\/build\/web\/.+\s+[\d,.]+\s+kB\b/.test(stripVTControlCharacters(line))) console.log(line);
});
child.on("error", error => {
  writeFileSync(fd, error.stack ?? error.message);
  console.error(error.message);
});
child.on("close", code => {
  closeSync(fd);
  if (code === 0) return unlinkSync(temp);
  const log = ".tmp/web-build.log";
  renameSync(temp, log);
  console.error("Web 构建失败，日志见 " + log);
  process.exitCode = code ?? 1;
});
