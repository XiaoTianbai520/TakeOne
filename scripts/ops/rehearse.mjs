// 只转换显式提供的脱敏夹具。没有数据库连接或生产写入模式。
import { createHash } from "node:crypto";

const types = new Map([["work","text"], ["textNode","text"], ["imageGenerationNode","image"], ["videoGenerationNode","video"]]);
const labels = new Map([["role","角色"], ["shot","镜头"], ["note","笔记"]]);
const params = ["size","ratio","resolution","duration","generateAudio","negativePrompt","other"];
const digest = bytes => createHash("sha256").update(bytes).digest("hex");

function check(value) {
  if (!value) throw new Error("演练样本存在歧义或不支持的字段，请核对原件及引用");
}
function fields(obj, allowed) {
  check(obj && typeof obj === "object" && !Array.isArray(obj) && Object.keys(obj).every(k => allowed.includes(k)));
}

function content(node, batch, fixture, occupied) {
  fields(node, ["id","type","position","data","initialized"]);
  fields(node.position, ["x","y"]);
  check(Number.isFinite(node.position.x) && Number.isFinite(node.position.y));
  if ("initialized" in node) check(typeof node.initialized === "boolean");
  const { id, type, data: old } = node;
  const kind = types.get(type);
  check(kind && typeof id === "string" && /^[a-zA-Z0-9_-]+$/.test(id));
  const work = type === "work";
  fields(old, work ? ["kind","title","body"] : [
    "label","prompt","promptModel","model","outputs",...params,
    ...(kind === "text" ? ["textPath"] : []),
  ]);
  if (work) check(labels.has(old.kind) && typeof old.title === "string" && typeof old.body === "string");
  const label = work ? "【" + labels.get(old.kind) + "】" + old.title : old.label;
  const data = { label, prompt: "prompt" in old ? old.prompt : "", parameters: {}, mentions: [] };
  check(typeof label === "string" && label.trim() && typeof data.prompt === "string");
  if ("promptModel" in old) {
    check(Array.isArray(old.promptModel) && old.promptModel.every(Array.isArray));
    const lines = old.promptModel.flat();
    for (const line of lines) {
      fields(line, ["type","text"]);
      check(line.type === "Write" && typeof line.text === "string");
    }
    check(lines.map(x => x.text).join("\n") === data.prompt);
  }
  if ("model" in old) {
    check(typeof old.model === "string" && old.model.trim());
    const pair = JSON.parse(old.model);
    check(Array.isArray(pair) && pair.length === 2 && pair.every(x => typeof x === "string" && x.trim()));
    const [provider, model] = pair;
    if (fixture.models.some(([p,m]) => p === provider && m === model)) {
      data.providerId = provider;
      data.modelId = model;
    } else batch.unavailable++;
  }
  for (const key of params) if (key in old) data.parameters[key] = old[key];
  if (old.body || old.textPath !== undefined) {
    const path = "assets/" + id + "/content.md";
    check(!occupied.has(path));
    occupied.add(path);
    check(work ? !Object.hasOwn(fixture.documents, path) : old.textPath === path);
    const text = work ? old.body : fixture.documents[path];
    check(typeof text === "string");
    data.textPath = path;
    batch.bodies.push({ id, text, existing: !work });
  }
  if (old.outputs !== undefined) fields(old.outputs, ["image"]);
  for (const slot of Object.values(old.outputs ?? {})) {
    fields(slot, ["value"]);
    if (slot?.value == null) continue;
    fields(slot.value, ["url","mimeType"]);
    const {url, mimeType} = slot.value;
    check(kind === "image" && mimeType === "image/png" && /^assets\/[\w.-]+\.png$/.test(url));
    check(Object.hasOwn(fixture.images, url) && !batch.images.some(item => item.id === id));
    const bytes = Buffer.from(fixture.images[url], "base64");
    check(bytes.subarray(0,8).toString("hex") === "89504e470d0a1a0a");
    batch.images.push({id, bytes:bytes.toString("base64"), hash:digest(bytes)});
  }
  return {id, type:kind + "Node", position:{...node.position}, width:kind === "video" ? 358 : 304,
    height:kind === "text" ? 172 : 178, data};
}

export function plan(fixture) {
  const occupied = new Set();
  check(Array.isArray(fixture.canvases) && fixture.canvases.length);
  return fixture.canvases.map(old => {
    fields(old, ["toonflowCanvas","viewport","nodes","edges"]);
    check(old.toonflowCanvas === true && Array.isArray(old.nodes) && old.nodes.length > 0 && Array.isArray(old.edges));
    fields(old.viewport, ["x","y","zoom"]);
    check([old.viewport.x,old.viewport.y,old.viewport.zoom].every(Number.isFinite) && old.viewport.zoom > 0);
    const batch = { old, bodies:[], images:[], unavailable:0 };
    const nodes = old.nodes.map(node => content(node, batch, fixture, occupied));
    const byId = new Map(nodes.map(node => [node.id,node]));
    check(byId.size === nodes.length && new Set(nodes.map(n => n.data.label.trim())).size === nodes.length);
    const ids = new Set();
    const edges = old.edges.map(edge => {
      fields(edge, ["id","source","target","sourceHandle","targetHandle"]);
      const {id,source,target,sourceHandle,targetHandle} = edge;
      check((sourceHandle == null || sourceHandle === "out") && (targetHandle == null || targetHandle === "in"));
      const from = byId.get(source), to = byId.get(target);
      check(typeof id === "string" && id.trim() && !ids.has(id) && from && to && from !== to
        && !to.data.mentions.some(m => m.sourceId === source));
      ids.add(id);
      const data = to.data;
      if (data.prompt && !/\s$/.test(data.prompt)) data.prompt += " ";
      const start = data.prompt.length;
      data.prompt += "@" + from.data.label;
      data.mentions.push({sourceId:source, start, end:data.prompt.length});
      return {id,source,target};
    });
    if (nodes.length === 2 && old.nodes.every(n => n.type === "work")) {
      const [left,right] = nodes.map(n => n.position).sort((a,b) => a.x-b.x);
      if (right.x-left.x < 304 && Math.abs(left.y-right.y) < 50) right.x = left.x + 336;
    }
    return {...batch, next:{toonflowCanvas:true, nodes, edges, viewport:old.viewport}};
  });
}
