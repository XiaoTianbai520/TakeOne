import { syncGenerationResults } from "../canvas/generationTask";
import { scriptCall } from "./script";
import type { AgentEvent, AgentGeneration } from "@/lib/agentTypes";
import { nextAssetName } from "../canvas/assetActions";
import type { CanvasEditor } from "../canvas/editor";
import type { CanvasDocument } from "../canvas/files";
import { setPrompt, type Mention } from "../canvas/mentions";
import { errorText, request } from "../session";

type Call = Extract<AgentEvent, { type: "canvasCall" }>;
const labels = { image: "图片生成", video: "视频生成", audio: "音频生成" };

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
    delete parameters.generation;
    delete parameters.outputs;
    nodes.push({
      id: shot.nodeId, type: shot.mediaType + "GenerationNode", position,
      data: {
        ...parameters, label: nextAssetName(nodes, labels[shot.mediaType]), prompt: shot.prompt,
        model: JSON.stringify([shot.providerId, shot.modelId]), modelLabel: shot.modelLabel,
        ...(shot.mediaType === "image" ? { n: shot.count } : {}),
      },
    });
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
  if (name === "prepareSubject" || name === "prepareComposition" || name === "generationBatchSettled") {
    await syncGenerationResults(editor, owner, args.nodeIds as string[], signal);
    if (!await editor.flush()) throw new Error("请先处理画布冲突");
    if (name === "generationBatchSettled") return editor.revision();
    if (name === "prepareSubject" && editor.store.getState().scriptId === args.scriptNodeId) throw new Error("正在编辑剧本，请稍后重读正文");
    return { fileId: editor.fileId, revision: editor.revision() };
  }
  if (name === "subjectCommitted") {
    await editor.acceptPlacement(String(args.expected), String(args.committed));
    return editor.revision();
  }
  if (name === "prepareGeneration") {
    editor.edit(doc => prepare(doc, args.shots as AgentGeneration[]), true);
  } else if (name === "checkGeneration") {
    if (!await editor.flush() || editor.fileId !== args.fileId || editor.revision() !== args.revision) {
      throw new Error("画布已更改，请重新确认");
    }
    const jobs = args.jobs as { nodeId: string; key: string }[];
    editor.edit(doc => ({ ...doc, nodes: doc.nodes.map(node => {
      const job = jobs.find(item => item.nodeId === node.id);
      if (!job || node.data?.generation) return node;
      return { ...node, data: { ...node.data, generation: { owner, key: job.key } } };
    }) }));
  } else return scriptCall(editor, { name, args }, signal);
  if (!await editor.flush()) throw new Error("画布未保存，请先处理冲突");
  return editor.identity();
}

// 固定发送时的编辑器。只有 Java 端能发起助手生成，浏览器在确认后、入队前持久化恢复标记。
export async function canvasCall(editor: CanvasEditor, owner: number, event: Call, signal: AbortSignal) {
  const reply = await run(editor, owner, event, signal).then(result => ({ result }), reason => ({ error: errorText(reason) }));
  await request({ method: "POST", url: "/api/agent/canvasResult", signal,
    data: { projectId: editor.files.projectId, callId: event.callId, ...reply } });
}
