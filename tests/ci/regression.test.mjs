import assert from "node:assert/strict";
import { execFileSync } from "node:child_process";
import { cpSync, readdirSync, mkdirSync, mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join, resolve } from "node:path";
import test from "node:test";

function list(...args) {
  return execFileSync(process.execPath, ["scripts/regression.mjs", ...args, "--list"], { encoding: "utf8" });
}

test("权限回归覆盖撤权、跨账号、授权过期和同名重建，清单可审计", () => {
  const output = list("permissions");
  assert.match(output, /AdminGovernanceRegressionTest/);
  assert.match(output, /admin\.spec\.ts/);
  assert.match(output, /ProjectAssetScopeIntegrationTest/);
  assert.match(output, /AssetDeleteConfirmationIntegrationTest/);
  assert.match(output, /AssetDeleteAssistantIntegrationTest/);
  assert.match(output, /PersonalSpaceIsolationRegressionTest/);
  assert.match(output, /files\.spec\.ts/);
  assert.doesNotMatch(output, /autonomousQuota\.spec\.ts/);
});

test("组合回归去重构建、快照和历史用例，经过同一个受管 Maven 入口", () => {
  const output = list("consistency", "generation", "autonomy", "generation");
  assert.equal(output.match(/bun run build/g)?.length, 1);
  assert.equal(output.match(/node scripts\/maven\.mjs/g)?.length, 1);
  const classes = output.match(/-Dtest=(\S+)/)[1].split(",");
  assert.equal(classes.length, new Set(classes).size);
  for (const name of ["BrowserIT", "WorkspaceFileIntegrationTest", "StorageLifecycleIntegrationTest",
    "GeneratedAssetCaptureIntegrationTest", "GeneratedTextCaptureIntegrationTest",
    "CanvasTextIntegrationTest", "CanvasMediaTest", "CanvasCallBridgeTest", "WorkflowSnapshotIntegrationTest",
    "MediaPhase3Test", "StoryboardIntegrationTest", "ConversationApprovalIntegrationTest", "ConversationPolicyTest",
    "CompositionIntegrationTest", "CompositionAssistantIntegrationTest", "ExportIntegrationTest",
    "CompositionInputProtectionIntegrationTest", "CutoverManifestIntegrationTest", "CutoverIntegrationTest"]) assert.ok(classes.includes(name), name);
  const grep = new RegExp(output.match(/-De2e\.grep=(\S+)/)[1]);
  for (const spec of ["script", "references", "generation", "modelInput", "draft", "assistant",
    "autonomousQuota", "autonomy", "pairedWorkflow", "pairedExport", "composition", "subject", "subjectLinks",
    "subjectMedia", "subjectVideoInput", "canvas", "canvasMedia", "avGeneration", "comfyQueue"]) {
    assert.ok(grep.test("react/" + spec + ".spec.ts"), spec);
    assert.ok(grep.test("react\\" + spec + ".spec.ts"), spec);
  }
  for (const root of ["comfyuiBreezeTts","comfyuiDynamicBindings","comfyuiQwen","comfyuiMiniMaxH3"]) {
    assert.ok(grep.test(root + ".spec.ts"));
    assert.equal(grep.test("react/" + root + ".spec.ts"), false);
  }
  assert.equal(grep.test("react/othergeneration.spec.ts"), false);
});

test("Playwright 实际发现的文件和清单逐项一致，不启动浏览器", () => {
  const output = list("permissions", "consistency", "generation", "autonomy");
  const files = output.match(/^Playwright (.+)$/m)[1].split(", ");
  const grep = output.match(/-De2e\.grep=(\S+)/)[1];
  // 配置要求合法端口，--list 仅收集用例，不连接应用。
  const report = JSON.parse(execFileSync(process.execPath, [
    "node_modules/@playwright/test/cli.js", "test", "--config=tests/e2e/playwright.config.ts",
    "--list", "--forbid-only", "--reporter=json", "--grep", grep,
  ], { env: { ...process.env, E2E_PORT: "1" }, encoding: "utf8" }));
  assert.deepEqual(report.suites.map(suite => suite.file).sort(), files.sort());
  const discovered = readdirSync("tests/e2e",{ recursive:true }).filter(name => name.endsWith(".spec.ts"));
  assert.deepEqual(discovered.map(name=>name.split("\\").join("/")).sort(),files);
});

function checkout(t) {
  const cwd = mkdtempSync(join(tmpdir(), "takeone-regression-"));
  t.after(() => rmSync(cwd, { recursive: true, force: true }));
  const env = Object.fromEntries(Object.entries(process.env).filter(([key]) => !/^GIT_/i.test(key)));
  const git = (...args) => execFileSync("git", ["-c", "user.name=Fixture", "-c", "user.email=test@example.invalid",
    "-c", "commit.gpgsign=false", "-c", "core.hooksPath=disabled", ...args], { cwd, env });
  const write = (path, text = "sample") => {
    mkdirSync(dirname(join(cwd, path)), { recursive: true });
    writeFileSync(join(cwd, path), text);
  };
  git("init", "-q");
  write("apps/web/src/session.ts");
  git("add", ".");
  git("commit", "-qm", "base");
  const changed = (...args) => execFileSync(process.execPath,
    ["scripts/regression.mjs", "changed", "--dry-run", ...args], {
      encoding: "utf8", stdio: "pipe", env: { ...env, GIT_DIR: join(cwd, ".git"), GIT_WORK_TREE: cwd },
    });
  return { changed, git, write };
}

test("changed 按基准合并提交、暂存、未暂存与未跟踪改动，标明每组原因", t => {
  const { changed, git, write } = checkout(t);
  write("apps/web/src/assistant/autonomy.tsx");
  git("add", ".");
  git("commit", "-qm", "feature");
  write("apps/web/src/canvas/generation.tsx");
  git("add", ".");
  write("apps/web/src/session.ts", "changed");
  write("apps/web/src/files/新 文档.ts");
  const output = changed("--base", "HEAD~1");
  assert.match(output, /autonomy\.tsx.*autonomy/);
  assert.match(output, /generation\.tsx.*generation/);
  assert.match(output, /session\.ts.*permissions/);
  assert.match(output, /新 文档\.ts.*consistency/);
  assert.doesNotMatch(changed(), /autonomousQuota\.spec\.ts/);
  git("mv", "apps/web/src/assistant/autonomy.tsx", "renamed.md");
  assert.match(changed("--base", "HEAD~1"), /autonomy\.tsx.*autonomy/);
  assert.throws(() => changed("--base", "unknown-ref"), /unknown-ref/);
});

test("空选明确跳过，后端按业务分组，未知代码保守全选", t => {
  const { changed, write } = checkout(t);
  assert.match(changed(), /未选择.*跳过/);
  write("docs/guide.md");
  assert.doesNotMatch(changed(), /run build|maven\.mjs/);
  const server = "apps/server/src/main/java/com/toonflow/server/";
  write("apps/web/src/settings/admin.tsx");
  write(server + "service/admin/AdminUserService.java");
  const permissions = changed();
  assert.match(permissions, /admin\.tsx → permissions\n/);
  assert.match(permissions, /AdminUserService\.java → permissions\n/);
  assert.match(permissions, /admin\.spec\.ts/);
  assert.match(permissions, /AdminGovernanceRegressionTest/);
  write(server + "agent/autonomy/AutonomousStore.java");
  write(server + "service/workspacefile/CanvasScripts.java");
  write(server + "media/service/GenerationInputs.java");
  write(server + "service/workspace/ProjectAccessService.java");
  write("tests/e2e/react/references.spec.ts");
  write("tests/e2e/react/pairedExport.spec.ts");
  write("apps/web/src/canvas/splice.tsx");
  write("tests/e2e/comfyuiQwen.spec.ts");
  write("apps/server/src/main/resources/db/migration/V2__change.sql");
  const output = changed();
  assert.match(output, /AutonomousStore\.java → autonomy\n/);
  assert.match(output, /CanvasScripts\.java.*consistency/);
  assert.match(output, /ProjectAccessService\.java → permissions\n/);
  assert.match(output, /GenerationInputs\.java → generation/);
  assert.match(output, /pairedExport\.spec\.ts → consistency, generation\n/);
  assert.match(output, /splice\.tsx → consistency, generation\n/);
  assert.match(output, /comfyuiQwen\.spec\.ts → generation\n/);
  assert.match(output, /references\.spec\.ts → consistency, generation\n/);
  assert.match(output, /V2__change.sql.*permissions, consistency, generation, autonomy/);
});

test("拼错分组、丢失一个 Java 类或空 spec 不得被其他匹配项掩盖", t => {
  const cwd = mkdtempSync(join(tmpdir(), "takeone-broken-suite-"));
  t.after(() => rmSync(cwd, { recursive: true, force: true }));
  const inspect = group => execFileSync(process.execPath, [resolve("scripts/regression.mjs"), group, "--list"],
    { cwd, stdio: "pipe" });
  assert.throws(() => inspect("permission"), /请指定回归组/);
  const java = "apps/server/src/test/java";
  cpSync(java, join(cwd, java), { recursive: true });
  const file = join(java, "com/toonflow/server/workspace/ProjectRbacRegressionTest.java");
  writeFileSync(join(cwd, file), "class Renamed {}");
  assert.throws(() => inspect("permissions"), /ProjectRbacRegressionTest/);
  cpSync(file, join(cwd, file));
  const react = "tests/e2e/react";
  cpSync(react, join(cwd, react), { recursive: true, filter: path => !path.endsWith("fixtures") });
  writeFileSync(join(cwd, react, "uploads.spec.ts"), "// empty");
  assert.throws(() => inspect("permissions"), /uploads\.spec\.ts/);
});
