import { describe, expect, it, vi } from "vitest";
import {
  uploadAsset,
  type UploadApi,
  type UploadFileLike,
  type UploadProgress,
  type UploadSessionView,
  type UploadTransport,
} from "@/components/assetLibrary/uploadManager";
import type { AssetView, CompleteUploadRequest, IssuePartsResponse } from "@/components/assetLibrary/types";

function session(partial: Partial<UploadSessionView>): UploadSessionView {
  return {
    uploadId: "u1",
    assetId: "a7",
    mode: "single",
    method: "PUT",
    uploadUrl: "/put/u1",
    headers: { "Content-Type": "image/png" },
    partSize: null,
    partCount: null,
    expiresAt: "2026-12-22T16:00:00+08:00",
    sessionExpiresAt: "2026-12-22T17:00:00+08:00",
    status: "pending",
    ...partial,
  };
}

const asset = { id: "a7", name: "pic.png", sizeBytes: 12 } as AssetView;

function makeFile(bytes: Uint8Array, name = "pic.png", type = "image/png"): UploadFileLike {
  return {
    name,
    size: bytes.length,
    type,
    slice: (start: number, end: number) => new Blob([bytes.slice(start, end)]),
  };
}

function fakeApi(overrides: Partial<UploadApi> = {}) {
  const api: UploadApi = {
    createUpload: vi.fn(async () => session({})),
    issueParts: vi.fn(async (uploadId: string, partNumbers: number[]): Promise<IssuePartsResponse> => ({
      parts: partNumbers.map(partNumber => ({
        partNumber,
        url: `/put/${uploadId}/part-${partNumber}`,
        expiresAt: "2026-12-22T16:00:00+08:00",
      })),
    })),
    completeUpload: vi.fn(async (_uploadId: string, _body: CompleteUploadRequest) => asset),
    renewUpload: vi.fn(async () => session({ uploadUrl: "/put/u1-renewed" })),
    abortUpload: vi.fn(async () => ({})),
    ...overrides,
  };
  return api;
}

describe("uploadManager 单文件直传", () => {
  it("完成响应丢失后重试直接取回同一素材，不重新上传字节", async () => {
    const api = fakeApi({ createUpload: async () => session({ status: "completed", uploadUrl: null }) });
    const transport = { put: vi.fn() };
    const options = { scope: "project" as const, projectId: 1, file: makeFile(new Uint8Array(12)), idempotencyKey: "retry" };
    expect(await uploadAsset(api, transport, options)).toEqual(asset);
    expect(transport.put).not.toHaveBeenCalled();
  });

  it("创建会话、PUT、complete 并上报进度", async () => {
    const bytes = new Uint8Array([1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12]);
    const file = makeFile(bytes);
    const api = fakeApi();
    const transport: UploadTransport = {
      put: vi.fn(async (_url, _headers, _body, options) => {
        options.onProgress?.(12);
        return { etag: null, status: 200 };
      }),
    };
    const events: UploadProgress[] = [];
    const result = await uploadAsset(api, transport, {
      file,
      scope: "personal",
      idempotencyKey: "fixed-key",
      onProgress: p => events.push({ ...p }),
    });
    expect(result.id).toBe("a7");
    expect(api.createUpload).toHaveBeenCalledWith({
      scope: "personal",
      fileName: "pic.png",
      mimeType: "image/png",
      sizeBytes: 12,
      idempotencyKey: "fixed-key",
    });
    expect(transport.put).toHaveBeenCalledWith(
      "/put/u1",
      { "Content-Type": "image/png" },
      file,
      expect.anything(),
    );
    expect(api.completeUpload).toHaveBeenCalledWith("u1", {});
    expect(api.abortUpload).not.toHaveBeenCalled();
    expect(events.map(e => e.phase)).toEqual([
      "creating",
      "uploading",
      "uploading",
      "completing",
      "done",
    ]);
    expect(events[events.length - 1]).toMatchObject({ loaded: 12, total: 12, percent: 100 });
  });

  it("预签名过期时续签并重试 PUT", async () => {
    const api = fakeApi();
    let calls = 0;
    const transport: UploadTransport = {
      put: vi.fn(async () => {
        calls += 1;
        if (calls === 1) {
          throw Object.assign(new Error("expired"), { status: 403, name: "UploadTransportError" });
        }
        return { etag: null, status: 200 };
      }),
    };
    const result = await uploadAsset(api, transport, { file: makeFile(new Uint8Array([1, 2, 3])), scope: "personal" });
    expect(result.id).toBe("a7");
    expect(api.renewUpload).toHaveBeenCalledTimes(1);
    expect(transport.put).toHaveBeenCalledTimes(2);
    expect(transport.put).toHaveBeenLastCalledWith(
      "/put/u1-renewed",
      { "Content-Type": "image/png" },
      expect.anything(),
      expect.anything(),
    );
  });

  it("complete 失败时清理会话并抛出原始错误", async () => {
    const failure = new Error("校验失败");
    const api = fakeApi({
      completeUpload: vi.fn(async () => {
        throw failure;
      }),
      abortUpload: vi.fn(async () => {
        throw new Error("abort failed");
      }),
    });
    const transport: UploadTransport = { put: vi.fn(async () => ({ etag: null, status: 200 })) };
    await expect(uploadAsset(api, transport, { file: makeFile(new Uint8Array([1])), scope: "personal" })).rejects.toBe(
      failure,
    );
    expect(api.abortUpload).toHaveBeenCalledWith("u1");
  });

  it("传输失败时不 complete，并中止会话", async () => {
    const api = fakeApi();
    const failure = new Error("network");
    const transport: UploadTransport = {
      put: vi.fn(async () => {
        throw failure;
      }),
    };
    await expect(uploadAsset(api, transport, { file: makeFile(new Uint8Array([1])), scope: "personal" })).rejects.toBe(
      failure,
    );
    expect(api.completeUpload).not.toHaveBeenCalled();
    expect(api.abortUpload).toHaveBeenCalledWith("u1");
  });
});

describe("uploadManager 分片上传", () => {
  const multipartSession = () =>
    session({ mode: "multipart", uploadUrl: null, partSize: 4, partCount: 3, headers: {} });

  it("按 partSize 切片、汇总 ETag 并按分片号排序 complete", async () => {
    const bytes = new Uint8Array([0, 1, 2, 3, 4, 5, 6, 7, 8, 9]);
    const file = makeFile(bytes, "clip.mp4", "video/mp4");
    const api = fakeApi({ createUpload: vi.fn(async () => multipartSession()) });
    const seen: { url: string; text: number[] }[] = [];
    const transport: UploadTransport = {
      put: vi.fn(async (url, _headers, body) => {
        const buffer = await (body as Blob).arrayBuffer();
        const partNumber = Number(url.split("part-")[1]);
        seen.push({ url, text: Array.from(new Uint8Array(buffer)) });
        // 故意让先完成的分片后返回，以验证排序
        await new Promise(resolve => setTimeout(resolve, partNumber === 1 ? 15 : 0));
        return { etag: `"etag-${partNumber}"`, status: 200 };
      }),
    };
    await uploadAsset(api, transport, { file, scope: "project", projectId: 3, concurrency: 3 });
    expect(api.createUpload).toHaveBeenCalledWith({
      scope: "project",
      projectId: 3,
      fileName: "clip.mp4",
      mimeType: "video/mp4",
      sizeBytes: 10,
      idempotencyKey: expect.any(String),
    });
    expect(api.issueParts).toHaveBeenCalledWith("u1", [1, 2, 3]);
    const byUrl = Object.fromEntries(seen.map(s => [s.url, s.text]));
    expect(byUrl["/put/u1/part-1"]).toEqual([0, 1, 2, 3]);
    expect(byUrl["/put/u1/part-2"]).toEqual([4, 5, 6, 7]);
    expect(byUrl["/put/u1/part-3"]).toEqual([8, 9]);
    expect(api.completeUpload).toHaveBeenCalledWith("u1", {
      parts: [
        { partNumber: 1, etag: '"etag-1"' },
        { partNumber: 2, etag: '"etag-2"' },
        { partNumber: 3, etag: '"etag-3"' },
      ],
    });
    expect(api.abortUpload).not.toHaveBeenCalled();
  });

  it("分片预签名过期时仅重签该分片", async () => {
    const bytes = new Uint8Array([0, 1, 2, 3, 4, 5, 6, 7, 8, 9]);
    const api = fakeApi({ createUpload: vi.fn(async () => multipartSession()) });
    let part2Calls = 0;
    const transport: UploadTransport = {
      put: vi.fn(async url => {
        if (url === "/put/u1/part-2") {
          part2Calls += 1;
          if (part2Calls === 1) {
            throw Object.assign(new Error("expired"), { status: 403 });
          }
        }
        return { etag: `"etag-${url.split("part-")[1]}"`, status: 200 };
      }),
    };
    await uploadAsset(api, transport, { file: makeFile(bytes), scope: "personal", concurrency: 1 });
    expect(api.issueParts).toHaveBeenNthCalledWith(1, "u1", [1, 2, 3]);
    expect(api.issueParts).toHaveBeenNthCalledWith(2, "u1", [2]);
    expect(part2Calls).toBe(2);
    expect(api.completeUpload).toHaveBeenCalledTimes(1);
  });

  it("分片响应缺少 ETag 时失败并中止", async () => {
    const bytes = new Uint8Array([0, 1, 2, 3, 4, 5, 6, 7, 8, 9]);
    const api = fakeApi({ createUpload: vi.fn(async () => multipartSession()) });
    const transport: UploadTransport = {
      put: vi.fn(async url => ({ etag: url.endsWith("part-2") ? null : `"e-${url}"`, status: 200 })),
    };
    await expect(
      uploadAsset(api, transport, { file: makeFile(bytes), scope: "personal", concurrency: 1 }),
    ).rejects.toThrow("ETag");
    expect(api.completeUpload).not.toHaveBeenCalled();
    expect(api.abortUpload).toHaveBeenCalledWith("u1");
  });

  it("信号已取消时不创建会话", async () => {
    const api = fakeApi();
    const transport: UploadTransport = { put: vi.fn(async () => ({ etag: null, status: 200 })) };
    const controller = new AbortController();
    controller.abort();
    await expect(
      uploadAsset(api, transport, { file: makeFile(new Uint8Array([1])), scope: "personal", signal: controller.signal }),
    ).rejects.toThrow();
    expect(api.createUpload).not.toHaveBeenCalled();
  });
});
