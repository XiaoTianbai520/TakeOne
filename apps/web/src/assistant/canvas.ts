import { syncGenerationResults } from "../canvas/generationTask";
import { scriptCall } from "./script";
import type { AgentEvent, AgentGeneration } from "@/lib/agentTypes";
import { newContentNode } from "../canvas/nodeTypes";
import { nextAssetName } from "../canvas/assetActions";
import type { CanvasEditor } from "../canvas/editor";
import type { CanvasDocument } from "../canvas/files";
import { setPrompt, type Mention } from "../canvas/mentions";
import { errorText, request } from "../session";

type Call = Extract<AgentEvent, { type: "canvasCall" }>;
const labels = { image: "图片", video: "视频", audio: "音频" };

function prepare(doc: CanvasDocument, shots: AgentGeneration[]) {
  const nodes = doc.nodes.slice();
  const { x, y, zoom } = doc.viewport;
  for (const shot of shots) {
    if (nodes.some(node => node.id === shot.nodeId)) throw new Error("生成节点已存在");
    const position = { x: (innerWidth * 0.32 - x) / zoom - 144, y: (innerHeight / 2 - y) / zoom - 91 };
    while (nodes.some(node => !node.parentNode && Math.abs(node.position.x - position.x) < 300
        && Math.abs(node.position.y - position.y) < 230)) position.x += 320;
    const parameters = { ...shot.parameters };
    delete parameters.mentions;
    if (shot.count !== 1 || "n" in parameters || "batch" in parameters) throw new Error("每个节点只能生成一份作品");
    const name = nextAssetName(nodes, labels[shot.mediaType]);
    const node = newContentNode(`${shot.mediaType}Node`, position, name, shot.nodeId);
    nodes.push({ ...node, data: {
      ...node.data, parameters, prompt: shot.prompt, providerId: shot.providerId, modelId: shot.modelId,
    } });
  }
  let current = { ...doc, nodes };
  for (const shot of shots) {
    const mentions = shot.parameters.mentions as Mention[] | undefined;
    if (!mentions?.length) continue;
    const next = setPrompt(current, shot.nodeId, { prompt: shot.prompt, mentions });
    if (next === current) throw new Error("未找到可用的画布参考");
    current = next;
  }
  return current;
}

async function run(editor: CanvasEditor, owner: number, { name, args }: Call, signal: AbortSignal) {
  signal.throwIfAborted();
  if (name === "prepareComposition" || name === "generationBatchSettled") {
    await syncGenerationResults(editor, owner, args.nodeIds as string[], signal);
    if (!await editor.flush()) throw new Error("请先处理画布冲突");
    if (name === "generationBatchSettled") return editor.revision();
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
  if (name === "prepareGeneration") {
    const result = await editor.commitUndoable(doc => {
      signal.throwIfAborted();
      return prepare(doc, args.shots as AgentGeneration[]);
    });
    if (!result.ok) throw new Error(result.error);
  } else if (name === "checkGeneration") {
    if (!await editor.flush() || editor.fileId !== args.fileId || editor.revision() !== args.revision) {
      throw new Error("画布已更改，请重新确认");
    }
    const jobs = args.jobs as { nodeId: string; key: string }[];
    signal.throwIfAborted();
    const keys = new Map(jobs.map(job => [job.nodeId,job.key]));
    const targets = editor.store.getState().document.nodes.filter(node =>
      keys.has(node.id) && !!node.type && ["imageNode","videoNode","audioNode"].includes(node.type));
    if (!jobs.length || targets.length !== jobs.length || new Set(keys.values()).size !== jobs.length ||
        jobs.some(job => !job.key)) throw new Error("生成目标已更改，请重新确认");
  } else return scriptCall(editor, { name, args }, signal);
  if (!await editor.flush()) throw new Error("画布未保存，请先处理冲突");
  const {fileId,revision} = editor.identity();
  return {fileId,revision};
}

// 固定发送时的编辑器。只有 Java 端能发起助手生成，浏览器仅核对目标，服务端登记恢复标记。
export async function canvasCall(editor: CanvasEditor, owner: number, event: Call, signal: AbortSignal) {
  const reply = await run(editor, owner, event, signal).then(result => ({ result }), reason => ({ error: errorText(reason) }));
  await request({ method: "POST", url: "/api/agent/canvasResult", signal,
    data: { projectId: editor.files.projectId, callId: event.callId, ...reply } });
}
