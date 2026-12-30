import { execFileSync } from "node:child_process";
import { readFileSync } from "node:fs";
import { pathToFileURL } from "node:url";

const forbidden = [
  /qwenImage21Local|h3Local3060|breezeTtsLocal/i,
  /ComfyUiLegacy|comfyui_legacy_|LegacyStorageMigration|LegacyDataClaim|legacy-migration/i,
  /@JsonAlias\b|model[_-]?alias|legacyProvider|LegacyMediaAdapter/i,
  /agentRuntime|TOONFLOW_(?:INTERNAL_TOKEN|AGENT_RUNTIME|AGENT_ENGINE|MEDIA_ENGINE|SNAPSHOT_|TRUSTED_INTERNAL_HOSTS)/i,
  /jdbc:postgresql:\/\/[^/]+\/toonflow\b/i,
];

export function violations(path, content) {
  if (!/^(apps\/|packages\/|deploy\/|docs\/|Jenkinsfile|package\.json|\.env\.example|README\.md)/.test(path) ||
      /^(docs\/(archive|adr)\/)|\/(__tests__|tests?|fixtures)\/|\.(test|spec)\./.test(path)) return [];
  // Preserve the rejection guard and ComfyUI output directory names.
  if (path.endsWith("/RuntimeConfiguration.java")) content = content.replace('key.startsWith("toonflowagentruntime")', "");
  if (path.endsWith("PresetContributor.java")) content = content.replace(/"(BreezeTTSLocal|QwenImage21Local)\//g, '"');
  return forbidden.filter(pattern => pattern.test(path) || pattern.test(content)).map(pattern => {
    const line = content.split("\n").findIndex(value => pattern.test(value)) + 1;
    return path + ":" + line + " " + (pattern.exec(path) || pattern.exec(content))[0];
  });
}

if (pathToFileURL(process.argv[1]).href === import.meta.url) {
  const list = flags => execFileSync("git", ["ls-files", flags, "--exclude-standard", "-z"],
    { encoding: "utf8", maxBuffer: 16 * 1024 * 1024 }).split("\0");
  // 未暂存的删除和重命名仍在索引中。只排除 Git 确认删除的旧路径，其他读取错误照常失败。
  const deleted = new Set(list("-d"));
  for (const path of list("-co")) {
    if (deleted.has(path)) continue;
    if (!/(\.(java|tsx?|jsx?|mjs|vue|json|md|sql|ya?ml|properties|sh|example|html)|Dockerfile|Jenkinsfile)$/.test(path)) continue;
    for (const hit of violations(path, readFileSync(path, "utf8"))) {
      console.error("ADR 0008", hit);
      process.exitCode = 1;
    }
  }
}
