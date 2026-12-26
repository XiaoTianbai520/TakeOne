import { Button } from "@heroui/react";
import { Copy } from "lucide-react";
import { useState } from "react";
import type { Snapshot } from "./references";
import type { Saved } from "./personal";
import { mediaNames, type Upload } from "./upload";

export const generationUrl = "/api/asset-library/generation-history";

type Generation = Pick<Upload, "id" | "version" | "projectId" | "projectName" | "displayName" |
  "mediaType" | "mimeType" | "durationMs" | "hasThumbnail"> & {
  creator: string | null;
  assistant: boolean;
  generatedAt: string;
};

export type MediaItem = Generation | Upload | Saved;

export function itemName(item: MediaItem) {
  return "uploadedAt" in item && item.fileName ? item.fileName : item.displayName;
}

const parameters = {
  ratio: "画面比例", size: "分辨率", resolution: "分辨率", n: "请求张数",
  duration: "时长", generateAudio: "生成声音", voice: "音色", sampleRate: "采样率",
  speed: "语速", volume: "音量", pitch: "音调", language: "语言", format: "格式",
  negativePrompt: "反向提示词", seed: "种子", steps: "步数",
};

type Work = Snapshot & {
  originalPrompt: string | null;
  modelLabel: string | null;
  parameters: Partial<Record<keyof typeof parameters, string | boolean | number>> & { other?: Record<string, string | number | boolean> };
};

export type GenerationDetail = ((Generation & { canDelete: boolean }) | Saved) & Work;

export function generationFields(item: GenerationDetail) {
  const fields = "savedAt" in item ? [
    ["保存时间", new Date(item.savedAt).toLocaleString("zh-CN", { hour12: false })],
    ["个人文件夹", item.folderName ?? "根目录"],
  ] : [
    ["创作者", (item.creator ?? "已注销用户") + (item.assistant ? "（助手代为生成）" : "")],
    ["生成时间", new Date(item.generatedAt).toLocaleString("zh-CN", { hour12: false })],
    ["来源项目", item.projectName],
  ];
  fields.push(["文件类型", mediaNames[item.mediaType]], ["模型", item.modelLabel ?? "未记录"]);
  for (const key of Object.keys(parameters) as (keyof typeof parameters)[]) {
    const value = item.parameters[key];
    if (value == null || value === "") continue;
    const unit = key === "duration" ? " 秒" : key === "sampleRate" ? " Hz" : "";
    fields.push([parameters[key], typeof value === "boolean" ? (value ? "是" : "否") : value + unit]);
  }
  for (const [key, value] of Object.entries(item.parameters.other ?? {})) {
    fields.push(["工作流参数", key + " · " + String(value)]);
  }
  return fields;
}

export function OriginalPrompt({ prompt }: { prompt: string | null }) {
  const [status, report] = useState("");
  if (prompt == null) return <div><dt>原始提示词</dt><dd className="text-muted">未记录</dd></div>;
  async function copy(text: string) {
    try {
      await navigator.clipboard.writeText(text);
      report("已复制");
    } catch {
      report("复制失败，请手动选取原文");
    }
  }
  return <div>
    <dt className="mb-2 flex items-center justify-between text-xs text-muted">原始提示词
      <Button size="sm" variant="secondary" onPress={() => void copy(prompt)}><Copy size={14} />复制提示词</Button>
    </dt>
    {status && <p role="status" className="mb-1 text-xs text-muted">{status}</p>}
    <dd aria-label="提示词原文" tabIndex={0}
      className="max-h-36 overflow-y-auto rounded-xl bg-default p-3 leading-6 whitespace-pre-wrap wrap-anywhere select-text">{prompt}</dd>
  </div>;
}
