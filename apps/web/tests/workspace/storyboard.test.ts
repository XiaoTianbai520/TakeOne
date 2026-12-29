import { expect, it } from "vitest";
import { isComposedVideo, validateConnection, waitingInputs } from "@/canvas/connections";
import { connectReference, disconnect } from "@/canvas/mentions";
import type { CanvasDocument } from "@/canvas/files";
import history from "../../../../docs/api/122/history.json";

const scene: CanvasDocument = JSON.parse(history.reload.response.body.data.text);

it.each([
  ["img", "img", "自身"], ["img", "v1", "重复连线"], ["song", "img", "不支持"],
  ["v1", "img", "不支持"], ["song", "story", "不支持"], ["deleted", "story", "存在的节点"],
])("拒绝无效连接 %s → %s 并说明原因", (source, target, reason) => {
  expect(validateConnection(scene, { source, target })).toEqual({ valid: false, reason: expect.stringContaining(reason) });
  expect(connectReference(scene, source, target)).toBe(scene);
});

it("合成作品与普通视频共用引用和断线，保持服务端交付身份", () => {
  const output = scene.nodes.find(n => n.id === "out")!;
  expect(isComposedVideo(output)).toBe(true);
  const doc = connectReference(scene, "out", "v2");
  expect(doc.edges.at(-1)).toEqual({ id: expect.any(String), source: "out", target: "v2" });
  expect(waitingInputs(doc, "v2").waiting).toBe(false);
  const cleared = disconnect(doc, doc.edges.at(-1)!.id);
  expect(cleared.edges).toEqual(scene.edges);
  expect(cleared.nodes.find(n => n.id === "out")).toBe(output);
});

it("等待空上游时保留预连，就绪时不改变引用或发起任务", () => {
  const doc = structuredClone(scene);
  const img = doc.nodes.find(n => n.id === "img")!;
  const outputs = img.data!.outputs;
  delete img.data!.outputs;
  expect(waitingInputs(doc, "v1")).toMatchObject({waiting:true, missing:[{sourceId:"img",label:"海",output:"image"}]});
  img.data!.outputs = outputs;
  expect(waitingInputs(doc, "v1").waiting).toBe(false);
  expect(doc).toEqual(scene);
});
