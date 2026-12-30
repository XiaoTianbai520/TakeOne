import { execFileSync } from "node:child_process";
import { parseArgs } from "node:util";
import { checkCheckout } from "./releaseGate.mjs";

const git = (...args) => execFileSync("git", args, { encoding: "utf8", windowsHide: true }).trim();

function main() {
  const { values: { expect, base, list, web, matrix } } = parseArgs({ options: {
    expect: { type: "string" }, base: { type: "string" }, list: { type: "boolean" },
    web: { type: "boolean" }, matrix: { type: "boolean" },
  } });
  if (!base || !/^[a-f0-9]{40}$/.test(expect ?? "") || (matrix && !web)) {
    throw new Error("用法：bun run verify:delivery --base <基线引用> --expect <完整提交 SHA> [--web [--matrix]] [--list]");
  }
  const resolveBase = () => git("rev-parse", "--verify", "--end-of-options", base + "^{commit}");
  const baseline = resolveBase();
  const branch = () => git("branch", "--show-current");
  const original = branch();
  function check() {
    checkCheckout(expect);
    if (branch() !== original || resolveBase() !== baseline) throw new Error("分支或基线已变更，请重新核对并验证");
  }
  check();
  if (baseline === expect || git("merge-base", baseline, expect) !== baseline) {
    throw new Error("交付提交必须包含所选基线且比它更新，请在独立工作树集成后再验证");
  }
  const checks = web ? [
    "test:gate", "check:architecture", "check:web", "typecheck", "test:web", "build", "test:ui-smoke",
    matrix ? "test:creation:matrix" : "test:creation",
  ] : ["verify"];
  console.log("交付", original || "detached", expect, "基线", base, baseline);
  console.log(git("diff", "--name-status", baseline, expect));
  console.log("验证计划", checks.join(" → "));
  if (list) return;
  for (const name of checks) {
    execFileSync("bun", ["run", name], { stdio: "inherit", windowsHide: true });
    check();
  }
  console.log("交付验证通过", expect, "基线", baseline);
}

try {
  main();
} catch (error) {
  console.error(error.message);
  process.exitCode = 1;
}
