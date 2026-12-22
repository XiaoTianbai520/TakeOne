/**
 * 批量导入的浏览器来源收集：文件选择、文件夹选择、拖入文件/文件夹、粘贴图片。
 * 递归遍历基于最小化的 FileSystemEntry 结构，便于在无 DOM 环境下做纯逻辑单测。
 */
import type { ImportSourceKind } from "./assetImport";
import { mimeExtension } from "./assetSave";

export interface ImportFileLike {
  name: string;
  size: number;
  type?: string;
}

export interface CollectedImportFile<TFile extends ImportFileLike = ImportFileLike> {
  file: TFile;
  /** 相对路径，保留所选/拖入文件夹的层级（含顶层文件夹名）。 */
  relativePath: string;
  sourceKind: ImportSourceKind;
}

export interface FileSystemEntryLike {
  isFile: boolean;
  isDirectory: boolean;
  name: string;
}

export interface FileSystemFileEntryLike extends FileSystemEntryLike {
  file(success: (file: ImportFileLike) => void, error?: (error: unknown) => void): void;
}

export interface FileSystemDirectoryReaderLike {
  readEntries(success: (entries: FileSystemEntryLike[]) => void, error?: (error: unknown) => void): void;
}

export interface FileSystemDirectoryEntryLike extends FileSystemEntryLike {
  createReader(): FileSystemDirectoryReaderLike;
}

/** 浏览器 DataTransferItem 的最小子集（webkitGetAsEntry 需在事件回调内同步调用）。 */
export interface DataTransferItemLike {
  kind: string;
  type?: string;
  webkitGetAsEntry?: () => FileSystemEntryLike | null;
  getAsFile?: () => (ImportFileLike & { name?: string }) | null;
}

export interface WalkOptions<TFile extends ImportFileLike> {
  readFile?: (entry: FileSystemFileEntryLike) => Promise<TFile>;
}

function readFileEntry<TFile extends ImportFileLike>(entry: FileSystemFileEntryLike): Promise<TFile> {
  return new Promise<TFile>((resolve, reject) => {
    try {
      entry.file(
        file => resolve(file as TFile),
        error => reject(error ?? new Error("无法读取文件")),
      );
    } catch (error) {
      reject(error);
    }
  });
}

/** 读取目录全部批次（Chromium 的 readEntries 单次最多返回 100 项，需循环到空批次）。 */
function readAllDirectoryEntries(reader: FileSystemDirectoryReaderLike): Promise<FileSystemEntryLike[]> {
  return new Promise((resolve, reject) => {
    const all: FileSystemEntryLike[] = [];
    const step = (): void => {
      try {
        reader.readEntries(
          entries => {
            if (!entries || entries.length === 0) {
              resolve(all);
              return;
            }
            all.push(...entries);
            step();
          },
          error => reject(error ?? new Error("读取文件夹失败")),
        );
      } catch (error) {
        reject(error);
      }
    };
    step();
  });
}

/**
 * 递归遍历文件/文件夹条目，返回相对路径（包含条目自身名称）。
 * 单个文件读取出错或目录读取出错会整体拒绝，由调用方提示用户重试。
 */
export async function walkFileSystemEntry<TFile extends ImportFileLike = ImportFileLike>(
  entry: FileSystemEntryLike,
  options: WalkOptions<TFile> = {},
): Promise<Array<{ file: TFile; relativePath: string }>> {
  const readFile =
    options.readFile ?? ((target: FileSystemFileEntryLike) => readFileEntry<TFile>(target));
  const result: Array<{ file: TFile; relativePath: string }> = [];

  const visit = async (current: FileSystemEntryLike, prefix: string[]): Promise<void> => {
    const segments = [...prefix, current.name];
    if (current.isDirectory) {
      const children = await readAllDirectoryEntries(
        (current as FileSystemDirectoryEntryLike).createReader(),
      );
      for (const child of children) {
        await visit(child, segments);
      }
      return;
    }
    if (current.isFile) {
      const file = await readFile(current as FileSystemFileEntryLike);
      result.push({ file, relativePath: segments.join("/") });
    }
  };

  await visit(entry, []);
  return result;
}

type CapturedItem =
  | { kind: "entry"; entry: FileSystemEntryLike }
  | { kind: "file"; file: ImportFileLike }
  | null;

/**
 * 收集拖入的文件与文件夹。
 * 所有 webkitGetAsEntry()/getAsFile() 在函数首个 await 之前同步调用，
 * 避免异步遍历开始后 DataTransfer 已被浏览器回收导致拿不到条目。
 */
export async function collectDroppedItems<TFile extends ImportFileLike = ImportFileLike>(
  items: DataTransferItemLike[],
  options: WalkOptions<TFile> = {},
): Promise<CollectedImportFile<TFile>[]> {
  const captured: CapturedItem[] = (items ?? []).map(item => {
    if (!item || item.kind !== "file") return null;
    let entry: FileSystemEntryLike | null = null;
    if (typeof item.webkitGetAsEntry === "function") {
      try {
        entry = item.webkitGetAsEntry();
      } catch {
        entry = null;
      }
    }
    if (entry) return { kind: "entry", entry };
    let file: (ImportFileLike & { name?: string }) | null = null;
    if (typeof item.getAsFile === "function") {
      try {
        file = item.getAsFile();
      } catch {
        file = null;
      }
    }
    return file ? { kind: "file", file } : null;
  });

  const collected: CollectedImportFile<TFile>[] = [];
  for (const item of captured) {
    if (!item) continue;
    if (item.kind === "entry") {
      const walked = await walkFileSystemEntry<TFile>(item.entry, options);
      for (const part of walked) {
        collected.push({ file: part.file, relativePath: part.relativePath, sourceKind: "drop" });
      }
    } else {
      const file = item.file as TFile;
      const name = (file.name ?? "").trim() || "未命名文件";
      collected.push({ file, relativePath: name, sourceKind: "drop" });
    }
  }
  return collected;
}

function pad2(value: number): string {
  return String(value).padStart(2, "0");
}

/** 粘贴图片名称中的本地时间戳：YYYYMMDD-HHmmss。 */
export function pasteTimestamp(now: number): string {
  const date = new Date(now);
  return (
    `${date.getFullYear()}${pad2(date.getMonth() + 1)}${pad2(date.getDate())}` +
    `-${pad2(date.getHours())}${pad2(date.getMinutes())}${pad2(date.getSeconds())}`
  );
}

export function pasteImageName(index: number, mimeType: string | null | undefined, now: number): string {
  return `粘贴图片-${pasteTimestamp(now)}-${index}.${mimeExtension(mimeType)}`;
}

/** 从剪贴板数据中收集图片文件；文本、HTML 等其他条目会被忽略。 */
export function collectPastedImages<TFile extends ImportFileLike = ImportFileLike>(
  items: DataTransferItemLike[],
  now: number,
): CollectedImportFile<TFile>[] {
  const collected: CollectedImportFile<TFile>[] = [];
  let index = 0;
  for (const item of items ?? []) {
    if (!item || item.kind !== "file") continue;
    let file: (ImportFileLike & { name?: string }) | null = null;
    if (typeof item.getAsFile === "function") {
      try {
        file = item.getAsFile();
      } catch {
        file = null;
      }
    }
    if (!file) continue;
    const mime = (item.type || file.type || "").trim().toLowerCase();
    if (!mime.startsWith("image/")) continue;
    index += 1;
    const name = pasteImageName(index, mime, now);
    collected.push({ file: file as TFile, relativePath: name, sourceKind: "paste" });
  }
  return collected;
}

/** 文件 <input> 选择结果转导入候选：文件夹选择优先使用 webkitRelativePath 保留层级。 */
export function filesFromFileList<TFile extends ImportFileLike & { webkitRelativePath?: string }>(
  files: ArrayLike<TFile>,
  sourceKind: "files" | "folder",
): CollectedImportFile<TFile>[] {
  const out: CollectedImportFile<TFile>[] = [];
  const length = files?.length ?? 0;
  for (let index = 0; index < length; index += 1) {
    const file = files[index];
    if (!file) continue;
    const relative = (file.webkitRelativePath ?? "").trim() || file.name;
    out.push({ file, relativePath: relative, sourceKind });
  }
  return out;
}
