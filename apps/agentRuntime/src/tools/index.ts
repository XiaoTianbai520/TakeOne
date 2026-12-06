import { t } from "@/lib/messages";
import { listMediaModels, generateMedia } from "@/media/generation";
import { createWorkspaceFfmpeg } from "@/utils/ffmpeg";
import { importImage } from "@/utils/workspace/chatImages";
import { basename, dirname, join, relative, resolve } from "node:path";
import { access, constants, copyFile, lstat, mkdir, readFile, readdir, rm, rmdir, stat, withFileAccess } from "@toonflow/file";
import {
  defineTool, createReadToolDefinition, createWriteToolDefinition, createEditToolDefinition, createLsToolDefinition,
  detectSupportedImageMimeTypeFromFile, type ToolDefinition,
} from "@earendil-works/pi-coding-agent";
import type { CanvasAuthorizationScope, CanvasContext, QuestionContext, ToolContext, ToolFiles } from "./types";
import conf from "@/utils/conf";
import { builtinSkillDirectories, directory as personalSkillsDirectory } from "@/utils/skills/files";
import { isWithin, resolveWorkspacePath, writeWorkspaceFile, renameWorkspaceFile, lockWorkspaceFiles, protectWorkspaceRoot } from "@/utils/workspace/files";
import askUser from "./askUser";
import canvasTools from "./canvas";
import mediaGeneration from "./mediaGeneration";
import workspace from "./workspace";
import assetOperator from "./assetOperator";
import skillOperator from "./skillOperator";
import ffmpeg from "./ffmpeg";
import webSearch from "./webSearch";
import webFetch from "./webFetch";
import { createMemoryTool } from "./memory";
import { isMemoryEnabled } from "@/utils/personalization";
import { authorizeMediaGeneration } from "./mediaGeneration/authorization";
import { createAuthorizedCanvas, createCanvasAuthorizationScope } from "./canvas/authorization";
import { createSkillContext } from "@/agent/skills";
import { createAssetContext } from "@/agent/assets";
import { readDocument } from "@/utils/documents";

export { createMemoryTool } from "./memory";
export { createSubAgentTool } from "./subAgent";
export { createReportTool } from "./report";
export { createCanvasAuthorizationScope } from "./canvas/authorization";

const toolPackages = { askUser, canvas: canvasTools, mediaGeneration, workspace, assetOperator, skillOperator, ffmpeg, webSearch, webFetch };

export function createAgentToolContext(
  cwd: string,
  config: Record<string, unknown> = {},
  canvas?: CanvasContext,
  question?: QuestionContext,
  workspaceAvailable = true,
  canvasAuthorization?: CanvasAuthorizationScope,
): ToolContext {
  const skillReadRoots = [personalSkillsDirectory(), ...builtinSkillDirectories];
  const requireWorkspace = () => { if (!workspaceAvailable) throw new Error("此对话未提供工作目录，无法使用文件或媒体操作"); };
  const resolvePath = async (path: string, readOnly = false) => {
    requireWorkspace();
    const absolute = resolve(cwd, path);
    const root = (readOnly ? skillReadRoots.find(directory => isWithin(directory, absolute)) : undefined) ?? cwd;
    return (await resolveWorkspacePath(root, relative(root, absolute), true)).path;
  };
  const withWritePaths = async (paths: string[], operation: (targets: string[]) => Promise<void>) => {
    const targets = await Promise.all(paths.map(path => resolvePath(path)));
    const release = lockWorkspaceFiles(targets);
    try { await operation(targets); }
    finally { release(); }
  };
  const files: ToolFiles = {
    importImage: url => { requireWorkspace(); return importImage(cwd, url); },
    readFile: async (path, readOnly = false) => readFile(await resolvePath(path, readOnly)),
    access: async (path, readOnly = false) => access(await resolvePath(path, readOnly)),
    stat: async (path, readOnly = false) => stat(await resolvePath(path, readOnly)),
    readdir: async (path, readOnly = false) => readdir(await resolvePath(path, readOnly)),
    detectImageMimeType: async (path, readOnly = false) => {
      const target = await resolvePath(path, readOnly);
      return withFileAccess([target], "read", () => detectSupportedImageMimeTypeFromFile(target));
    },
    writeFile: (path, content, exclusive = false) => withWritePaths([path], async ([target]) => {
      await writeWorkspaceFile(target, content, exclusive);
    }),
    mkdir: async (path, recursive = false) => {
      const target = await resolvePath(path);
      // ACT: 递归创建已有目录无需修改，锁父目录会与 Agent 自己持有的会话文件锁冲突。
      if (recursive && (await stat(target).catch((error: NodeJS.ErrnoException) => {
        if (error.code === "ENOENT") return null;
        throw error;
      }))?.isDirectory()) return;
      const release = lockWorkspaceFiles([target]);
      try { await mkdir(target, { recursive }); }
      finally { release(); }
    },
    rename: (path, target) => withWritePaths([path, target], async ([source, destination]) => {
      protectWorkspaceRoot(cwd, source);
      protectWorkspaceRoot(cwd, destination);
      await renameWorkspaceFile(source, resolve(dirname(destination), basename(resolve(cwd, target))));
    }),
    remove: (path, recursive = false) => withWritePaths([path], async ([target]) => {
      protectWorkspaceRoot(cwd, target);
      if ((await lstat(target)).isDirectory() && !recursive) await rmdir(target);
      else await rm(target, { recursive });
    }),
    copyFile: (path, target, exclusive = false) => withWritePaths([path, target], async ([source, destination]) => {
      await copyFile(source, destination, exclusive ? constants.COPYFILE_EXCL : 0);
    }),
  };
  const authScope = canvas ? (canvasAuthorization ?? createCanvasAuthorizationScope()) : undefined;
  return {
    cwd, config, files, resolvePath, writeFile: files.writeFile, canvas: canvas ? createAuthorizedCanvas(cwd, canvas, question, authScope) : undefined, canvasAuthorization: authScope, question,
    skills: workspaceAvailable ? createSkillContext(cwd) : undefined, assets: workspaceAvailable ? createAssetContext(cwd) : undefined,
    ffmpeg: signal => { requireWorkspace(); return createWorkspaceFfmpeg(cwd, signal); },
    media: workspaceAvailable ? {
      listModels: listMediaModels,
      generateImage: async (request, signal, callId) => {
        await authorizeMediaGeneration(cwd, question, callId, "image", request, signal);
        return generateMedia(cwd, "image", request, signal);
      },
      generateVideo: async (request, signal, callId) => {
        await authorizeMediaGeneration(cwd, question, callId, "video", request, signal);
        return generateMedia(cwd, "video", request, signal);
      },
      generateAudio: async (request, signal, callId) => {
        await authorizeMediaGeneration(cwd, question, callId, "audio", request, signal);
        return generateMedia(cwd, "audio", request, signal);
      },
    } : undefined,
    sdk: {
      defineTool, createWriteToolDefinition, createEditToolDefinition, createLsToolDefinition,
      createReadToolDefinition: (directory, options) => {
        const operations = options?.operations ?? {
          readFile: (path: string) => files.readFile(path, true),
          access: (path: string) => files.access(path, true),
          detectImageMimeType: (path: string) => files.detectImageMimeType(path, true),
        };
        const tool = createReadToolDefinition(directory, { ...options, operations: {
          ...operations,
          readFile: async path => readDocument(path, await operations.readFile(path)),
        } });
        return { ...tool, description: `${tool.description}\nHTML、Markdown、JSON、XML、配置和代码文件读取原文；Office、OpenDocument、RTF、EPUB、CSV、PDF 在本地解析为 Markdown。offset/limit 对应读取后的行。扫描 PDF 需要先做 OCR。` };
      },
      detectSupportedImageMimeTypeFromFile: path => files.detectImageMimeType(path, true),
    },
  };
}

export async function createAgentTools(
  cwd: string,
  canvas?: CanvasContext,
  question?: QuestionContext,
  canvasAuthorization?: CanvasAuthorizationScope,
): Promise<ToolDefinition[]> {
  const tools: ToolDefinition[] = isMemoryEnabled() ? [createMemoryTool()] : [];
  const names = new Set(tools.map(tool => tool.name));
  const context = createAgentToolContext(cwd, {}, canvas, question, true, canvasAuthorization);
  const configurations = conf.get("toolConfigs", {});
  for (const [name, toolPackage] of Object.entries(toolPackages)) {
    const config = toolPackage.validateConfig(Object.hasOwn(configurations, name) ? configurations[name] : {});
    const definitions = await toolPackage.createTools({ ...context, config });
    for (const tool of definitions) {
      if (!tool.name || typeof tool.execute !== "function") throw new Error(t`${name} 返回了无效的工具`);
      if (names.has(tool.name)) throw new Error(t`工具名称重复：${tool.name}`);
      names.add(tool.name);
      tools.push(tool);
    }
  }
  return tools;
}
