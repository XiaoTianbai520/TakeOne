import { describe, expect, it } from "vitest";
import {
  buildNodeTaskStorageKey,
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
});
