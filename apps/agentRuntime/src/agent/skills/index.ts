import { t } from "@/lib/messages";
import { lstatSync, mkdir, readFile, realpathSync, readdirSync, stat } from "@toonflow/file";
import { basename, dirname, join, relative, sep } from "node:path";
import { loadSkills, parseFrontmatter } from "@earendil-works/pi-coding-agent";
import type { SkillContext, SkillLocation, SkillScope } from "@/tools/types";
import { userDirectory } from "@/utils/context";
import { builtinSkillDirectories, directory, isEnabled } from "@/utils/skills/files";
import { isWithin, lockWorkspaceFiles, resolveWorkspacePath, writeWorkspaceFile } from "@/utils/workspace/files";

function skillFiles(root: string, includeLooseFiles: boolean): string[] {
  const info = lstatSync(root, { throwIfNoEntry: false });
  if (!info?.isDirectory() || info.isSymbolicLink()) return [];
  const actualRoot = realpathSync(root);
  if (!isWithin(root, actualRoot)) return [];

  function scan(folder: string): string[] {
    const entries = readdirSync(folder, { withFileTypes: true });
    const manifest = entries.find(entry => entry.name === "SKILL.md" && entry.isFile());
    if (manifest) return [join(folder, manifest.name)];

    return entries.flatMap(entry => {
      if (entry.name.startsWith(".") || entry.name === "node_modules") return [];
      const path = join(folder, entry.name);
      if (entry.isDirectory()) return scan(path);
      return includeLooseFiles && folder === root && entry.isFile() && entry.name.endsWith(".md") ? [path] : [];
    });
  }

  return scan(root);
}

function workspaceSkillsDirectory(cwd: string) {
  return join(cwd, ".agents", "skills");
}

export function loadAgentSkills(cwd: string, scope?: SkillScope) {
  if (scope !== undefined && scope !== "workspace" && scope !== "global") throw new Error("技能范围无效");
  const projectDirectory = workspaceSkillsDirectory(cwd);
  const globalDirectories = [directory(), ...builtinSkillDirectories];
  const result = loadSkills({
    cwd,
    agentDir: join(cwd, ".agent"),
    includeDefaults: false,
    // 同名技能依次取项目、个人、内置版本。只把沙箱内的普通文件交给 SDK 解析。
    skillPaths: [
      ...(scope !== "global" ? skillFiles(projectDirectory, true) : []),
      ...(scope !== "workspace" ? globalDirectories.flatMap(root => skillFiles(root, root === directory())) : []),
    ],
  });
  result.skills = result.skills.filter(skill => isWithin(projectDirectory, skill.filePath) || isEnabled(skill.name));
  return result;
}

export function createSkillContext(cwd: string): SkillContext {
  const projectDirectory = workspaceSkillsDirectory(cwd);
  const skillScope = (filePath: string): SkillScope => isWithin(projectDirectory, filePath) ? "workspace" : "global";
  const builtinRoot = (filePath: string) => builtinSkillDirectories.find(root => isWithin(root, filePath));

  async function locate(request: SkillLocation, action: "read" | "create" | "update") {
    const create = action === "create";
    const scope = create ? request.scope ?? "workspace" : request.scope;
    const skill = loadAgentSkills(cwd, scope).skills.find(skill => skill.name === request.name);
    if (!skill && !create) throw new Error(t`技能不存在：${request.name}`);
    if (!skill && (request.name.length > 64 || !/^[a-z][a-zA-Z0-9]*$/.test(request.name))) throw new Error("新技能名称必须为不超过 64 字符的小驼峰");
    const targetScope = scope ?? skillScope(skill!.filePath);
    const builtin = skill && builtinRoot(skill.filePath);
    if (builtin && action !== "read") throw new Error("内置技能只读，请在个人技能中安装要编辑的版本");
    const root = builtin ?? (targetScope === "workspace" ? cwd : userDirectory());
    const { path: scopeDirectory } = await resolveWorkspacePath(root, builtin ? "" : targetScope === "workspace" ? ".agents/skills" : "skills", true);
    const baseDirectory = skill?.baseDir ?? join(scopeDirectory, request.name);
    if (!isWithin(scopeDirectory, baseDirectory)) throw new Error("技能目录超出指定范围");
    const { path: skillDirectory } = await resolveWorkspacePath(scopeDirectory, relative(scopeDirectory, baseDirectory), true);
    const path = request.path ?? (skill ? basename(skill.filePath) : "SKILL.md");
    const { path: target } = await resolveWorkspacePath(skillDirectory, path, true);
    const filePath = relative(skillDirectory, target).split(sep).join("/");
    if (!skill && filePath !== "SKILL.md") throw new Error("请先创建技能的 SKILL.md，再添加参考资料");
    return { name: request.name, scope: targetScope, path: filePath, target, manifest: basename(target).toLowerCase() === "skill.md" || target === skill?.filePath };
  }

  async function write(request: SkillLocation & { content: string }, create: boolean, signal?: AbortSignal) {
    signal?.throwIfAborted();
    const { target, manifest, ...document } = await locate(request, create ? "create" : "update");
    if (manifest) {
      const { frontmatter } = parseFrontmatter(request.content);
      if (frontmatter.name !== request.name || typeof frontmatter.description !== "string" || !frontmatter.description.trim()) {
        throw new Error("SKILL.md 必须包含匹配的 name 和非空 description");
      }
    }
    const release = lockWorkspaceFiles([target]);
    try {
      if (!create && !(await stat(target)).isFile()) throw new Error("只能修改已有的普通文件");
      signal?.throwIfAborted();
      if (create) await mkdir(dirname(target), { recursive: true });
      signal?.throwIfAborted();
      await writeWorkspaceFile(target, request.content, create);
      return document;
    } finally { release(); }
  }

  return {
    list: scope => loadAgentSkills(cwd, scope).skills.map(({ name, description, filePath, disableModelInvocation }) => ({
      name, description, filePath, disableModelInvocation, scope: skillScope(filePath), readOnly: Boolean(builtinRoot(filePath)),
    })),
    async read(request, signal) {
      signal?.throwIfAborted();
      const { target, manifest, ...document } = await locate(request, "read");
      if (!(await stat(target)).isFile()) throw new Error("只能读取普通文件");
      return { ...document, content: await readFile(target, { encoding: "utf8", signal }) };
    },
    create: (request, signal) => write(request, true, signal),
    update: (request, signal) => write(request, false, signal),
  };
}
