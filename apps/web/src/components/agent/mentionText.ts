import type { AgentMention } from "./types";

/** 素材库引用的稳定标识；旧版全局素材没有 assetId。 */
export function mentionLibraryAssetId(mention: AgentMention): string | undefined {
  if (mention.source.kind !== "asset") return undefined;
  const assetId = mention.source.assetId;
  return typeof assetId === "string" && assetId.trim() ? assetId : undefined;
}

export function isLibraryAssetMention(mention: AgentMention): boolean {
  return mentionLibraryAssetId(mention) !== undefined;
}

export function mentionLibraryAssetUrl(assetId: string, variant: "raw" | "thumbnail" | "preview" = "raw"): string {
  return `/api/asset-library/assets/${encodeURIComponent(assetId)}/${variant}`;
}

export function mentionName(mention: AgentMention) {
  if (mention.source.kind === "canvas") return `${mention.source.canvasName} / ${mention.label}`;
  return `${isLibraryAssetMention(mention) ? "素材库" : "全局素材"} / ${mention.label}`;
}

/** 引用媒体内容时按稳定 assetId 解析素材库原件；旧引用退回历史值。 */
export function mentionMediaUrl(mention: AgentMention): string | undefined {
  const libraryAssetId = mentionLibraryAssetId(mention);
  if (libraryAssetId) return mentionLibraryAssetUrl(libraryAssetId, "raw");
  const value = mention.value as { url?: unknown } | null;
  return typeof value?.url === "string" && value.url ? value.url : undefined;
}

export function mentionThumbnailProps(mention: AgentMention) {
  const value = mention.value as { url?: unknown; mimeType?: unknown } | null;
  const libraryAssetId = mentionLibraryAssetId(mention);
  if (libraryAssetId) {
    return {
      thumbnail: ["IMAGE", "MASK", "VIDEO"].includes(mention.dataType) && typeof value?.mimeType === "string"
        ? { url: mentionLibraryAssetUrl(libraryAssetId, "thumbnail"), mimeType: value.mimeType } : undefined,
      globalAsset: false,
      libraryAssetId,
    };
  }
  return {
    thumbnail: ["IMAGE", "MASK", "VIDEO"].includes(mention.dataType) && typeof value?.url === "string" && typeof value.mimeType === "string"
      ? { url: value.url, mimeType: value.mimeType } : undefined,
    globalAsset: mention.source.kind === "asset" && value?.url === mention.source.path,
    libraryAssetId: undefined,
  };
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
