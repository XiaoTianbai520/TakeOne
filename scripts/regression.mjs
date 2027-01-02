import { execFileSync } from "node:child_process";
import { globSync, readFileSync } from "node:fs";
import { basename } from "node:path";
import { parseArgs } from "node:util";

const suites = {
  permissions: {
    java: [
      "AdminGovernanceRegressionTest", "ProjectRbacRegressionTest", "ProjectAssetScopeIntegrationTest", "AssetDeleteConfirmationIntegrationTest",
      "PersonalSpaceIsolationRegressionTest", "SkillPersistenceIntegrationTest", "AgentLibraryReuseRuntimeIntegrationTest", "AgentUploadTest",
      "AssetLibraryIntegrationTest", "AssetBrowserTransferIntegrationTest", "AgentAssetToolAuthorizationTest",
      "AssetDeleteAssistantIntegrationTest",
    ],
    browser: ["auth", "personal", "admin", "projects", "files", "uploads", "cutover", "savedWork", "personalSubject", "personalMedia", "composition"],
    root: ["assetBrowserTransfer"],
  },
  consistency: {
    java: [
      "WorkspaceFileIntegrationTest", "AssetCopyUpdateIntegrationTest", "StorageLifecycleIntegrationTest",
      "CompositionInputProtectionIntegrationTest", "GeneratedAssetCaptureIntegrationTest", "MigrationRehearsalIntegrationTest", "StartupCheckTest", "CanvasTextIntegrationTest", "CanvasMediaTest",
      "CompositionIntegrationTest", "ExportIntegrationTest", "CutoverIntegrationTest", "CutoverManifestIntegrationTest",
    ],
    browser: ["appearance", "files", "script", "assistantDelivery", "placement", "references", "canvas", "canvasMedia", "cutover",
      "subject", "subjectLinks", "subjectMedia", "pairedWorkflow", "pairedExport", "composition"],
  },
  generation: {
    java: ["GeneratedAssetCaptureIntegrationTest", "GeneratedAssetCaptureWiringIntegrationTest",
      "MediaCapabilitiesIntegrationTest", "MediaPhase3Test", "WorkflowSnapshotIntegrationTest", "GeneratedAssetCaptureComfyUiIntegrationTest",
      "ComfyUiTaskQueueIntegrationTest", "ComfyUiDynamicBindingsIntegrationTest", "ComfyUiWorkflowIntegrationTest",
      "ComfyUiBreezeTtsIntegrationTest", "ComfyUiMiniMaxH3IntegrationTest", "CompositionIntegrationTest", "ExportIntegrationTest"],
    browser: ["media", "comfy", "generation", "modelInput", "mentions", "references", "draft", "assistantGeneration",
      "modelSwitch", "avGeneration", "subjectVideoInput", "subject", "subjectMedia", "comfyQueue", "pairedWorkflow", "pairedExport"],
    root: ["comfyuiBreezeTts", "comfyuiDynamicBindings", "comfyuiQwen", "comfyuiMiniMaxH3"],
  },
  autonomy: {
    java: ["GeneratedTextCaptureIntegrationTest", "AgentNdjsonEmitterTest", "MultiAgentOrchestrationTest",
      "AgentAssetToolAuthorizationTest", "AgentDefectRegressionTest", "AgentUploadTest",
      "CanvasCallBridgeTest", "StoryboardIntegrationTest", "ConversationApprovalIntegrationTest", "ConversationPolicyTest", "CompositionAssistantIntegrationTest"],
    browser: ["assistant", "autonomy", "autonomousQuota", "autonomousSelection", "assistantSubject",
      "assetSearch", "composition", "pairedWorkflow"],
  },
};

const all = Object.keys(suites);
const scope = [
  [/^web\/canvas\/(splice|useSplice|videoEditorExport|selectionActions|writing|composer|node)/, "consistency", "generation"],
  [/^server\/agent\/tools\/(Storyboard|Composition)/, "consistency", "generation"],
  [/^web\/(session|projectMembers|projects|login|logout|settings\/(accountDialog|admin)|lib\/projectId)\./, "permissions"],
  [/^web\/(files\/|lib\/workspaceFileClient|canvas\/files)/, "permissions", "consistency"],
  [/^web\/(markdown\/|canvas\/script|assistant\/(delivery|script))/, "consistency"],
  [/^web\/(canvas\/(generation|model|mentions|reference|prompt|workflow)|mediaModels|comfy)/, "generation"],
  [/^web\/(assistant\/|lib\/agentTypes|creation\.)/, "autonomy"],
  [/^web\/(library\/|components\/assetLibrary\/)/, "permissions", "consistency", "generation"],
  [/^server\/((service\/|controller\/)?(auth|admin)\/|service\/workspace\/Project|proxy\/WorkspaceGuard)/, "permissions"],
  [/^server\/((service|controller)\/(workspacefile|composition|ffmpeg|storage)\/|controller\/workspace\/|storage\/)/,
    "permissions", "consistency"],
  [/^server\/(service\/workspacefile\/Canvas(Format|Sources|Input|Mentions|Media)|media\/)/, "generation"],
  [/^server\/(service|controller)\/asset\//, "permissions", "consistency", "generation"],
  [/^server\/(agent\/|media\/service\/(Autonomous|MediaTaskService)|proxy\/UserStreamRegistry)/, "autonomy"],
  [/^server\/agent\/tools\/(Generation|Media)/, "generation"],
  [/^server\/agent\/(tools\/(Asset|Workspace|LogicalWorkspace)|runtime\/Mention)/, "permissions", "consistency"],
  [/^packages\/file\//, "consistency"],
];

function groupsFor(path) {
  if (/^(docs\/.*|[^/]+)\.md$/i.test(path)) return [];
  const tests = all.filter(name =>
    suites[name].browser.some(spec => path === "tests/e2e/react/" + spec + ".spec.ts") ||
    suites[name].root?.some(spec => path === "tests/e2e/" + spec + ".spec.ts") ||
    suites[name].java.some(test => path.startsWith("apps/server/src/test/") && path.endsWith("/" + test + ".java")));
  if (tests.length) return tests;
  const source = path.replace(/^apps\/web\/src\//, "web/")
    .replace(/^apps\/server\/src\/main\/java\/com\/toonflow\/server\//, "server/");
  const hits = scope.flatMap(([pattern, ...names]) => pattern.test(source) ? names : []);
  // 新目录、共享配置、迁移等无法精确归类的变更一律全选。
  return hits.length ? [...new Set(hits)] : all;
}

function changedGroups(base) {
  const git = (...args) => execFileSync("git", args, { encoding: "utf8", maxBuffer: 16 * 1024 * 1024 });
  let start = "HEAD";
  if (base !== undefined) {
    const sha = git("rev-parse", "--verify", "--end-of-options", base + "^{commit}").trim();
    start = git("merge-base", "HEAD", sha).trim();
  }
  console.log("变更基准", start);
  // 分别比较提交、索引、工作区。重命名保留两侧，暂存的反向修改也不能抵消已提交的风险。
  const diff = (...args) => git("diff", "--name-only", "--no-renames", "-z", ...args, "--");
  const files = new Set([
    start === "HEAD" ? "" : diff(start, "HEAD"),
    diff("--cached"), diff(), git("ls-files", "--others", "--exclude-standard", "-z"),
  ].join("").split("\0").filter(Boolean));
  const groups = new Set();
  for (const path of files) {
    const hits = groupsFor(path);
    console.log(path, "→", hits.join(", ") || "文档");
    for (const hit of hits) groups.add(hit);
  }
  return [...groups];
}

// Surefire 与 Playwright 都可能在部分选择器失效时继续运行剩余测试。
function checkTargets(java, browser) {
  const files = globSync("apps/server/src/test/java/**/*.java");
  for (const name of java) {
    const matches = files.filter(file => basename(file, ".java") === name);
    if (matches.length !== 1) throw new Error("未唯一匹配 Java 测试类 " + name);
    const source = readFileSync(matches[0], "utf8");
    if (!new RegExp("\\bclass\\s+" + name + "\\b").test(source) || !/^\s*@Test\b/m.test(source)) {
      throw new Error("未找到 Java 测试 " + name);
    }
  }
  for (const name of browser) {
    const file = "tests/e2e/" + name + ".spec.ts";
    if (!/^\s*test\s*\(/m.test(readFileSync(file, "utf8"))) throw new Error("未找到浏览器测试 " + file);
  }
}

function main() {
  const { values, positionals } = parseArgs({ allowPositionals: true, options: {
    list: { type: "boolean" }, "dry-run": { type: "boolean" }, base: { type: "string" },
  } });
  const changed = positionals.length === 1 && positionals[0] === "changed";
  if (!changed && values.base !== undefined) throw new Error("--base 仅适用于 changed");
  const groups = changed ? changedGroups(values.base) : [...new Set(positionals)];
  if (changed && !groups.length) return console.log("未选择回归组，跳过构建和测试。");
  if (!groups.length || groups.some(name => !Object.hasOwn(suites, name))) {
    throw new Error("请指定回归组 " + all.join(" / ") + " 或 changed [--base <ref>]");
  }
  console.log("回归组", groups.join(", "));
  const java = [...new Set(groups.flatMap(name => suites[name].java)), "BrowserIT"];
  const react = [...new Set(groups.flatMap(name => suites[name].browser))];
  const root = [...new Set(groups.flatMap(name => suites[name].root ?? []))];
  const browser = [...react.map(name => "react/" + name), ...root];
  checkTargets(java, browser);
  console.log("Playwright", browser.map(name => name + ".spec.ts").join(", "));
  const targets = [String.raw`react[\\/](${react.join("|")})`, ...root];
  const grep = String.raw`(?:^|\s)(?:${targets.join("|")})\.spec\.ts\b`;
  const commands = [
    ["bun", "run", "build"],
    ["node", "node_modules/typescript/bin/tsc", "-p", "tests/e2e"],
    ["node", "scripts/maven.mjs", "-B", "-ntp", "-f", "apps/server/pom.xml", "test",
      "-DfailIfNoTests=true", "-Dsurefire.failIfNoSpecifiedTests=true",
      "-Dtest=" + java.join(","), "-De2e.grep=" + grep],
  ];
  for (const [command, ...args] of commands) {
    console.log(command, ...args);
    if (!values.list && !values["dry-run"]) execFileSync(command, args, { stdio: "inherit" });
  }
}

try {
  main();
} catch (error) {
  console.error(error.message);
  process.exitCode = 1;
}
