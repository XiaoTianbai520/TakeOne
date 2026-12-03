import { canvasOperations } from "@/tools/canvas/runtime";
import type { CanvasInfo, CanvasContext } from "@/tools/types";
import type { AgentEvent } from "@/agent/runtime/types";
import { currentUserId } from "@/utils/context";

type CanvasResult = { result?: unknown; error?: string };
type PendingCall = { cwd: string; finish(response: CanvasResult): void };

// ACT: 回传仅在当前 Server 进程存活期间有效；多进程部署需共享请求通道。
// 挂起的画布调用按 (userId, 工作区, callId) 隔离，其他成员无法回传或代答。
const pendingCalls = new Map<string, PendingCall>();
const canvasKey = (userId: string, cwd: string, callId: string) => `${userId}\0${process.platform === "win32" ? cwd.toLowerCase() : cwd}\0${callId}`;

export function createCanvasContext(cwd: string, canvas: CanvasInfo, send: (event: Extract<AgentEvent, { type: "canvasCall" }>) => void) {
  const activeCalls = new Set<string>();
  let queue = Promise.resolve();
  let disposed = false;
  const context: CanvasContext = {
    ...canvas,
    async call(request, signal) {
      // 前端顺序执行画布变更；轮到当前调用再发送和计时，避免排队消耗执行超时。
      const pending = queue.then(() => {
        if (disposed) throw new Error("画布调用所属对话已结束");
        signal?.throwIfAborted();
        const operation = canvasOperations.find(item => item.name === request.name);
        if (!operation) throw new Error("画布操作不存在");
        const args = operation.parameters.parse(request.args);
        const callId = crypto.randomUUID();
        return new Promise((resolve, reject) => {
          const key = canvasKey(currentUserId(), cwd, callId);
          const finish = ({ result, error }: CanvasResult) => {
            if (!pendingCalls.delete(key)) return;
            activeCalls.delete(callId);
            clearTimeout(timer);
            signal?.removeEventListener("abort", abort);
            if (error !== undefined) reject(new Error(error || "画布调用失败"));
            else resolve(result);
          };
          const abort = () => finish({ error: "画布调用已取消" });
          const timer = setTimeout(() => finish({ error: "画布调用超时，请确认画布仍然打开" }), 300000);
          pendingCalls.set(key, { cwd, finish });
          activeCalls.add(callId);
          signal?.addEventListener("abort", abort, { once: true });
          try { send({ type: "canvasCall", callId, name: operation.name, args }); }
          catch (error) { finish({ error: (error instanceof Error ? error.message : "") || "发送画布调用失败" }); }
        });
      });
      queue = pending.then(() => {}, () => {});
      return pending;
    },
  };
  return {
    context,
    dispose() {
      disposed = true;
      for (const callId of activeCalls) pendingCalls.get(canvasKey(currentUserId(), cwd, callId))?.finish({ error: "画布调用所属对话已结束" });
    },
  };
}

export function finishCanvasCall(cwd: string, callId: string, response: CanvasResult) {
  const pending = pendingCalls.get(canvasKey(currentUserId(), cwd, callId));
  if (!pending || pending.cwd !== cwd) throw Object.assign(new Error("画布调用不存在或已结束"), { status: 404 });
  pending.finish(response);
}
