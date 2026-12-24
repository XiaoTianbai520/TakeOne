import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";

const rootDir = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..");

function walkFiles(dir, extensions, results = []) {
  if (!fs.existsSync(dir)) return results;
  for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
    const fullPath = path.join(dir, entry.name);
    if (entry.isDirectory()) walkFiles(fullPath, extensions, results);
    else if (extensions.some((ext) => entry.name.endsWith(ext))) results.push(fullPath);
  }
  return results;
}

function toRel(filePath, baseDir = rootDir) {
  return path.relative(baseDir, filePath).replace(/\\/g, "/");
}

function toKebabCase(name) {
  return name
    .replace(/([a-z0-9])([A-Z])/g, "$1-$2")
    .replace(/([A-Z])([A-Z][a-z])/g, "$1-$2")
    .toLowerCase();
}

export function extractArrayLiterals(source, varName) {
  const pattern = new RegExp(`const\\s+${varName}\\s*=\\s*\\[([\\s\\S]*?)\\];`);
  const match = source.match(pattern);
  if (!match) return [];
  const items = [];
  for (const m of match[1].matchAll(/["']([^"']+)["']/g)) {
    items.push(m[1]);
  }
  return items;
}

export function checkVueBlockOrderContent(content, relPath) {
  const violations = [];
  const order = { template: 0, script: 1, style: 2 };
  const seen = [];
  const lines = content.split(/\r?\n/);
  let inBlock = null;

  for (let i = 0; i < lines.length; i++) {
    const line = lines[i];
    if (!inBlock) {
      const open = line.match(/^<(template|script|style)(?:\s|>|$)/);
      if (open) {
        const tag = open[1];
        seen.push({ tag, line: i + 1 });
        if (!line.includes(`</${tag}>`)) inBlock = tag;
      }
    } else if (line.match(new RegExp(`^</${inBlock}>\\s*$`))) {
      inBlock = null;
    }
  }

  for (let i = 1; i < seen.length; i++) {
    if (order[seen[i].tag] < order[seen[i - 1].tag]) {
      violations.push(
        `[vue-block-order] ${relPath}:${seen[i].line} — SFC 顶层区块顺序应为 template → script → style，实际为 ${seen
          .map((s) => s.tag)
          .join(" → ")}`
      );
      break;
    }
  }
  return violations;
}

const BRAND_ALLOW_CONTEXT =
  /(@toonflow\/|toonflowCanvas|toonflowAgent|toonflow:|toonflow_|TOONFLOW_|\.toonflow|com\.toonflow|Toonflow-app|github\.com\/)/i;

function extractTemplateBlock(content) {
  const start = content.search(/<template\b[^>]*>/);
  const end = content.lastIndexOf("</template>");
  if (start === -1 || end === -1 || end < start) return "";
  return content.slice(start, end + "</template>".length);
}

function extractStyleBlock(content) {
  const start = content.search(/<style\b[^>]*>/);
  const end = content.lastIndexOf("</style>");
  if (start === -1 || end === -1 || end < start) return "";
  return content.slice(start, end + "</style>".length);
}

function stripComments(source) {
  return source
    .replace(/\/\*[\s\S]*?\*\//g, "")
    .replace(/(^|[^:])\/\/.*$/gm, "$1");
}

function extractScriptBlock(content) {
  const start = content.search(/<script\b[^>]*>/);
  const end = content.lastIndexOf("</script>");
  if (start === -1 || end === -1 || end < start) return "";
  return content.slice(start, end + "</script>".length);
}

const ASSET_BANNED_TERMS = /(档案|待整理)/;

/** 检查素材库用户可见文案中是否残留旧术语（档案 / 待整理），避免注释误报。 */
export function checkAssetGlossaryContent(content, relPath) {
  const violations = [];
  if (relPath.endsWith(".vue")) {
    const template = extractTemplateBlock(content);
    if (template) {
      const lines = template.split(/\r?\n/);
      for (let i = 0; i < lines.length; i++) {
        const cleaned = lines[i].replace(/<!--[\s\S]*?-->/g, "");
        if (ASSET_BANNED_TERMS.test(cleaned)) {
          violations.push(
            `[glossary] ${relPath}:${i + 1} — 发现禁用旧术语（请统一为「创作资产」/「待精选」）: ${lines[i].trim().slice(0, 120)}`
          );
        }
      }
    }
    const script = stripComments(extractScriptBlock(content));
    for (const match of script.matchAll(/(["'`])(?:\\.|(?!\1)[\s\S])*?\1/g)) {
      if (ASSET_BANNED_TERMS.test(match[0])) {
        violations.push(
          `[glossary] ${relPath} — 脚本字符串中发现禁用旧术语（请统一为「创作资产」/「待精选」）: ${match[0].slice(0, 120)}`
        );
      }
    }
    return violations;
  }

  const cleaned = stripComments(content);
  for (const match of cleaned.matchAll(/(["'`])(?:\\.|(?!\1)[\s\S])*?\1/g)) {
    if (ASSET_BANNED_TERMS.test(match[0])) {
      violations.push(
        `[glossary] ${relPath} — 脚本字符串中发现禁用旧术语（请统一为「创作资产」/「待精选」）: ${match[0].slice(0, 120)}`
      );
    }
  }
  return violations;
}

/** 检查是否残留已删除的 assetPrototype 环境变量引用。 */
export function checkLegacyPrototypeRefContent(content, relPath) {
  const violations = [];
  const lines = content.split(/\r?\n/);
  for (let i = 0; i < lines.length; i++) {
    if (/import\.meta\.env\.assetPrototype\b/.test(lines[i])) {
      violations.push(
        `[legacy-prototype] ${relPath}:${i + 1} — 残留已删除的 import.meta.env.assetPrototype 引用`
      );
    }
  }
  return violations;
}

/** 检查 <Motion> 节点是否与 CSS translateX(-50%) 同元素冲突（会被内联 transform 覆写）。 */
export function checkMotionCenterTransformContent(content, relPath) {
  const violations = [];
  const template = extractTemplateBlock(content);
  const style = extractStyleBlock(content);
  if (!template || !style) return violations;

  const motionClasses = new Set();
  for (const match of template.matchAll(/<Motion\b([^>]*)>/g)) {
    const attrs = match[1];
    // 显式传了 x 动画属性时认为已由 motion-v 接管水平位移
    if (/:?(?:initial|animate|exit)\s*=\s*["'][^"']*\bx\s*:/.test(attrs)) continue;
    const classMatch = attrs.match(/\bclass\s*=\s*["']([^"']+)["']/);
    if (!classMatch) continue;
    for (const cls of classMatch[1].split(/\s+/).filter(Boolean)) {
      motionClasses.add(cls);
    }
  }

  for (const cls of motionClasses) {
    const selectorRegex = new RegExp(`\\.${cls}\\s*\\{[^}]*transform\\s*:[^;}]*translateX\\(\\s*-50%\\s*\\)`);
    if (selectorRegex.test(style)) {
      violations.push(
        `[motion-transform] ${relPath} — <Motion class="${cls}"> 与 CSS translateX(-50%) 同元素冲突，请用外层非动画容器承接水平居中`
      );
    }
  }
  return violations;
}

export function checkOldBrandContent(content, relPath) {
  const violations = [];
  const target = relPath.endsWith(".vue") ? extractTemplateBlock(content) : content;
  if (!target) return violations;

  const lines = target.split(/\r?\n/);
  for (let i = 0; i < lines.length; i++) {
    const line = lines[i];
    if (!/toonflow/i.test(line)) continue;
    // Strip HTML comments and allowed technical identifiers before checking
    const cleaned = line
      .replace(/<!--[\s\S]*?-->/g, "")
      .replace(new RegExp(BRAND_ALLOW_CONTEXT.source, "gi"), "");
    if (/toonflow/i.test(cleaned)) {
      violations.push(`[brand] ${relPath}:${i + 1} — 发现疑似旧品牌文案，请统一为 TakeOne: ${line.trim().slice(0, 120)}`);
    }
  }
  return violations;
}

function getPackageRoot(specifier) {
  if (specifier.startsWith("@")) {
    const [scope, pkg] = specifier.split("/");
    return scope && pkg ? `${scope}/${pkg}` : specifier;
  }
  return specifier.split("/")[0];
}

export function extractBareImports(content) {
  const specs = new Set();
  // Match static runtime imports, excluding `import type`
  const importRegex = /^\s*import\s+(?!type\b)(?:[\s\S]*?\s+from\s+)?["']([^"']+)["']/gm;
  for (const match of content.matchAll(importRegex)) {
    const spec = match[1];
    if (
      spec === "vue" ||
      spec.startsWith(".") ||
      spec.startsWith("/") ||
      spec.startsWith("@/") ||
      spec.startsWith("@toonflow/") ||
      spec.startsWith("virtual:") ||
      spec.startsWith("node:") ||
      /\.(css|scss|less|svg|png|jpe?g|webp|ico|woff2?|ttf|json)(\?.*)?$/i.test(spec)
    ) {
      continue;
    }
    specs.add(spec);
  }
  return [...specs];
}

export function extractElementComponents(content) {
  const names = new Set();
  // unplugin-vue-components auto-injects CSS for <el-*> tags used in Vue templates
  const templateBlock = extractTemplateBlock(content);
  if (templateBlock) {
    for (const m of templateBlock.matchAll(/<el-([a-z0-9-]+)/g)) {
      names.add(m[1]);
    }
  }
  return [...names];
}

export function runWebChecks(baseDir = rootDir) {
  const webDir = path.join(baseDir, "apps/web");
  const srcDir = path.join(webDir, "src");
  const viteConfigPath = path.join(webDir, "vite.config.ts");
  const viteConfig = fs.readFileSync(viteConfigPath, "utf8");

  const prebundleDeps = new Set(extractArrayLiterals(viteConfig, "prebundleDeps"));
  const elementStyleComponents = new Set(extractArrayLiterals(viteConfig, "elementStyleComponents"));
  const epComponentsDir = path.join(baseDir, "node_modules/element-plus/es/components");
  const hasEpDir = fs.existsSync(epComponentsDir);

  // Extract local aliases like `find: /^shiki$/` so they are not flagged as missing prebundle deps
  const aliasedPkgs = new Set();
  for (const m of viteConfig.matchAll(/find:\s*\/\^([^$/]+)\$\//g)) {
    aliasedPkgs.add(m[1]);
  }

  const violations = [];

  // 1. Workspace packages must not enter prebundleDeps
  for (const dep of prebundleDeps) {
    if (dep.startsWith("@toonflow/")) {
      violations.push(`[vite-prebundle] apps/web/vite.config.ts — workspace 源码包不得加入 prebundleDeps: ${dep}`);
    }
  }

  // 2. Scan apps/web/index.html for old brand
  const indexHtmlPath = path.join(webDir, "index.html");
  if (fs.existsSync(indexHtmlPath)) {
    violations.push(...checkOldBrandContent(fs.readFileSync(indexHtmlPath, "utf8"), toRel(indexHtmlPath, baseDir)));
  }

  // 3. Scan apps/web/src/**/*.{vue,ts}
  const files = walkFiles(srcDir, [".vue", ".ts"]);
  const missingPrebundle = new Map();
  const missingEpStyles = new Map();

  for (const file of files) {
    const rel = toRel(file, baseDir);
    if (rel.endsWith(".d.ts")) continue;
    const content = fs.readFileSync(file, "utf8");

    if (rel.endsWith(".vue")) {
      violations.push(...checkVueBlockOrderContent(content, rel));
      violations.push(...checkOldBrandContent(content, rel));
      violations.push(...checkMotionCenterTransformContent(content, rel));
    }

    violations.push(...checkLegacyPrototypeRefContent(content, rel));
    if (rel.startsWith("apps/web/src/components/assetLibrary/")) {
      violations.push(...checkAssetGlossaryContent(content, rel));
    }

    for (const spec of extractBareImports(content)) {
      const rootPkg = getPackageRoot(spec);
      if (aliasedPkgs.has(spec) || aliasedPkgs.has(rootPkg)) continue;
      if (!prebundleDeps.has(spec) && !prebundleDeps.has(rootPkg)) {
        if (!missingPrebundle.has(spec)) missingPrebundle.set(spec, rel);
      }
    }

    for (const comp of extractElementComponents(content)) {
      if (elementStyleComponents.has(comp)) continue;
      // Only enforce components that actually ship a CSS style entry in element-plus
      if (hasEpDir) {
        const styleCss = path.join(epComponentsDir, comp, "style/css.mjs");
        if (!fs.existsSync(styleCss)) continue;
      }
      if (!missingEpStyles.has(comp)) missingEpStyles.set(comp, rel);
    }
  }

  for (const [spec, rel] of missingPrebundle) {
    violations.push(
      `[vite-prebundle] ${rel} 导入了第三方包 "${spec}"，请同步登记至 apps/web/vite.config.ts 的 prebundleDeps`
    );
  }
  for (const [comp, rel] of missingEpStyles) {
    violations.push(
      `[vite-ep-style] ${rel} 使用了 Element Plus 组件 "el-${comp}"，请同步登记 "${comp}" 至 apps/web/vite.config.ts 的 elementStyleComponents`
    );
  }

  return violations;
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  const violations = runWebChecks();
  if (violations.length) {
    console.error(`Web 机械约束检查发现 ${violations.length} 处问题：\n`);
    for (const item of violations) console.error(`  - ${item}`);
    process.exit(1);
  }
  console.log("Web 机械约束检查通过（Vue SFC 顺序 / Vite 预构建清单 / Element Plus 样式清单 / 品牌与术语一致性 / 原型残留 / Motion 居中）。");
}
