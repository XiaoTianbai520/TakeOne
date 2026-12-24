import test from "node:test";
import assert from "node:assert/strict";
import { violations } from "../../scripts/checkArchitecture.mjs";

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
