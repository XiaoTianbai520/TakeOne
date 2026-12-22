import { describe, expect, it } from "vitest";
import {
  beginImport,
  beginRetry,
  checkImportPath,
  createImportEntry,
  formatImportEntryStatus,
  retryableFailures,
  summarizeImport,
  type ImportEntry,
} from "@/components/assetLibrary/assetImport";

function fileOf(name: string, size = 1024, type = ""): { name: string; size: number; type: string } {
  return { name, size, type };
}

function validEntry(name: string, relativePath: string, key: string): ImportEntry {
  return createImportEntry(fileOf(name), {
    relativePath,
    sourceKind: relativePath.includes("/") ? "folder" : "files",
    key,
    idempotencyKey: `idem-${key}`,
  });
}

describe("导入路径校验（对齐服务端目录与文件名规则）", () => {
  it("接受多级相对路径并规范化层级", () => {
    expect(checkImportPath("分镜/第一集/镜头 01.png")).toEqual({
      ok: true,
      directories: ["分镜", "第一集"],
      name: "镜头 01.png",
      relativePath: "分镜/第一集/镜头 01.png",
    });
    expect(checkImportPath("cover.png")).toEqual({
      ok: true,
      directories: [],
      name: "cover.png",
      relativePath: "cover.png",
    });
    expect(checkImportPath(" 分镜 / 镜头 / 台词.md ")).toEqual({
      ok: true,
      directories: ["分镜", "镜头"],
      name: "台词.md",
      relativePath: "分镜/镜头/台词.md",
    });
  });

  it("拒绝空路径、绝对路径、反斜杠、穿越目录、空目录名与控制字符", () => {
    const errorOf = (raw: string): string => {
      const result = checkImportPath(raw);
      if (result.ok) throw new Error(`应拒绝：${JSON.stringify(raw)}`);
      return result.error;
    };
    expect(errorOf("")).toContain("为空");
    expect(errorOf("   ")).toContain("为空");
    expect(errorOf("/etc/passwd")).toContain("绝对路径");
    expect(errorOf("C:/Windows/evil.png")).toContain("绝对路径");
    expect(errorOf("分镜\\第一集\\a.png")).toContain("反斜杠");
    expect(errorOf("分镜/../密码.png")).toContain("..");
    expect(errorOf("../escape.png")).toContain("..");
    expect(errorOf("分镜/./a.png")).toContain(".");
    expect(errorOf("分镜//a.png")).toContain("空目录名");
    expect(errorOf("分镜/")).toContain("为空");
    expect(errorOf("分镜/bad\u0001.png")).toContain("控制字符");
    expect(errorOf("分镜\u0007/ok.png")).toContain("控制字符");
    expect(errorOf("分镜/bad\u007f.png")).toContain("控制字符");
  });

  it("拒绝非法目录/文件名字符与超长名称", () => {
    const errorOf = (raw: string): string => {
      const result = checkImportPath(raw);
      if (result.ok) throw new Error(`应拒绝：${JSON.stringify(raw)}`);
      return result.error;
    };
    expect(errorOf("分镜:坏/ok.png")).toContain("文件夹名称");
    expect(errorOf("分镜/a:b.png")).toContain("文件名");
    expect(errorOf(`${"目".repeat(256)}/ok.png`)).toContain("255");
    expect(errorOf(`${"a".repeat(201)}.png`)).toContain("200");
    expect(errorOf(".")).toContain("非法");
    expect(errorOf("..")).toContain("非法");
    expect(errorOf("分镜/.")).toContain("非法");
  });
});

describe("导入条目创建与客户端预校验", () => {
  it("有效文件以 pending 状态进入待确认列表，保留相对路径和幂等键", () => {
    const entry = createImportEntry(fileOf("镜头 01.PNG", 2048, ""), {
      relativePath: "项目A/分镜/镜头 01.PNG",
      sourceKind: "folder",
      key: "k1",
      idempotencyKey: "idem-k1",
    });
    expect(entry.valid).toBe(true);
    expect(entry.error).toBe("");
    expect(entry.status).toBe("pending");
    expect(entry.directories).toEqual(["项目A", "分镜"]);
    expect(entry.name).toBe("镜头 01.PNG");
    expect(entry.relativePath).toBe("项目A/分镜/镜头 01.PNG");
    expect(entry.mediaType).toBe("image");
    expect(entry.mimeType).toBe("image/png");
    expect(entry.size).toBe(2048);
    expect(entry.idempotencyKey).toBe("idem-k1");
    expect(entry.retryable).toBe(true);
    expect(entry.assetId).toBeNull();
  });

  it("按扩展名推断音视频与文本类型，不依赖浏览器声明的 MIME", () => {
    const video = createImportEntry(fileOf("take.mkv", 10), {
      relativePath: "素材/take.mkv",
      sourceKind: "drop",
      key: "k2",
      idempotencyKey: "idem-k2",
    });
    expect(video.mediaType).toBe("video");
    expect(video.mimeType).toBe("video/x-matroska");
    const text = createImportEntry(fileOf("字幕.srt", 10), {
      relativePath: "字幕.srt",
      sourceKind: "files",
      key: "k3",
      idempotencyKey: "idem-k3",
    });
    expect(text.mediaType).toBe("text");
    expect(text.mimeType).toBe("application/x-subrip");
  });

  it("无效扩展名、恶意路径直接标记为不可导入且不可重试", () => {
    const unsupported = createImportEntry(fileOf("virus.exe", 10), {
      relativePath: "工具/virus.exe",
      sourceKind: "folder",
      key: "k4",
      idempotencyKey: "idem-k4",
    });
    expect(unsupported.valid).toBe(false);
    expect(unsupported.status).toBe("error");
    expect(unsupported.retryable).toBe(false);
    expect(unsupported.error).toContain("不支持的文件类型");
    const traversal = createImportEntry(fileOf("a.png", 10), {
      relativePath: "分镜/../../a.png",
      sourceKind: "drop",
      key: "k5",
      idempotencyKey: "idem-k5",
    });
    expect(traversal.valid).toBe(false);
    expect(traversal.status).toBe("error");
    expect(traversal.retryable).toBe(false);
    expect(traversal.error).toContain("..");
  });
});

describe("开始导入、仅重试失败项与汇总", () => {
  it("beginImport 只把有效的 pending 条目置为 queued，不触碰其他状态", () => {
    const pending = validEntry("a.png", "分镜/a.png", "a");
    const invalid = createImportEntry(fileOf("b.exe"), {
      relativePath: "b.exe",
      sourceKind: "files",
      key: "b",
      idempotencyKey: "idem-b",
    });
    const done: ImportEntry = { ...validEntry("c.png", "c.png", "c"), status: "done", phase: "done", progress: 100, assetId: "asset-c" };
    const uploading: ImportEntry = { ...validEntry("d.png", "d.png", "d"), status: "uploading", phase: "uploading", progress: 40 };
    const entries = [pending, invalid, done, uploading];
    const result = beginImport(entries);
    expect(result.startedKeys).toEqual(["a"]);
    expect(result.entries[0].status).toBe("queued");
    expect(result.entries[0].phase).toBe("creating");
    expect(result.entries[0].message).toBe("");
    expect(result.entries[0].idempotencyKey).toBe("idem-a");
    expect(result.entries[1]).toBe(invalid);
    expect(result.entries[2]).toBe(done);
    expect(result.entries[3]).toBe(uploading);
    expect(pending.status).toBe("pending");
    expect(beginImport(result.entries).startedKeys).toEqual([]);
  });

  it("重试仅选中失败/取消且可重试的条目，保留原幂等键且不改动成功项", () => {
    const done: ImportEntry = { ...validEntry("ok.png", "ok.png", "ok"), status: "done", phase: "done", progress: 100, assetId: "asset-ok" };
    const failed: ImportEntry = { ...validEntry("bad.png", "同名/bad.png", "bad"), status: "error", phase: "uploading", progress: 30, message: "同一文件夹已存在同名素材，请重命名后再试" };
    const aborted: ImportEntry = { ...validEntry("cut.png", "cut.png", "cut"), status: "aborted", phase: "aborted", progress: 55, message: "已取消上传，可重试" };
    const invalid = createImportEntry(fileOf("x.exe"), { relativePath: "x.exe", sourceKind: "files", key: "x", idempotencyKey: "idem-x" });
    const queued: ImportEntry = { ...validEntry("q.png", "q.png", "q"), status: "queued", phase: "creating" };
    const entries = [done, failed, aborted, invalid, queued];

    expect(retryableFailures(entries).map(e => e.key)).toEqual(["bad", "cut"]);

    const all = beginRetry(entries);
    expect(all.retriedKeys).toEqual(["bad", "cut"]);
    const retriedBad = all.entries[1];
    const retriedCut = all.entries[2];
    expect(all.entries[0]).toBe(done);
    expect(retriedBad).not.toBe(failed);
    expect(retriedBad.status).toBe("queued");
    expect(retriedBad.phase).toBe("creating");
    expect(retriedBad.progress).toBe(0);
    expect(retriedBad.message).toBe("");
    expect(retriedBad.idempotencyKey).toBe("idem-bad");
    expect(retriedBad.error).toBe("");
    expect(retriedBad.assetId).toBeNull();
    expect(retriedCut.idempotencyKey).toBe("idem-cut");
    expect(all.entries[1].status).toBe("queued");
    expect(all.entries[2].status).toBe("queued");
    expect(all.entries[0].assetId).toBe("asset-ok");
    expect(all.entries[3]).toBe(invalid);
    expect(all.entries[4]).toBe(queued);
    // 原数组对象不被就地修改
    expect(failed.status).toBe("error");
    expect(aborted.status).toBe("aborted");

    const single = beginRetry(entries, ["cut", "ok", "x"]);
    expect(single.retriedKeys).toEqual(["cut"]);
    expect(single.entries[0]).toBe(done);
    expect(single.entries[1]).toBe(failed);
    expect(single.entries[2].status).toBe("queued");
    expect(single.entries[4]).toBe(queued);
  });

  it("summarizeImport 区分待确认、上传中、成功、失败与无法导入", () => {
    const entries: ImportEntry[] = [
      validEntry("a.png", "a.png", "a"),
      validEntry("b.png", "b.png", "b"),
      { ...validEntry("c.png", "c.png", "c"), status: "queued", phase: "creating" },
      { ...validEntry("d.png", "d.png", "d"), status: "uploading", phase: "uploading", progress: 20 },
      { ...validEntry("e.png", "e.png", "e"), status: "done", phase: "done", progress: 100, assetId: "asset-e" },
      { ...validEntry("f.png", "f.png", "f"), status: "error", phase: "completing", progress: 90, message: "同名" },
      { ...validEntry("g.png", "g.png", "g"), status: "aborted", phase: "aborted", progress: 10, message: "已取消" },
      createImportEntry(fileOf("h.exe"), { relativePath: "h.exe", sourceKind: "files", key: "h", idempotencyKey: "idem-h" }),
    ];
    const summary = summarizeImport(entries);
    expect(summary).toEqual({
      total: 8,
      pending: 2,
      importable: 2,
      queued: 1,
      uploading: 1,
      active: 2,
      done: 1,
      failed: 2,
      aborted: 1,
      invalid: 1,
      retryable: 2,
    });
    const empty = summarizeImport([]);
    expect(empty.total).toBe(0);
    expect(empty.importable).toBe(0);
    expect(empty.active).toBe(0);
    expect(empty.retryable).toBe(0);
  });

  it("逐项状态文案覆盖待导入、上传阶段、成功、失败、取消与无法导入", () => {
    expect(formatImportEntryStatus({ ...validEntry("a.png", "a.png", "a") })).toBe("待导入");
    expect(formatImportEntryStatus({ ...validEntry("a.png", "a.png", "a"), status: "queued", phase: "creating" })).toBe("排队中");
    expect(formatImportEntryStatus({ ...validEntry("a.png", "a.png", "a"), status: "uploading", phase: "creating", progress: 0 })).toBe("准备上传…");
    expect(formatImportEntryStatus({ ...validEntry("a.png", "a.png", "a"), status: "uploading", phase: "uploading", progress: 42 })).toBe("上传中 42%");
    expect(formatImportEntryStatus({ ...validEntry("a.png", "a.png", "a"), status: "uploading", phase: "completing", progress: 99 })).toBe("校验并保存…");
    expect(formatImportEntryStatus({ ...validEntry("a.png", "a.png", "a"), status: "done", phase: "done", progress: 100 })).toBe("已导入");
    expect(formatImportEntryStatus({ ...validEntry("a.png", "a.png", "a"), status: "error", message: "同名" })).toBe("导入失败");
    expect(formatImportEntryStatus({ ...validEntry("a.png", "a.png", "a"), status: "aborted", phase: "aborted" })).toBe("已取消");
    expect(formatImportEntryStatus(createImportEntry(fileOf("x.exe"), { relativePath: "x.exe", sourceKind: "files", key: "x", idempotencyKey: "i" }))).toBe("无法导入");
  });
});
