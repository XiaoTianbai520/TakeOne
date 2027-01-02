import { syncGenerationResults } from "../canvas/generationTask";
import { scriptCall } from "./script";
import type { AgentEvent } from "@/lib/agentTypes";
import type { CanvasEditor } from "../canvas/editor";
import { errorText, request } from "../session";

type Call = Extract<AgentEvent, { type: "canvasCall" }>;
async function run(editor: CanvasEditor, owner: number, { name, args }: Call, signal: AbortSignal) {
  signal.throwIfAborted();
  if (name === "addNode" && args.type !== "textNode") throw new Error("媒体节点须先确认分镜");
  if (name === "prepareComposition") {
    await syncGenerationResults(editor, owner, args.nodeIds as string[], signal);
    if (!await editor.flush()) throw new Error("请先处理画布冲突");
    return { fileId: editor.fileId, revision: editor.revision() };
  }
  if (name === "canvasCommitted") {
    if (args.generation === true) {
      // 登记只改变服务端绑定，不应成为用户可撤销的操作。
      await editor.refreshIfSaved(() => {
        signal.throwIfAborted();
        if (editor.revision() !== args.expected && editor.revision() !== args.committed) throw new Error("画布已更改");
      });
      if (editor.revision() !== args.committed) throw new Error("画布已更改，请重新核对");
    } else await editor.acceptPlacement(String(args.expected), String(args.committed));
    return editor.revision();
  }
  if (name === "prepareGeneration" || name === "checkGeneration") {
    throw new Error("请在媒体节点手动生成");
  }
  return scriptCall(editor, { name, args }, signal);
}

// 只向发起本轮请求的画布回传结果。
export async function canvasCall(editor: CanvasEditor, owner: number, event: Call, signal: AbortSignal) {
  const reply = await run(editor, owner, event, signal).then(result => ({ result }), reason => ({ error: errorText(reason) }));
  await request({ method: "POST", url: "/api/agent/canvasResult", signal,
    data: { projectId: editor.files.projectId, callId: event.callId, ...reply } });
}
