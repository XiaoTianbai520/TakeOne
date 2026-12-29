import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";

export function jsonCli(script, { cwd, env }) {
  const run = args => spawnSync(process.execPath, [script, ...args], {
    cwd, env, encoding: "utf8", windowsHide: true,
  });
  return {
    ok(...args) {
      const result = run(args);
      assert.equal(result.status, 0, result.stderr);
      return JSON.parse(result.stdout);
    },
    fails(pattern, ...args) {
      const result = run(args);
      assert.notEqual(result.status, 0, result.stdout);
      assert.match(result.stderr, pattern);
    },
  };
}
