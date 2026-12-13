import type { AgentToolCall } from "../types";

const assetActions: Record<string, string> = {
  createFolder: "新建资产文件夹", move: "移动资产", rename: "重命名资产",
  setTags: "更新资产标签", importToProject: "导入项目资产",
};
const toolNames: Record<string, string> = {
  listDocuments: "查找项目文档", readDocument: "读取文档", createDocument: "新建文档", editDocument: "修改文档",
  searchAssets: "搜索资产库", manageAsset: "整理资产", generateImage: "生成图片", generateVideo: "生成视频",
  generateAudio: "生成音频", ffmpeg: "合成音视频", ffprobe: "读取媒体信息",
  listMediaModels: "查询媒体模型", askUser: "等待用户确认", subAgent: "委派创作任务",
};
const assetWriters = new Set(["generateImage", "generateVideo", "generateAudio", "ffmpeg", "manageAsset"]);

export function semanticToolName(tool: AgentToolCall) {
  if (tool.name === "manageAsset") return assetActions[String(tool.args?.action)] ?? toolNames.manageAsset;
  return toolNames[tool.name];
}

export function parseToolResult(result: unknown): unknown {
  if (typeof result !== "string") return result;
  try {
    const parsed: unknown = JSON.parse(result);
    // 工具返回的 JSON 文本可被事件桥序列化为带引号的字符串。
    return typeof parsed === "string" && /^[\[{]/.test(parsed.trim()) ? JSON.parse(parsed) : parsed;
  } catch { return undefined; }
}

export function semanticToolRows(tool: AgentToolCall) {
  if (tool.status !== "success" || !semanticToolName(tool)) return [];
  const result = parseToolResult(tool.result);
  return (Array.isArray(result) ? result : [result]).flatMap(value => {
    if (!value || typeof value !== "object") return [];
    const row = value as Record<string, unknown>;
    const docId = typeof row.docId === "string" ? row.docId : undefined;
    const assetId = typeof row.assetId === "string" ? row.assetId : undefined;
    const folderId = typeof row.folderId === "string" ? row.folderId : undefined;
    if (!docId && !assetId && !folderId) return [];
    return [{ docId, assetId, folderId, title: typeof row.title === "string" ? row.title : typeof row.name === "string" ? row.name : docId ? "查看文档" : assetId ? "查看资产" : "文件夹已创建",
      mediaType: typeof row.mediaType === "string" ? row.mediaType : undefined,
      tags: Array.isArray(row.tags) ? row.tags.filter((tag): tag is string => typeof tag === "string") : [] }];
  });
}

export function toolProjectChanges(tool: AgentToolCall) {
  if (tool.status !== "success") return;
  if (tool.name === "createDocument" || tool.name === "editDocument") return { documents: true };
  if (!assetWriters.has(tool.name)) return;
  if (tool.name !== "manageAsset" || tool.args?.action === "importToProject") return { projectAssets: true };
  if (tool.args?.action === "createFolder") return tool.args.targetScope === "personal" ? { personalAssets: true } : { projectAssets: true };
  return { projectAssets: true, personalAssets: true };
}
