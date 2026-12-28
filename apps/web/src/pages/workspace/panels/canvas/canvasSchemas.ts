import { z } from "zod";
import type { NodeToolInfo } from "../../../../lib/agentTypes";

// 前端校验画布工具参数，Java Agent 运行时维护工具描述与注册表。

const nodeId = z.string().min(1).max(256);
const position = z.strictObject({ x: z.number().finite(), y: z.number().finite() });
const canvasId = nodeId.optional();
const cursor = z.string().min(1).max(4096).optional();
const nodeIds = z.array(nodeId).min(1).max(20);

export const canvasSchemas = {
  getCanvas: z.strictObject({
    canvasId,
    include: z.array(z.enum(["canvases", "nodeTypes"])).max(2).optional(),
    cursor,
    limit: z.number().int().min(1).max(100).default(30),
  }),
  findCanvasNodes: z.strictObject({
    canvasId,
    query: z.string().max(200).optional(),
    types: z.array(nodeId).max(20).optional(),
    selectedOnly: z.boolean().optional(),
    cursor,
    limit: z.number().int().min(1).max(100).default(30),
  }),
  getCanvasNodes: z.strictObject({
    canvasId,
    nodeIds: nodeIds.refine(value => new Set(value).size === value.length, "nodeIds 不能重复，请先去重"),
    fields: z.array(z.enum(["label", "type", "position", "ports", "data", "outputs"])).max(6).default(["label", "type", "position"]),
    dataKeys: z.array(nodeId).min(1).max(20).optional(),
    path: z.array(z.string().max(256)).min(1).max(64)
      .refine(value => ["label", "type", "position", "ports", "data", "outputs"].includes(value[0]!), "path 必须从节点投影字段开始")
      .refine(value => new TextEncoder().encode(JSON.stringify(value)).byteLength <= 2048, "path 的 JSON UTF-8 长度不能超过 2048 字节").optional(),
    valueOffset: z.number().int().min(0).default(0),
    valueLimit: z.number().int().min(1).max(100).default(30),
    textOffset: z.number().int().min(0).default(0),
    textLimit: z.number().int().min(1).max(4000).default(1000),
    cursor,
  }).refine(value => Boolean(value.path) || (value.textOffset === 0 && value.valueOffset === 0), "textOffset 或 valueOffset 大于 0 时必须提供 path"),
  getCanvasEdges: z.strictObject({
    canvasId,
    nodeIds: nodeIds.optional(),
    direction: z.enum(["incoming", "outgoing", "both"]).default("both"),
    cursor,
    limit: z.number().int().min(1).max(200).default(100),
  }),
  getNodeTools: z.strictObject({
    canvasId,
    nodeIds: nodeIds.refine(value => new Set(value).size === value.length, "nodeIds 不能重复，请先去重"),
    names: z.array(nodeId).min(1).max(20).optional(),
    cursor,
    limit: z.number().int().min(1).max(50).default(20),
  }),
  addNode: z.strictObject({
    type: z.string().min(1),
    position,
    label: z.string().trim().min(1).max(200).optional(),
    data: z.record(z.string(), z.json()).optional(),
  }),
  connectEdges: z.strictObject({
    edges: z.array(z.strictObject({
      source: nodeId,
      target: nodeId,
      sourceHandle: z.string().min(1).max(64).optional(),
      targetHandle: z.string().min(1).max(64).optional(),
      role: z.enum(["参考图", "首帧", "尾帧", "参考视频", "参考音频"]).optional(),
    })).min(1).max(64),
  }),
  arrangeStoryboard: z.strictObject({
    editorId: nodeId,
    shots: z.array(z.strictObject({
      shotNumber: z.string().trim().min(1).max(64),
      image: z.strictObject({
        providerId: z.string().min(1),
        modelId: z.string().min(1),
        modelLabel: z.string().min(1).optional(),
        prompt: z.string().min(1).max(100000),
        n: z.number().int().min(1).max(100).optional(),
        size: z.string().min(1).optional(),
        ratio: z.string().min(1).optional(),
      }).optional(),
      video: z.strictObject({
        providerId: z.string().min(1),
        modelId: z.string().min(1),
        modelLabel: z.string().min(1).optional(),
        prompt: z.string().min(1).max(100000),
        duration: z.number().int().positive().optional(),
        resolution: z.string().min(1).optional(),
        ratio: z.string().min(1).optional(),
        generateAudio: z.boolean().optional(),
      }).optional(),
      audio: z.strictObject({
        providerId: z.string().min(1),
        modelId: z.string().min(1),
        modelLabel: z.string().min(1).optional(),
        prompt: z.string().min(1).max(100000),
        voice: z.string().min(1).optional(),
        sampleRate: z.number().int().positive().optional(),
      }).optional(),
    })).min(1).max(50),
  }),
  moveNodes: z.strictObject({ moves: z.array(z.strictObject({ nodeId, position })).min(1).max(64) }),
  renameNodes: z.strictObject({ renames: z.array(z.strictObject({ nodeId, label: z.string().trim().min(1).max(200) })).min(1).max(64) }),
  selectNodes: z.strictObject({ nodeIds: z.array(nodeId) }),
  arrangeCanvas: z.strictObject({}),
  fitCanvas: z.strictObject({ nodeIds: z.array(nodeId).optional() }),
  getVideoEditorDraft: z.strictObject({
    editorId: nodeId,
  }),
  updateVideoEditorDraft: z.strictObject({
    editorId: nodeId,
    expectedFileId: z.string().min(1).optional(),
    expectedRevision: z.string().min(1).optional(),
    videoClips: z.array(z.record(z.string(), z.json())).optional(),
    audioClips: z.array(z.record(z.string(), z.json())).optional(),
    subtitles: z.array(z.record(z.string(), z.json())).optional(),
    audioTracks: z.array(z.strictObject({
      id: z.string().min(1).max(64),
      name: z.string().min(1).max(100),
      kind: z.enum(["voice", "bgm", "sfx"]),
    })).optional(),
    exportSettings: z.strictObject({
      resolution: z.enum(["1080P", "720P"]).optional(),
      fps: z.union([z.literal(24), z.literal(25), z.literal(30)]).optional(),
      format: z.literal("mp4").optional(),
    }).optional(),
    videoOrder: z.array(z.string().min(1)).optional(),
    videoUpdates: z.array(z.strictObject({
      id: z.string().min(1),
      trimStartSec: z.number().nonnegative().optional(),
      trimEndSec: z.number().positive().optional(),
      volume: z.number().min(0).max(100).optional(),
      muted: z.boolean().optional(),
    })).optional(),
    audioUpdates: z.array(z.strictObject({
      id: z.string().min(1),
      trackId: z.string().min(1).optional(),
      startTimeSec: z.number().nonnegative().optional(),
      durationSec: z.number().positive().optional(),
      volume: z.number().min(0).max(100).optional(),
      fadeInSec: z.number().nonnegative().optional(),
      fadeOutSec: z.number().nonnegative().optional(),
      muted: z.boolean().optional(),
      linkedClipId: z.string().nullable().optional(),
    })).optional(),
    subtitleUpdates: z.array(z.strictObject({
      id: z.string().min(1),
      text: z.string().optional(),
      startTimeSec: z.number().nonnegative().optional(),
      durationSec: z.number().positive().optional(),
      linkedClipId: z.string().nullable().optional(),
    })).optional(),
    addSubtitles: z.array(z.strictObject({
      text: z.string().min(1),
      startTimeSec: z.number().nonnegative(),
      durationSec: z.number().positive(),
      linkedClipId: z.string().min(1).optional(),
    })).optional(),
    adoptSourceIds: z.array(nodeId).optional(),
  }),
  nodeTools: z.strictObject({ nodeId, name: z.templateLiteral(["node:", z.string().regex(/^[a-z][a-zA-Z0-9]{0,63}$/)]), args: z.record(z.string(), z.json()) }),
};

export type CanvasOperationName = keyof typeof canvasSchemas;

// 画布工具调用请求：name 为操作名，args 为未经校验的原始入参，进入各操作前按 canvasSchemas 解析。
export interface CanvasToolCall {
  name: string;
  args: Record<string, unknown>;
}

// 画布基本信息：会话创建与画布重定向时提交给 Java Agent 运行时 的 { id, tools } 结构。
export interface CanvasInfo {
  id: string;
  tools: NodeToolInfo[];
}

// 画布上下文：会话侧注入的调用入口，节点函数通过 getNodeTools 按需发现，初始化不携带节点清单。
// 浏览器侧只传请求与中止信号，工具调用 ID 由 Java Agent 运行时 维护。
export interface CanvasContext extends CanvasInfo {
  getNodeLabel?(nodeId: string): string | undefined;
  call(request: CanvasToolCall, signal?: AbortSignal): Promise<unknown>;
}
