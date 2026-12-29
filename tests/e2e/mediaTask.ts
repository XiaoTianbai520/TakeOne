import { expect, type APIRequestContext, type Page } from "@playwright/test";

const lookup = "/api/ai/media/tasks/by-key";
const activeStatuses = new Set(["pending", "submitting", "running"]);
type Identity = { projectId: number; idempotencyKey: string };
type MediaType = "image" | "audio" | "video";

type Task = {
  mediaType: MediaType;
  status: string;
  resultFiles: string[];
  resultAssets: { assetId: string; mimeType: string; durationMs?: number }[];
};

function checkTask(status: number, body: { code?: number; data?: Task } | null) {
  if (status !== 200 || body?.code !== 200 || !body.data?.status || !body.data.mediaType) {
    throw new Error(`生成任务查询异常 HTTP ${status}`);
  }
  return body.data;
}

export async function waitForCompletedTask(request: APIRequestContext, identity: Identity, timeout = 10000) {
  let completed!: Task;
  await expect.poll(async () => {
    const response = await request.get(lookup, { params: identity, timeout });
    const task = checkTask(response.status(), await response.json());
    if (activeStatuses.has(task.status)) return false;
    if (task.status !== "completed" || task.resultFiles?.length !== 1 || task.resultAssets?.length !== 1) {
      throw new Error("生成任务查询未返回完成的产物");
    }
    completed = task;
    return true;
  }, { timeout }).toBe(true);
  return completed;
}

// 助手先落盘恢复键、再回传确认。用落盘键筛选，不能把同批其他节点的响应当成当前任务。
export function waitForTaskStart(page: Page, options: {
  projectId: number;
  idempotencyKey: string | Promise<string>;
  mediaType: MediaType;
  beforeSubmission?: () => void;
}) {
  let released = false;
  return page.waitForResponse(async response => {
    const url = new URL(response.url());
    if (url.pathname !== lookup || url.searchParams.get("projectId") !== String(options.projectId)) return false;
    const key = await options.idempotencyKey;
    if (!key) throw new Error("画布未保存生成任务幂等键");
    if (url.searchParams.get("idempotencyKey") !== key) return false;
    const body = await response.json();
    if (response.status() === 404 && body?.code === 404 && body.data === null &&
        body.message === "媒体生成任务不存在" && options.beforeSubmission) {
      // 放行确认回执与实际入队之间仍可能有多次同键查询，只释放一次。
      if (!released) options.beforeSubmission();
      released = true;
      return false;
    }
    const task = checkTask(response.status(), body);
    if (task.mediaType !== options.mediaType || !activeStatuses.has(task.status)) {
      throw new Error("生成任务查询未返回预期类型的活动任务");
    }
    return true;
  });
}
