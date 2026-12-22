import { describe, expect, it, vi } from "vitest";
import {
  collectDroppedItems,
  collectPastedImages,
  filesFromFileList,
  pasteImageName,
  walkFileSystemEntry,
  type DataTransferItemLike,
  type FileSystemDirectoryEntryLike,
  type FileSystemDirectoryReaderLike,
  type FileSystemEntryLike,
  type FileSystemFileEntryLike,
  type ImportFileLike,
} from "@/components/assetLibrary/assetImportSources";

interface FakeFile extends ImportFileLike {
  content: string;
}

function fakeFile(name: string, content = name): FakeFile {
  return { name, size: content.length, type: "", content };
}

function fakeFileEntry(name: string, content = name): FileSystemFileEntryLike {
  return {
    isFile: true,
    isDirectory: false,
    name,
    file(success) {
      success(fakeFile(name, content));
    },
  };
}

function fakeDirEntry(name: string, batches: FileSystemEntryLike[][], onRead?: () => void): FileSystemDirectoryEntryLike {
  return {
    isFile: false,
    isDirectory: true,
    name,
    createReader(): FileSystemDirectoryReaderLike {
      let cursor = 0;
      return {
        readEntries(success) {
          onRead?.();
          const batch = batches[cursor] ?? [];
          cursor += 1;
          success(batch);
        },
      };
    },
  };
}

/** 项目A/分镜/{01.png,02.png}、项目A/README.md、项目A/空文件夹；分镜目录分两批读出。 */
function projectTree(): FileSystemDirectoryEntryLike {
  const shots = fakeDirEntry("分镜", [[fakeFileEntry("01.png", "one"), fakeFileEntry("02.png", "two")], []]);
  const root = fakeDirEntry("项目A", [
    [shots],
    [fakeFileEntry("README.md", "readme"), fakeDirEntry("空文件夹", [[]])],
    [],
  ]);
  return root;
}

describe("拖入/文件夹条目递归遍历", () => {
  it("目录树按相对层级扁平化，保留根目录名并跳过空文件夹", async () => {
    const files = await walkFileSystemEntry(projectTree());
    expect(files.map(item => item.relativePath)).toEqual([
      "项目A/分镜/01.png",
      "项目A/分镜/02.png",
      "项目A/README.md",
    ]);
    expect(files.map(item => (item.file as FakeFile).content)).toEqual(["one", "two", "readme"]);
  });

  it("顶层单个文件保留自身文件名", async () => {
    const files = await walkFileSystemEntry(fakeFileEntry("solo.png"));
    expect(files.map(item => item.relativePath)).toEqual(["solo.png"]);
    expect((files[0].file as FakeFile).content).toBe("solo.png");
  });

  it("目录读取出错或文件读取出错时整体拒绝，不吞掉错误", async () => {
    const brokenDir: FileSystemDirectoryEntryLike = {
      isFile: false,
      isDirectory: true,
      name: "坏目录",
      createReader() {
        return {
          readEntries(_success, error) {
            error?.(new Error("读取失败"));
          },
        };
      },
    };
    await expect(walkFileSystemEntry(brokenDir)).rejects.toThrow("读取失败");
    const brokenFile: FileSystemFileEntryLike = {
      isFile: true,
      isDirectory: false,
      name: "坏文件.png",
      file(_success, error) {
        error?.(new Error("无法读取文件"));
      },
    };
    await expect(walkFileSystemEntry(brokenFile)).rejects.toThrow("无法读取文件");
  });
});

describe("拖入数据收集", () => {
  it("在首次 await 前同步抓取全部 webkitGetAsEntry，兼容 DataTransfer 失效", async () => {
    const calls: string[] = [];
    const items: DataTransferItemLike[] = [
      {
        kind: "file",
        webkitGetAsEntry: () => {
          calls.push("dir");
          return projectTree();
        },
      },
      { kind: "string", type: "text/plain", webkitGetAsEntry: () => null },
      {
        kind: "file",
        webkitGetAsEntry: () => {
          calls.push("solo");
          return fakeFileEntry("note.txt", "hello");
        },
      },
    ];
    const pending = collectDroppedItems(items);
    // 调用返回后（微任务尚未执行前）所有 entry 已被同步取出
    expect(calls).toEqual(["dir", "solo"]);
    const collected = await pending;
    expect(collected.map(c => c.relativePath)).toEqual([
      "项目A/分镜/01.png",
      "项目A/分镜/02.png",
      "项目A/README.md",
      "note.txt",
    ]);
    expect(collected.every(c => c.sourceKind === "drop")).toBe(true);
  });

  it("缺少 webkitGetAsEntry 时回退 getAsFile，仍按拖入处理", async () => {
    const items: DataTransferItemLike[] = [
      { kind: "string", getAsFile: () => null },
      {
        kind: "file",
        getAsFile: () => {
          const file = fakeFile("fallback.png", "fb");
          return Object.assign(file, { type: "image/png" });
        },
      },
      { kind: "file", getAsFile: () => null },
      {
        kind: "file",
        webkitGetAsEntry: () => null,
        getAsFile: () => fakeFile("plain.png", "pl"),
      },
    ];
    const collected = await collectDroppedItems(items);
    expect(collected.map(c => c.relativePath)).toEqual(["fallback.png", "plain.png"]);
    expect(collected.every(c => c.sourceKind === "drop")).toBe(true);
  });
});

describe("粘贴图片与文件选择", () => {
  const now = new Date(2026, 11, 22, 19, 30, 15).getTime();

  it("生成带时间戳与序号的粘贴图片名称", () => {
    expect(pasteImageName(1, "image/png", now)).toBe("粘贴图片-20261222-193015-1.png");
    expect(pasteImageName(2, "image/jpeg", now)).toBe("粘贴图片-20261222-193015-2.jpg");
    expect(pasteImageName(3, "image/webp", now)).toBe("粘贴图片-20261222-193015-3.webp");
    expect(pasteImageName(4, "image/bmp", now)).toBe("粘贴图片-20261222-193015-4.bmp");
  });

  it("仅收集剪贴板中的图片文件并忽略文本与其他条目", () => {
    const png = Object.assign(fakeFile("image.png", "png-bytes"), { type: "image/png" });
    const jpg = Object.assign(fakeFile("", "jpg-bytes"), { type: "image/jpeg" });
    const txt = Object.assign(fakeFile("note.txt", "hello"), { type: "text/plain" });
    const items: DataTransferItemLike[] = [
      { kind: "string", type: "text/plain", getAsFile: () => null },
      { kind: "file", type: "image/png", getAsFile: () => png },
      { kind: "file", type: "text/plain", getAsFile: () => txt },
      { kind: "file", type: "image/jpeg", getAsFile: () => jpg },
      { kind: "file", type: "image/png", getAsFile: () => null },
    ];
    const collected = collectPastedImages(items, now);
    expect(collected.map(c => c.relativePath)).toEqual([
      "粘贴图片-20261222-193015-1.png",
      "粘贴图片-20261222-193015-2.jpg",
    ]);
    expect(collected.map(c => c.file)).toEqual([png, jpg]);
    expect(collected.every(c => c.sourceKind === "paste")).toBe(true);
  });

  it("文件输入优先使用 webkitRelativePath 保留文件夹层级", () => {
    const folderFiles = [
      Object.assign(fakeFile("01.png"), { webkitRelativePath: "项目A/分镜/01.png" }),
      Object.assign(fakeFile("README.md"), { webkitRelativePath: "项目A/README.md" }),
    ];
    const folder = filesFromFileList(folderFiles, "folder");
    expect(folder.map(c => c.relativePath)).toEqual(["项目A/分镜/01.png", "项目A/README.md"]);
    expect(folder.every(c => c.sourceKind === "folder")).toBe(true);

    const plainFiles = [fakeFile("a.png"), Object.assign(fakeFile("b.png"), { webkitRelativePath: "" })];
    const plain = filesFromFileList(plainFiles, "files");
    expect(plain.map(c => c.relativePath)).toEqual(["a.png", "b.png"]);
    expect(plain.every(c => c.sourceKind === "files")).toBe(true);

    const spy = vi.fn();
    const empty = filesFromFileList(spy as unknown as FakeFile[], "files");
    expect(empty).toEqual([]);
    expect(spy).not.toHaveBeenCalled();
  });
});
