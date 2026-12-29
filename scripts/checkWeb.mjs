import { existsSync, readFileSync, readdirSync } from "node:fs";
import { join, relative, sep } from "node:path";
import { fileURLToPath, pathToFileURL } from "node:url";

const root = fileURLToPath(new URL("../", import.meta.url));
const read = file => readFileSync(join(root, file), "utf8");
const retired = /["'](?:@vue(?:-flow)?\/|@vitejs\/plugin-vue|@tiptap\/vue-3|@toonflow\/react|vue(?:[-/]|["'])|pinia(?:[-/]|["'])|dockview|motion-v|element-plus|tdesign-vue)|\.vue["']/;
const technical = /@toonflow\/|toonflowCanvas|toonflowAgent|toonflow:|toonflow_|\.toonflow|com\.toonflow|Toonflow-app/gi;

export function checkWebSource(source, path) {
  const errors = [];
  if (path.endsWith(".vue")) errors.push("[retired] " + path);
  const stripped = source.replace(/(?<!\w)\/\*[\s\S]*?\*\//g, match => match.replace(/[^\n]/g, " "));
  const lines = stripped.split(/\r?\n/);
  for (const [i, line] of lines.entries()) {
    if (/^\s*\/\//.test(line)) continue;
    const report = name => errors.push("[" + name + "] " + path + ":" + (i + 1));
    if (path.endsWith(".tsx") && /<(?:button\b|select\b|input\b(?![^>]*\btype="file"))/.test(line)) report("form");
    if (retired.test(line)) report("retired");
    if (/\bassetPrototype\b/.test(line)) report("prototype");
    if (path !== "package.json" && /(?:(?:["'\x60]|(?<![=])>)[^"'\x60<>]*?)\btoonflow\b/i.test(line.replace(technical, ""))) report("brand");
    if (/\/(library|assetLibrary)\//.test(path) && /档案|待整理|精选|收藏/.test(line)) report("glossary");
    if (/^apps\/web\/src\//.test(path) && path !== "apps/web/src/lib/workspaceFileClient.ts" &&
        /["'\x60]\/api\/workspaces\/files\/(?!read\?)/.test(line)) report("files-client");
    if (/^tests\/e2e\/react\//.test(path) && /\.(?:ant|heroui)-/.test(line)) report("e2e-selector");
  }
  if (path.endsWith(".tsx")) {
    for (const match of stripped.matchAll(/<div\b[^>]*\brole="dialog"[^>]*>/g)) {
      if (!/\bdata-focus-managed\b/.test(match[0])) {
        const lineNo = stripped.slice(0, match.index).split(/\r?\n/).length;
        errors.push("[dialog] " + path + ":" + lineNo);
      }
    }
  }
  return errors;
}

export function runWebChecks() {
  const errors = [];
  for (const folder of ["apps/web/src", "packages/modelIcons/src"]) {
    for (const entry of readdirSync(join(root, folder), { recursive: true, withFileTypes: true })) {
      if (!entry.isFile() || !/\.(vue|tsx?|jsx?|css|scss)$/.test(entry.name)) continue;
      const path = relative(root, join(entry.parentPath, entry.name)).split(sep).join("/");
      errors.push(...checkWebSource(read(path), path));
    }
  }
  if (existsSync(join(root, "tests/e2e/react"))) {
    for (const entry of readdirSync(join(root, "tests/e2e/react"), { recursive: true, withFileTypes: true })) {
      if (!entry.isFile() || !entry.name.endsWith(".ts")) continue;
      const path = relative(root, join(entry.parentPath, entry.name)).split(sep).join("/");
      errors.push(...checkWebSource(read(path), path));
    }
  }
  for (const file of ["package.json", "apps/web/package.json", "packages/modelIcons/package.json", "apps/web/index.html", "apps/web/vite.config.ts"]) {
    errors.push(...checkWebSource(read(file), file));
  }
  const html = read("apps/web/index.html");
  if (!/<script type="module" src="\/src\/main\.tsx">/.test(html) || html.match(/<script\b/g)?.length !== 1 ||
      !html.includes('id="root"') || !html.includes("<title>TakeOne</title>")) errors.push("[entry] apps/web/index.html");
  const pkg = JSON.parse(read("apps/web/package.json"));
  if (pkg.name !== "@toonflow/web" || !pkg.dependencies.react || !pkg.dependencies["react-dom"] ||
      !read("apps/web/vite.config.ts").includes("../../build/web")) errors.push("[entry] apps/web");
  if (existsSync(join(root, "apps/react/package.json")) || /apps\/react|:react\b|e2e\.react/.test(read("package.json"))) {
    errors.push("[entry] 仅保留 apps/web 和 build/web");
  }
  return errors;
}

if (pathToFileURL(process.argv[1]).href === import.meta.url) {
  for (const error of runWebChecks()) {
    console.error(error);
    process.exitCode = 1;
  }
}
