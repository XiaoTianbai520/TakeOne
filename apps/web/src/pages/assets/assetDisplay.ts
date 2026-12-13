import axios from "axios";
import type { AssetFolder, AssetItemVO, AssetTag } from "@/lib/assetsApi";

export const mediaNames = { all: "全部", image: "图片", video: "视频", audio: "音频" };
const presetColors: Record<string, string> = {
  character: "var(--tf-type-image)", scene: "var(--tf-type-video)", prop: "var(--tf-type-text)",
  storyboard: "var(--tf-accent)", final_cut: "var(--tf-type-audio)",
};

export function tagColor(tag: AssetTag) {
  return presetColors[tag.presetKey ?? ""] ?? tag.color ?? "var(--tf-text-2)";
}

export function flattenFolders(folders: AssetFolder[]): AssetFolder[] {
  return folders.flatMap(folder => [folder, ...flattenFolders(folder.children)]);
}

export function folderTrail(folders: AssetFolder[], id: string | null) {
  const names: string[] = [];
  while (id && names.length < 5) {
    const folder = folders.find(item => item.id === id);
    if (!folder) break;
    names.unshift(folder.name);
    id = folder.parentId;
  }
  return names.join(" › ") || "根目录";
}

export function displayName(name: string) {
  return name.replace(/\.(png|jpe?g|webp|gif|bmp|avif|mp4|webm|mov|mkv|m4v|mp3|wav|ogg|m4a|aac|flac|opus)$/i, "") || "未命名资产";
}

export function resolution(item: AssetItemVO) {
  return item.width && item.height ? `${item.width} × ${item.height}` : mediaNames[item.mediaType];
}

export function duration(ms: number | null) {
  if (ms === null) return "--:--";
  const seconds = Math.floor(ms / 1000);
  return [Math.floor(seconds / 60), seconds % 60].map(value => String(value).padStart(2, "0")).join(":");
}

export function fileSize(bytes: number) {
  if (bytes < 1024) return bytes + " B";
  return bytes < 1048576 ? (bytes / 1024).toFixed(1) + " KB" : (bytes / 1048576).toFixed(1) + " MB";
}

export function dateText(value: string | null) {
  return value ? new Date(value).toLocaleString("sv-SE", { dateStyle: "short", timeStyle: "short" }) : "—";
}

export function assetError(error: unknown) {
  if (!axios.isAxiosError(error)) return "操作失败，请重试";
  if (error.response?.data?.data?.code === "FOLDER_DEPTH_EXCEEDED") return "文件夹最多嵌套 5 层";
  switch (error.response?.status) {
    case 400: return "操作无效，请检查名称或目标位置";
    case 401: return "请重新登录";
    case 403: return "没有操作权限";
    case 404: return "内容已不存在，请刷新后重试";
    case 409: return "内容冲突，请检查是否重名";
    case 413: return "文件超过大小限制";
    case 415: return "格式不支持或文件内容与格式不符";
    default: return "请求失败，请稍后重试";
  }
}
