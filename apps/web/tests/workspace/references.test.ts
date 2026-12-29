import { describe, expect, it, vi } from "vitest";
import { modelParameters } from "@/canvas/modelParameters";
import type { MediaModel } from "@/mediaModels";
import type { CanvasDocument } from "@/canvas/files";
import { connectReference, disconnect, setPrompt, splicePrompt, promptOf } from "@/canvas/mentions";

vi.mock("plyr", () => ({default: class {}}));

import { waitingInputs } from "@/canvas/connections";
import samples from "../../../../docs/api/122/canvas.json";
const scene: CanvasDocument = JSON.parse(samples.save.request.body);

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

it("批量模型的预览也只传单结果参数，未填写必填的工作流参数不得执行", () => {
  const image = { type:"image", protocol:"comfyui", batch:true, imageRatios:["16:9"],
    customParameters:[{ name:"style", type:"string", required:true, label:"风格" }] } as MediaModel;
  const missing = modelParameters("image",image,{},()=>{});
  expect(missing.values).not.toHaveProperty("n");
  expect(missing.problems).toEqual([expect.stringContaining("风格")]);
  const valid = modelParameters("image",image,{other:{style:"油画"}},()=>{});
  expect(valid.values).toEqual({ratio:"16:9",other:{style:"油画"}});
  expect(valid.problems).toEqual([]);
});

describe("四类节点的直接参考", () => {
  it("可预连空节点，删除最后一次提及才断开，保留其他来源和文字", () => {
    const doc = structuredClone(scene);
    delete doc.nodes[1].data!.outputs;
    const linked = connectReference(doc, "song", "v1");
    expect(linked.edges).toEqual([doc.edges[0], {id: expect.any(String), source:"song",target:"v1"}]);
    expect(waitingInputs(linked, "v1").missing.map(source => source.sourceId)).toEqual(["img"]);
    const prompt = promptOf(linked.nodes[3]);
    const once = setPrompt(linked, "v1", splicePrompt(prompt, 2, 4, "").input);
    expect(once.edges).toEqual(linked.edges);
    for (const result of [setPrompt(once, "v1", splicePrompt(promptOf(once.nodes[3]), 6, 8, "").input), disconnect(linked, "e1")]) {
      expect(result.edges).toEqual([linked.edges[1]]);
      expect(result.nodes[3].data).toMatchObject({ prompt:"   回望\n @旁白", mentions:[{sourceId:"song",start:7,end:10}] });
      expect(waitingInputs(result,"v1").waiting).toBe(false);
    }
    expect(connectReference(doc, "img", "story").edges).toHaveLength(2);
    expect(connectReference(doc, "song", "story")).toBe(doc);
  });
});
