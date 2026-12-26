import { describe, expect, it, vi } from "vitest";
import { modelParameters } from "@/canvas/modelParameters";
import type { MediaModel } from "@/mediaModels";
import type { CanvasDocument } from "@/canvas/files";
import { disconnect, setPrompt } from "@/canvas/mentions";

vi.mock("plyr", () => ({default: class {}}));

const doc: CanvasDocument = {
  toonflowCanvas: true, viewport: { x: 0, y: 0, zoom: 1 },
  nodes: [{id:"a", type:"subjectNode", position:{x:0,y:0}}, {id:"b", type:"subjectNode", position:{x:0,y:0}},
    {id:"shot", type:"videoGenerationNode", position:{x:0,y:0},
      data:{ prompt:"@甲@甲@乙", mentions:[{sourceId:"a",start:0,end:2},{sourceId:"a",start:2,end:4},
        {sourceId:"b",start:4,end:6}], speakers:["a","b"] }}],
  edges: ["a","b"].map(source => ({ id:source, source, target:"shot", sourceHandle:"subject", targetHandle:"in" })),
};

it("恢复的模型参数进入预览和请求，未绑定当前模型的参数须确认移除", () => {
  const image = { type:"image", protocol:"comfyui", negativePromptEnabled:true } as MediaModel;
  const speech = { type:"audio", audioControls:["pitch","volume","speed"] } as MediaModel;
  const fields = { pitch:-2, volume:0, speed:1.2 };
  const neg = { negativePrompt:"  模糊  " };
  expect(modelParameters("image",image,neg,()=>{}).values).toMatchObject(neg);
  expect(modelParameters("audio",speech,fields,()=>{}).values).toMatchObject(fields);
  expect(modelParameters("image",{...image,negativePromptEnabled:false},neg,()=>{}).problems).not.toEqual([]);
  expect(modelParameters("audio",{...speech,audioControls:[]},fields,()=>{}).problems).toHaveLength(3);
});

describe("发声主体断线", () => {
  it("断开输出或移除最后一次提及时只清理该发声角色", () => {
    const once = setPrompt(doc, "shot", {prompt:"@甲@乙",mentions:[{sourceId:"a",start:0,end:2},{sourceId:"b",start:2,end:4}]});
    expect(once.nodes[2].data?.speakers).toEqual(["a","b"]);
    const removed = setPrompt(once, "shot", {prompt:"@乙",mentions:[{sourceId:"b",start:0,end:2}]});
    for (const next of [removed, disconnect(doc, "a")]) {
      expect(next.nodes[2].data).toMatchObject({prompt:"@乙", speakers:["b"]});
      expect(next.edges.map(edge => edge.id)).toEqual(["b"]);
    }
    expect(doc.nodes[2].data?.speakers).toEqual(["a","b"]);
  });
});
