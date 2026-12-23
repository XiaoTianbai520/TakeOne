import { describe, expect, it } from "vitest";
import {
  buildNodeTaskStorageKey,
  extractAssetIdFromOutputPath,
  findRecoverableNodeTask,
  inferMediaMimeType,
  toMediaResults,
  type MediaTaskRecord,
} from "@/nodes/nodeCore/mediaTaskClient";

function makeTask(overrides: Partial<MediaTaskRecord>): MediaTaskRecord {
  return {
    id: "task-1",
    userId: 1,
    projectId: 10,
    workspaceDir: "/ws/10",
    mediaType: "image",
    providerId: "cui_1",
    modelId: "sdxlPublic",
    status: "running",
    progress: 35,
    requestPayload: { outputDirectory: "assets/node-a", prompt: "hello" },
    resultFiles: [],
    externalTaskId: "prompt-1",
    errorMessage: null,
    cancelState: null,
    cancelMessage: null,
    createdAt: "2026-12-19T00:00:00Z",
    updatedAt: "2026-12-19T00:00:01Z",
    completedAt: null,
    ...overrides,
  };
}

describe("mediaTaskClient", () => {
  it("scopes tracked task storage keys by userId, project directory, and nodeId", () => {
    const keyA = buildNodeTaskStorageKey(1, "/ws/10", "node-1");
    const keyB = buildNodeTaskStorageKey(1, "/ws/20", "node-1");
    const keyOtherUser = buildNodeTaskStorageKey(2, "/ws/10", "node-1");
    expect(keyA).not.toBe(keyB);
    expect(keyA).not.toBe(keyOtherUser);
  });

  it("matches tracked completed task or active task for the exact node outputDirectory", () => {
    const otherNodeActive = makeTask({
      id: "task-other",
      status: "running",
      requestPayload: { outputDirectory: "assets/node-b" },
    });
    const myCompleted = makeTask({
      id: "task-done",
      status: "completed",
      progress: 100,
      resultFiles: ["assets/node-a/image-12345678.png"],
      requestPayload: { outputDirectory: "assets/node-a" },
    });
    const myActive = makeTask({
      id: "task-live",
      status: "pending",
      progress: 0,
      requestPayload: { outputDirectory: "assets/node-a" },
    });

    // 显式追踪的已完成任务应可被重连恢复结果
    expect(findRecoverableNodeTask([otherNodeActive, myCompleted], "assets/node-a", "task-done")?.id).toBe("task-done");
    // 无追踪 ID 时仅恢复同节点的活跃任务，绝不误认其他节点的任务
    expect(findRecoverableNodeTask([otherNodeActive, myCompleted], "assets/node-a", null)).toBeNull();
    expect(findRecoverableNodeTask([otherNodeActive, myActive, myCompleted], "assets/node-a", null)?.id).toBe("task-live");
  });

  it("converts completed task resultFiles into typed media results", () => {
    expect(inferMediaMimeType("assets/node-a/shot.webp", "image")).toBe("image/webp");
    expect(inferMediaMimeType("assets/node-a/clip.mp4", "video")).toBe("video/mp4");
    expect(inferMediaMimeType("assets/node-a/voice.wav", "audio")).toBe("audio/wav");

    const task = makeTask({
      status: "completed",
      mediaType: "image",
      resultFiles: ["assets/node-a/image-abc.png"],
    });
    expect(toMediaResults(task, "image")).toEqual([
      { path: "assets/node-a/image-abc.png", mimeType: "image/png", mediaType: "image" },
    ]);
  });

  it("associates captured result assetIds in output order and falls back to logical filename (#57)", () => {
    const task = makeTask({
      status: "completed",
      mediaType: "image",
      resultFiles: [
        "assets/node-a/image-11111111-1111-4111-8111-111111111111.png",
        "assets/node-a/image-22222222-2222-4222-8222-222222222222.png",
      ],
      resultAssets: [
        { assetId: "11111111-1111-4111-8111-111111111111", fileName: "a.png", mimeType: "image/png", mediaType: "image" },
        { assetId: "22222222-2222-4222-8222-222222222222", fileName: "b.png", mimeType: "image/png", mediaType: "image" },
      ],
    });
    expect(toMediaResults(task, "image")).toEqual([
      {
        path: "assets/node-a/image-11111111-1111-4111-8111-111111111111.png",
        mimeType: "image/png",
        mediaType: "image",
        assetId: "11111111-1111-4111-8111-111111111111",
      },
      {
        path: "assets/node-a/image-22222222-2222-4222-8222-222222222222.png",
        mimeType: "image/png",
        mediaType: "image",
        assetId: "22222222-2222-4222-8222-222222222222",
      },
    ]);

    // 历史任务只返回路径时，可从稳定逻辑文件名恢复素材 ID；普通文件不误匹配
    expect(extractAssetIdFromOutputPath("assets/node-a/image-33333333-3333-4333-8333-333333333333.webp"))
      .toBe("33333333-3333-4333-8333-333333333333");
    expect(extractAssetIdFromOutputPath("assets/node-a/image-custom.png")).toBeUndefined();
    expect(extractAssetIdFromOutputPath("assets/node-a/not-a-uuid.png")).toBeUndefined();
    const legacy = makeTask({
      status: "completed",
      mediaType: "video",
      resultFiles: ["assets/node-a/video-44444444-4444-4444-8444-444444444444.mp4"],
    });
    expect(toMediaResults(legacy, "video")).toEqual([
      {
        path: "assets/node-a/video-44444444-4444-4444-8444-444444444444.mp4",
        mimeType: "video/mp4",
        mediaType: "video",
        assetId: "44444444-4444-4444-8444-444444444444",
      },
    ]);
  });
});
