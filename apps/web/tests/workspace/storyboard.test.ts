import { describe, expect, it, vi } from "vitest";
import { nodeLabels } from "@/nodes/catalog";
import type { CanvasDocument, CanvasNode } from "@/canvas/files";
import { kinds } from "@/canvas/node";
import { available, connectReference, disconnect } from "@/canvas/mentions";
import {
  activeCandidateIndex,
  editorConnectedInputs,
  getNodeOutputMedia,
  isComposedVideo,
  selectCandidate,
  validateConnection,
  waitingInputs,
} from "@/canvas/connections";

vi.mock("plyr", () => ({ default: class {} }));

function baseDoc(nodes: CanvasNode[], edges: CanvasDocument["edges"] = []): CanvasDocument {
  return { toonflowCanvas: true, viewport: { x: 0, y: 0, zoom: 1 }, nodes, edges };
}

describe("剪辑器节点注册与端口校验", () => {
  it("注册 videoEditorNode 且仅接受 video 和 audio 输入端口", () => {
    expect(nodeLabels.videoEditorNode).toBe("剪辑器");
    expect(kinds.videoEditorNode.inputs).toEqual(["video", "audio"]);
    expect(kinds.videoEditorNode.output).toBeUndefined();
  });

  it("允许待产出的上游生成节点提前连线到下游生成节点与剪辑器", () => {
    const doc = baseDoc([
      { id: "still", type: "imageGenerationNode", position: { x: 0, y: 0 }, data: { label: "镜头 01 图片" } },
      { id: "shot", type: "videoGenerationNode", position: { x: 300, y: 0 }, data: { label: "镜头 01 视频" } },
      { id: "voice", type: "audioGenerationNode", position: { x: 300, y: 240 }, data: { label: "镜头 01 配音" } },
      { id: "cut", type: "videoEditorNode", position: { x: 640, y: 0 }, data: { label: "第 1 集剪辑器" } },
    ]);

    expect(validateConnection(doc, { source: "still", target: "shot", sourceHandle: "image", targetHandle: "in" }))
      .toEqual({ valid: true });
    expect(validateConnection(doc, { source: "shot", target: "cut", sourceHandle: "video", targetHandle: "in" }))
      .toEqual({ valid: true });
    expect(validateConnection(doc, { source: "voice", target: "cut", sourceHandle: "audio", targetHandle: "in" }))
      .toEqual({ valid: true });
    expect(available(doc.nodes[0], doc.nodes[1])).toBe(true);
  });

  it("拒绝自连、重复连线与不匹配端口并给出明确原因", () => {
    const doc = baseDoc(
      [
        { id: "still", type: "imageGenerationNode", position: { x: 0, y: 0 }, data: { label: "底图" } },
        { id: "script", type: "textNode", position: { x: 0, y: 200 }, data: { label: "分镜脚本" } },
        { id: "shot", type: "videoGenerationNode", position: { x: 300, y: 0 }, data: { label: "镜头 1" } },
        { id: "cut", type: "videoEditorNode", position: { x: 600, y: 0 }, data: { label: "剪辑器" } },
      ],
      [{ id: "e1", source: "shot", target: "cut", sourceHandle: "video", targetHandle: "in" }],
    );

    const selfLink = validateConnection(doc, { source: "still", target: "still", sourceHandle: "image", targetHandle: "in" });
    expect(selfLink.valid).toBe(false);
    if (!selfLink.valid) expect(selfLink.reason).toContain("自身");

    const imageToEditor = validateConnection(doc, { source: "still", target: "cut", sourceHandle: "image", targetHandle: "in" });
    expect(imageToEditor.valid).toBe(false);
    if (!imageToEditor.valid) expect(imageToEditor.reason).toContain("剪辑器");

    const textToEditor = validateConnection(doc, { source: "script", target: "cut", sourceHandle: "text", targetHandle: "in" });
    expect(textToEditor.valid).toBe(false);

    const wrongHandle = validateConnection(doc, { source: "still", target: "shot", sourceHandle: "video", targetHandle: "in" });
    expect(wrongHandle.valid).toBe(false);

    const duplicate = validateConnection(doc, { source: "shot", target: "cut", sourceHandle: "video", targetHandle: "in" });
    expect(duplicate.valid).toBe(false);
    if (!duplicate.valid) expect(duplicate.reason).toContain("已存在");
  });
});

describe("等待输入状态与上游就绪联动", () => {
  it("下游缺少上游产出时标记等待输入，上游产出后自动就绪", () => {
    const doc = baseDoc(
      [
        { id: "img1", type: "imageGenerationNode", position: { x: 0, y: 0 }, data: { label: "镜头 01 图片" } },
        { id: "vid1", type: "videoGenerationNode", position: { x: 320, y: 0 }, data: {
          label: "镜头 01 视频", prompt: "推镜", mentions: [], fileInputs: [{ sourceId: "img1", role: "参考图" }],
        } },
        { id: "cut", type: "videoEditorNode", position: { x: 640, y: 0 }, data: { label: "剪辑器" } },
      ],
      [
        { id: "e1", source: "img1", target: "vid1", sourceHandle: "image", targetHandle: "in" },
        { id: "e2", source: "vid1", target: "cut", sourceHandle: "video", targetHandle: "in" },
      ],
    );

    const vidWaiting = waitingInputs(doc, "vid1");
    expect(vidWaiting.waiting).toBe(true);
    expect(vidWaiting.missing.map(m => m.sourceId)).toEqual(["img1"]);
    expect(vidWaiting.reason).toContain("等待输入");
    expect(vidWaiting.reason).toContain("镜头 01 图片");

    const cutWaiting = waitingInputs(doc, "cut");
    expect(cutWaiting.waiting).toBe(true);
    expect(cutWaiting.missing.map(m => m.sourceId)).toEqual(["vid1"]);

    // 上游图片生成完成后，视频节点不再等待输入
    const withImage: CanvasDocument = {
      ...doc,
      nodes: doc.nodes.map(n => n.id === "img1" ? {
        ...n,
        data: { ...n.data, outputs: { image: { dataType: "IMAGE", value: { url: "assets/img1/1.png", mimeType: "image/png" } } } },
      } : n),
    };
    expect(waitingInputs(withImage, "vid1").waiting).toBe(false);
    expect(waitingInputs(withImage, "cut").waiting).toBe(true);
  });

  it("提前拖线连接待产出上游会自动建立按节点身份绑定的提及", () => {
    const doc = baseDoc([
      { id: "img-a", type: "imageGenerationNode", position: { x: 0, y: 0 }, data: { label: "海岬灯塔" } },
      { id: "img-b", type: "imageGenerationNode", position: { x: 0, y: 200 }, data: { label: "海岬灯塔" } },
      { id: "vid", type: "videoGenerationNode", position: { x: 320, y: 0 }, data: { label: "镜头 1", prompt: "" } },
    ]);

    const connected = connectReference(doc, "img-a", "vid");
    expect(connected.edges).toHaveLength(1);
    expect(connected.edges[0].source).toBe("img-a");
    expect(connected.nodes[2].data?.mentions).toEqual([{ sourceId: "img-a", start: 0, end: 5 }]);

    // 断开 img-a 不会误伤同名节点 img-b
    const disconnected = disconnect(connected, connected.edges[0].id);
    expect(disconnected.edges).toHaveLength(0);
    expect(disconnected.nodes[2].data?.mentions).toEqual([]);
  });
});

describe("多候选切换、已提交固定与剪辑器版本提示", () => {
  it("四份候选默认第一份，切到第三份后未提交下游跟随，已提交任务与剪辑器已采用版本保留原版并提示可替换", () => {
    const candidates = [1, 2, 3, 4].map(i => ({
      url: `assets/shot1/c${i}.png`,
      mimeType: "image/png",
      assetId: `asset-${i}`,
    }));
    const videoCandidates = [1, 2, 3, 4].map(i => ({
      url: `assets/vid1/v${i}.mp4`,
      mimeType: "video/mp4",
      assetId: `v-asset-${i}`,
    }));
    const doc = baseDoc(
      [
        {
          id: "img1", type: "imageGenerationNode", position: { x: 0, y: 0 },
          data: {
            label: "镜头 01 图片",
            candidates,
            outputs: { image: { dataType: "IMAGE", value: candidates[0] } },
          },
        },
        {
          id: "vid-unsubmitted", type: "videoGenerationNode", position: { x: 320, y: 0 },
          data: { label: "未提交视频", prompt: "@镜头 01 图片 推进", mentions: [{ sourceId: "img1", start: 0, end: 9 }] },
        },
        {
          id: "vid-submitted", type: "videoGenerationNode", position: { x: 320, y: 260 },
          data: {
            label: "已提交视频",
            prompt: "@镜头 01 图片 推进",
            mentions: [{ sourceId: "img1", start: 0, end: 9 }],
            generation: { owner: 7, key: "submitted-key-1" },
            candidates: videoCandidates,
            outputs: { video: { dataType: "VIDEO", value: videoCandidates[0] } },
          },
        },
        {
          id: "cut", type: "videoEditorNode", position: { x: 640, y: 0 },
          data: {
            label: "剪辑器",
            videoClips: [{
              id: "clip-1",
              sourceNodeId: "vid-submitted",
              adoptedOutputUrl: videoCandidates[0].url,
              adoptedVersion: 1,
              trimStartSec: 0,
              trimEndSec: 5,
            }],
          },
        },
      ],
      [
        { id: "e1", source: "img1", target: "vid-unsubmitted", sourceHandle: "image", targetHandle: "in" },
        { id: "e2", source: "img1", target: "vid-submitted", sourceHandle: "image", targetHandle: "in" },
        { id: "e3", source: "vid-submitted", target: "cut", sourceHandle: "video", targetHandle: "in" },
      ],
    );

    expect(activeCandidateIndex(doc.nodes[0], "image")).toBe(0);

    // 切换图片候选到第 3 份（index 2）
    const switchedImg = selectCandidate(doc, "img1", "image", 2);
    expect(activeCandidateIndex(switchedImg.nodes[0], "image")).toBe(2);
    expect(getNodeOutputMedia(switchedImg.nodes[0])?.url).toBe("assets/shot1/c3.png");
    // 已提交任务的 generation 恢复键未被改写
    expect(switchedImg.nodes[2].data?.generation).toEqual({ owner: 7, key: "submitted-key-1" });

    // 切换视频候选到第 3 份（index 2），剪辑器已采用的第 1 份保持原版，同时标记可替换
    const switchedVid = selectCandidate(switchedImg, "vid-submitted", "video", 2);
    const editorInputs = editorConnectedInputs(switchedVid, "cut");
    expect(editorInputs).toHaveLength(1);
    expect(editorInputs[0].ready).toBe(true);
    expect(editorInputs[0].adoptedMismatch).toBe(true);
    expect((switchedVid.nodes[3].data?.videoClips as { adoptedOutputUrl: string }[])[0].adoptedOutputUrl)
      .toBe(videoCandidates[0].url);
  });

  it("断开剪辑器输入线时移除该来源的片段但保留其他来源片段", () => {
    const doc = baseDoc(
      [
        { id: "v1", type: "videoNode", position: { x: 0, y: 0 }, data: { label: "片头" } },
        { id: "v2", type: "videoNode", position: { x: 0, y: 200 }, data: { label: "片尾" } },
        {
          id: "cut", type: "videoEditorNode", position: { x: 400, y: 0 },
          data: {
            label: "剪辑器",
            videoClips: [
              { id: "c1", sourceNodeId: "v1", adoptedOutputUrl: "a.mp4" },
              { id: "c2", sourceNodeId: "v1", adoptedOutputUrl: "a.mp4" },
              { id: "c3", sourceNodeId: "v2", adoptedOutputUrl: "b.mp4" },
            ],
          },
        },
      ],
      [
        { id: "e1", source: "v1", target: "cut", sourceHandle: "video", targetHandle: "in" },
        { id: "e2", source: "v2", target: "cut", sourceHandle: "video", targetHandle: "in" },
      ],
    );

    const next = disconnect(doc, "e1");
    expect(next.edges.map(e => e.id)).toEqual(["e2"]);
    expect(next.nodes[2].data?.videoClips).toEqual([{ id: "c3", sourceNodeId: "v2", adoptedOutputUrl: "b.mp4" }]);
  });
});

describe("合成视频来源识别", () => {
  it("仅依据规范字段 data.origin === 'composed' 识别合成视频节点（ADR 0008）", () => {
    expect(isComposedVideo({ id: "v1", type: "videoNode", position: { x: 0, y: 0 }, data: { origin: "composed" } })).toBe(true);
    expect(isComposedVideo({ id: "v2", type: "videoNode", position: { x: 0, y: 0 }, data: { source: "composed" } })).toBe(false);
    expect(isComposedVideo({ id: "v3", type: "videoNode", position: { x: 0, y: 0 }, data: { composedFromEditorId: "cut-1" } })).toBe(false);
    expect(isComposedVideo({ id: "v3b", type: "videoNode", position: { x: 0, y: 0 }, data: { exportJobId: "job-1" } })).toBe(false);
    expect(isComposedVideo({ id: "v4", type: "videoNode", position: { x: 0, y: 0 }, data: { label: "普通视频" } })).toBe(false);
    expect(isComposedVideo({ id: "vg1", type: "videoGenerationNode", position: { x: 0, y: 0 }, data: { origin: "composed" } })).toBe(false);
  });

  it("editorConnectedInputs 仅读取规范字段 adoptedOutputUrl，不回退旧别名 adoptedUrl", () => {
    const doc = baseDoc(
      [
        {
          id: "v1", type: "videoNode", position: { x: 0, y: 0 },
          data: { outputs: { video: { dataType: "VIDEO", value: { url: "assets/v1/new.mp4", mimeType: "video/mp4" } } } },
        },
        {
          id: "cut", type: "videoEditorNode", position: { x: 300, y: 0 },
          data: {
            videoClips: [{ id: "c1", sourceNodeId: "v1", adoptedUrl: "assets/v1/old.mp4" }],
          },
        },
      ],
      [{ id: "e1", source: "v1", target: "cut", sourceHandle: "video", targetHandle: "in" }],
    );
    const inputs = editorConnectedInputs(doc, "cut");
    expect(inputs[0].adoptedMismatch).toBe(false);
  });
});
