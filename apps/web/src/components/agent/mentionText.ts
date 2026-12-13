import type { AgentMention } from "./types";

export function mentionName(mention: AgentMention) {
  return `${mention.source.kind === "asset" ? (mention.source.scope === "personal" ? "个人资产" : "项目资产") : mention.source.canvasName} / ${mention.label}`;
}

export function mentionThumbnailProps(mention: AgentMention) {
  const value = mention.value as { assetId?: unknown; mimeType?: unknown } | null;
  return {
    thumbnail: ["IMAGE", "MASK", "VIDEO"].includes(mention.dataType) && typeof value?.assetId === "string" && typeof value.mimeType === "string"
      ? { assetId: value.assetId, mimeType: value.mimeType } : undefined,
  };
}

export function logicalMention(mention: AgentMention): AgentMention {
  const { id, label, dataType, value, source } = mention;
  const media = value && typeof value === "object" ? value as { assetId?: string; mimeType?: string } : undefined;
  if ((source.kind === "asset" && !source.assetId) || (media && !media.assetId)) {
    throw new Error("请重新选择旧对话中的引用");
  }
  return { id, label, dataType, source: source.kind === "asset" ? { kind: "asset", assetId: source.assetId, scope: source.scope } : source,
    value: media ? { assetId: media.assetId, mimeType: media.mimeType } : value };
}

export function mentionParts(content: string, mentions: AgentMention[] = []) {
  const byId = new Map(mentions.map(mention => [mention.id, mention]));
  return content.split(/(\{\{mention:[^{}]+\}\})/g).filter(Boolean).map(text => {
    const id = /^\{\{mention:([^{}]+)\}\}$/.exec(text)?.[1];
    return { text, mention: id ? byId.get(id) : undefined };
  });
}

export function mentionPlainText(content: string, mentions?: AgentMention[]) {
  return mentionParts(content, mentions).map(part => part.mention ? `@${mentionName(part.mention)}` : part.text).join("");
}
