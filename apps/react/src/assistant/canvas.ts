import type { AgentEvent, AgentGeneration } from "../../../web/src/lib/agentTypes";
import { nextAssetName } from "../canvas/assetActions";
import type { CanvasEditor } from "../canvas/editor";
import type { CanvasDocument } from "../canvas/files";
import { setPrompt, type Mention } from "../canvas/mentions";
import { referenceInput } from "../canvas/referenceInput";
import type { MediaModel } from "../mediaModels";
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

async function run(editor: CanvasEditor, owner: number, { name, args }: Call) {
  if (name === "prepareGeneration") {
    editor.edit(doc => prepare(doc, args.shots as AgentGeneration[]), true);
  } else if (name === "resolveGeneration") {
    const models = await request<MediaModel[]>({ url: "/api/ai/media/models" });
    const doc = editor.store.getState().document;
    const node = doc.nodes.find(item => item.id === args.nodeId);
    const model = models.find(item => JSON.stringify([item.providerId, item.modelId]) === node?.data?.model);
    if (!node || !model?.mode) throw new Error("生成节点或模型已更改");
    const refs = referenceInput(doc, node, model);
    if (refs.problem) throw new Error(refs.problem);
    return refs.fields;
  } else if (name === "generationSubmitted") {
    const jobs = args.jobs as { nodeId: string; key: string }[];
    editor.edit(doc => ({ ...doc, nodes: doc.nodes.map(node => {
      const job = jobs.find(item => item.nodeId === node.id);
      if (!job || node.data?.generation) return node;
      return { ...node, data: { ...node.data, generation: { owner, key: job.key } } };
    }) }));
  } else if (name !== "checkGeneration") throw new Error("暂不支持此画布操作");
  if (!await editor.flush()) throw new Error("画布未保存，请先处理冲突");
  return editor.revision();
}

// 固定发送时的编辑器。只有 Java 端能发起助手生成，浏览器仅写入草稿与已提交任务的恢复标记。
export async function canvasCall(editor: CanvasEditor, owner: number, event: Call, signal: AbortSignal) {
  const reply = await run(editor, owner, event).then(result => ({ result }), reason => ({ error: errorText(reason) }));
  await request({ method: "POST", url: "/api/agent/canvasResult", signal,
    data: { projectId: editor.files.projectId, callId: event.callId, ...reply } });
}
