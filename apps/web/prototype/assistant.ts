import type { AgentConversation, AgentEvent } from "@/lib/agentTypes";
import { receive } from "@/assistant/stream";
import { projectStore } from "./canvas";

import { newContentNode, nextAssetName } from "@/canvas/nodeTypes";

const sessions = new Map<number, Map<string, AgentConversation & { modified: string }>>();
function threads(projectId: number) {
  if (!sessions.has(projectId)) sessions.set(projectId, new Map());
  return sessions.get(projectId)!;
}

export function assistantRequest(path: string, input: Record<string, any>) {
  const items = threads(input.projectId);
  if (path === "/api/agent/list") {
    return [...items.values()]
      .sort((a, b) => b.modified.localeCompare(a.modified))
      .map(({ messages, ...info }) => ({ ...info, messageCount: messages.length }));
  }
  if (path === "/api/agent/create") {
    const file = crypto.randomUUID() + ".jsonl";
    const item = { file, name: "新对话", messages: [], modified: new Date().toISOString() };
    items.set(file, item);
    return item;
  }
  if (path === "/api/agent/canvasResult") return true;
  const item = items.get(input.sessionFile);
  if (!item) throw Error("本次预览中没有这段对话。");
  if (path === "/api/agent/get") return item;
  throw Error("此操作需要在线助手。");
}

const batches = new Map<string, {nodeId: string; status: string}[]>();
export function previewBatch(path: string) {
  const [,id,action] = path.match(/plans\/([^/]+)\/?(.*)/) ?? [];
  const rows = batches.get(id) ?? [];
  if (action === "start" && !rows[0]?.status) {
    rows.forEach((row,i) => { row.status = i === 2 ? "waiting" : "running"; });
    setTimeout(() => rows.forEach(row => { if (row.status !== "cancelled") row.status = "completed"; }), 7000);
  }
  if (action === "cancel") rows.forEach(row => { if (row.status === "waiting") row.status = "cancelled"; });
  return rows.filter(row => row.status).map(row => ({ ...row }));
}

export function previewReply(body: string, _signal?: AbortSignal | null) {
  const { projectId, sessionFile, prompt, providerId, modelId, attachments, mentions, canvas } = JSON.parse(body);
  const items = threads(projectId);
  const current = items.get(sessionFile);
  if (!current) return new Response(null, { status: 404 });
  const examples = [
    "远景从海边站台开始。镜头缓慢推近，列车驶入画面，切到夏禾手中被海雾打湿的信封。",
    "接一个肩后镜头。车窗里闪过熟悉的身影，环境声渐弱，只留下纸张摩擦的声音。",
    "最后切回灯塔远景。灯光扫过站台，在下一声汽笛响起前停住两秒。",
  ];
  const example = examples[Math.floor(current.messages.length / 2) % examples.length];
  const frames: AgentEvent[] = [
    { type: "userMessage", id: crypto.randomUUID(), content: prompt, attachments, mentions },
    { type: "text", blockId: crypto.randomUUID(), content: "**离线示例回复** · 未调用模型\n\n" + example },
    { type: "done" },
  ];
  if (canvas?.confirmedStoryboard) {
    const file = projectStore(projectId).find(canvas.id);
    const { nodes, edges } = file.doc;
    const x = Math.max(0, ...nodes.map((node: any) => node.position.x + 380));
    const from = nodes.length;
    const shots = canvas.confirmedStoryboard.shots;
    shots.forEach(({description, duration}: {description:string;duration:number}, i:number) => {
      const label = "镜头 " + (i+1);
      const y = i * 320;
      const photo = i === 1 ? newContentNode("imageNode",{x,y},nextAssetName(nodes,label+" 图片")) : null;
      if (photo) nodes.push({...photo,data:{...photo.data,providerId:"image",modelId:"i",prompt:description}});
      const video = newContentNode("videoNode",{x:x+380,y},nextAssetName(nodes,label+" 视频"));
      const prompt = description + (photo ? " @" + photo.data.label : "");
      const mentions = photo ? [{sourceId:photo.id,start:description.length+1,end:prompt.length}] : [];
      nodes.push({...video,data:{...video.data,providerId:"video",modelId:"m",parameters:{duration},prompt,mentions}});
      if (photo) edges.push({id:crypto.randomUUID(),source:photo.id,target:video.id});
    });
    const id = crypto.randomUUID();
    const nodeIds = nodes.slice(from).map((node: {id:string}) => node.id);
    batches.set(id,nodeIds.map((nodeId:string) => ({nodeId,status:""})));
    const expected = String(file.revision);
    const committed = String(++file.revision);
    frames.splice(1,1,{type:"canvasCall",callId:crypto.randomUUID(),name:"canvasCommitted",args:{expected,committed}},
      {type:"tool",blockId:id,tool:{id,name:"arrangeStoryboard",status:"success",
        result:JSON.stringify({id,path:canvas.id,fileId:file.id,nodeIds,revision:committed})}},
      {type:"text",blockId:crypto.randomUUID(),content:"离线示例已编排 3 个镜头，仅模拟进度，不调用媒体模型。"});
  } else if (canvas?.confirmedScript) {
    const file = projectStore(projectId).find(canvas.id);
    const id = crypto.randomUUID();
    const shots = ["雨夜，列车缓缓驶入站台。","少女撑伞等待。","列车停稳后，她收伞走向车门。"]
      .map((description,i) => ({description,duration:i===1?10:6}));
    frames.splice(1,1,{type:"tool",blockId:id,tool:{id,name:"draftStoryboard",status:"success",
      result:JSON.stringify({id,path:canvas.id,fileId:file.id,revision:String(file.revision),shots})}});
  } else if (canvas?.id && /拆分|雨夜|剧本/.test(prompt)) {
    const store = projectStore(projectId);
    const file = store.find(canvas.id);
    const id = crypto.randomUUID();
    const node = newContentNode("textNode",{x:0,y:600},nextAssetName(file.doc.nodes,"剧本"));
    const path = "assets/" + node.id + "/content.md";
    store.texts.set(path,"雨夜，列车缓缓驶入站台。少女撑伞等待。列车停稳后，她收伞走向车门。");
    file.doc.nodes.push({...node,data:{...node.data,textPath:path}});
    const expected = String(file.revision);
    const delivery = {projectId,canvasPath:canvas.id,canvasFileId:file.id,nodeId:node.id,fileId:path,path};
    frames.splice(1,1,{type:"canvasCall",callId:crypto.randomUUID(),name:"canvasCommitted",
      args:{expected,committed:String(++file.revision)}},
      {type:"tool",blockId:id,tool:{id,name:"draftScript",status:"success",result:JSON.stringify({id,delivery})}});
  }
  const next = frames.reduce<AgentConversation>(receive, current);
  items.set(sessionFile, { ...next, providerId, modelId, modified: new Date().toISOString() });
  return new Response(frames.map(frame => JSON.stringify(frame)).join("\n") + "\n", {
    headers: { "Content-Type": "application/x-ndjson" },
  });
}
