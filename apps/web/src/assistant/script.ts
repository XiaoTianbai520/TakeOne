import { z } from "zod";
import { saveCanvasText } from "@/lib/canvasText";
import { changeNodes } from "./nodeCommands";
import type { AgentCanvasToolCall, NodeToolInfo } from "@/lib/agentTypes";
import { canvasSchemas } from "@/pages/workspace/panels/canvas/canvasSchemas";
import { createCanvasQueries, isCanvasRead } from "@/pages/workspace/panels/canvas/canvasQueries";
import type { CanvasEditor } from "../canvas/editor";
import type { CanvasDocument, CanvasNode } from "../canvas/files";
import { kind, label, nodeLabels } from "../canvas/node";
import { nextAssetName } from "../canvas/assetActions";
import { validateConnection } from "../canvas/connections";
import { fileInputs } from "../canvas/mentions";
import {
  addSubtitle,
  adoptSourceVersion,
  connectedEditorSources,
  detectReplaceableSources,
  linkAudioClip,
  linkSubtitle,
  readEditorDraft,
  syncLinkedTimes,
  updateAudioClip,
  updateSubtitle,
  updateVideoClip,
  writeEditorDraft,
  type VideoEditorDraft,
} from "../canvas/videoEditorDraft";
import { previewKey } from "../markdown/draft";
import { queryClient } from "../session";

const fresh = z.strictObject({ text: z.string() });
const update = fresh.extend({ fileId: z.string().min(1), revision: z.string().regex(/^[1-9]\d*$/) });
const queries = new WeakMap<CanvasEditor, ReturnType<typeof createCanvasQueries>>();

const allowedAddTypes = new Set([
  "textNode",
  "imageGenerationNode",
  "videoGenerationNode",
  "audioGenerationNode",
  "videoEditorNode",
]);

const forbiddenArrangeFields = ["generation", "outputs", "candidates", "selectedCandidateIndex", "generationFailed"];

function sanitizeArrangeData(raw?: Record<string, unknown>) {
  if (!raw) return {};
  const clean: Record<string, unknown> = { ...raw };
  for (const key of forbiddenArrangeFields) delete clean[key];
  return clean;
}

function defaultFileRole(output: string): "参考图" | "参考视频" | "参考音频" | undefined {
  if (output === "image") return "参考图";
  if (output === "video") return "参考视频";
  if (output === "audio") return "参考音频";
  return undefined;
}

function applyConnectEdges(
  doc: CanvasDocument,
  requests: z.infer<typeof canvasSchemas.connectEdges>["edges"],
): CanvasDocument {
  let current = doc;
  for (const item of requests) {
    const source = current.nodes.find(node => node.id === item.source);
    const target = current.nodes.find(node => node.id === item.target);
    const output = source && kind(source)?.output;
    const sourceHandle = item.sourceHandle ?? output;
    const targetHandle = item.targetHandle ?? "in";
    const check = validateConnection(current, {
      source: item.source,
      target: item.target,
      sourceHandle,
      targetHandle,
    });
    if (!check.valid) throw new Error(check.reason);
    const nextEdges = [
      ...current.edges,
      { id: crypto.randomUUID(), source: item.source, target: item.target, sourceHandle, targetHandle },
    ];
    let nextNodes = current.nodes;
    if (target?.type?.endsWith("GenerationNode") && output) {
      const role = item.role ?? defaultFileRole(output);
      if (role) {
        const existingFiles = fileInputs(target);
        if (!existingFiles.some(entry => entry.sourceId === item.source)) {
          const existingMentions = Array.isArray(target.data?.mentions) ? target.data.mentions : [];
          nextNodes = current.nodes.map(node => node.id === target.id
            ? {
              ...node,
              data: {
                ...node.data,
                prompt: typeof node.data?.prompt === "string" ? node.data.prompt : "",
                mentions: existingMentions,
                fileInputs: [...existingFiles, { sourceId: item.source, role }],
              },
            }
            : node);
        }
      }
    }
    current = { ...current, nodes: nextNodes, edges: nextEdges };
  }
  return current;
}

function applyArrangeStoryboard(
  doc: CanvasDocument,
  args: z.infer<typeof canvasSchemas.arrangeStoryboard>,
) {
  const editorNode = doc.nodes.find(node => node.id === args.editorId && node.type === "videoEditorNode");
  if (!editorNode) throw new Error("请指定当前画布中的剪辑器");
  const seenNumbers = new Set<string>();
  const nodes: CanvasNode[] = doc.nodes.slice();
  const edges = doc.edges.slice();
  const results: Array<{
    shotNumber: string;
    imageNodeId?: string;
    videoNodeId?: string;
    audioNodeId?: string;
    status: string;
    reason: string;
  }> = [];

  let y = editorNode.position.y;
  const baseX = editorNode.position.x;

  for (const shot of args.shots) {
    if (seenNumbers.has(shot.shotNumber)) throw new Error("请按不同镜号提供镜头设置");
    seenNumbers.add(shot.shotNumber);

    let imageNodeId: string | undefined;
    let videoNodeId: string | undefined;
    let audioNodeId: string | undefined;

    if (shot.image) {
      imageNodeId = crypto.randomUUID();
      const { providerId, modelId, modelLabel, ...rest } = shot.image;
      nodes.push({
        id: imageNodeId,
        type: "imageGenerationNode",
        position: { x: baseX - 720, y },
        data: {
          ...rest,
          n: rest.n ?? 1,
          label: nextAssetName(nodes, `镜头 ${shot.shotNumber} 图片`),
          shotNumber: shot.shotNumber,
          model: JSON.stringify([providerId, modelId]),
          ...(modelLabel ? { modelLabel } : {}),
          mentions: [],
          fileInputs: [],
        },
      });
    }

    if (shot.video) {
      videoNodeId = crypto.randomUUID();
      const { providerId, modelId, modelLabel, ...rest } = shot.video;
      nodes.push({
        id: videoNodeId,
        type: "videoGenerationNode",
        position: { x: baseX - 360, y },
        data: {
          ...rest,
          label: nextAssetName(nodes, `镜头 ${shot.shotNumber} 视频`),
          shotNumber: shot.shotNumber,
          model: JSON.stringify([providerId, modelId]),
          ...(modelLabel ? { modelLabel } : {}),
          mentions: [],
          fileInputs: imageNodeId ? [{ sourceId: imageNodeId, role: "参考图" }] : [],
        },
      });
      if (imageNodeId) {
        edges.push({
          id: crypto.randomUUID(),
          source: imageNodeId,
          target: videoNodeId,
          sourceHandle: "image",
          targetHandle: "in",
        });
      }
      edges.push({
        id: crypto.randomUUID(),
        source: videoNodeId,
        target: args.editorId,
        sourceHandle: "video",
        targetHandle: "in",
      });
    }

    if (shot.audio) {
      audioNodeId = crypto.randomUUID();
      const { providerId, modelId, modelLabel, ...rest } = shot.audio;
      nodes.push({
        id: audioNodeId,
        type: "audioGenerationNode",
        position: { x: baseX - 360, y: y + 180 },
        data: {
          ...rest,
          label: nextAssetName(nodes, `镜头 ${shot.shotNumber} 音频`),
          shotNumber: shot.shotNumber,
          model: JSON.stringify([providerId, modelId]),
          ...(modelLabel ? { modelLabel } : {}),
          mentions: [],
          fileInputs: [],
        },
      });
      edges.push({
        id: crypto.randomUUID(),
        source: audioNodeId,
        target: args.editorId,
        sourceHandle: "audio",
        targetHandle: "in",
      });
    }

    results.push({
      shotNumber: shot.shotNumber,
      ...(imageNodeId ? { imageNodeId } : {}),
      ...(videoNodeId ? { videoNodeId } : {}),
      ...(audioNodeId ? { audioNodeId } : {}),
      status: "等待输入",
      reason: imageNodeId && videoNodeId ? "视频等待本镜图片，剪辑器等待视频" : "剪辑器等待上游生成产物",
    });
    y += 320;
  }

  return {
    document: { ...doc, nodes, edges },
    shots: results,
  };
}

function reader(editor: CanvasEditor) {
  const cached = queries.get(editor);
  if (cached) return cached;
  const state = editor.store.getState;
  const nodes = () => state().document.nodes.map(node => ({
    ...node, selected: !!state().selected?.has(node.id), data: node.data ?? {},
  }));
  const read = createCanvasQueries({
    nodes, edges: () => state().document.edges, findNode: id => nodes().find(node => node.id === id),
    viewport: () => state().document.viewport, selectedCount: () => state().selected?.size ?? 0,
    nodeRevision: editor.revision, edgeRevision: editor.revision,
    // 普通流只绑定发送时的画布，不枚举项目内其他画布。
    canvases: async () => [{ id: editor.path, name: editor.path.slice(0, -5) }],
    nodeTypes: () => (Object.entries(nodeLabels) as Array<[string, string]>).map(([type, title]) => ({ type, label: title })),
    nodeTools: () => ({
      version: 1,
      *list(ids, names): IterableIterator<NodeToolInfo> {
        if (names && !names.includes("node:setText")) return;
        for (const node of nodes()) {
          if (node.type !== "textNode" || !ids.includes(node.id)) continue;
          const path = node.data.textPath;
          yield {
            nodeId: node.id, nodeLabel: label(node), name: "node:setText",
            description: path ? "先用 read 读取正文并传回 fileId 和 revision，再修改完整正文" : "写入完整剧本正文",
            parameters: z.toJSONSchema(path ? update : fresh, { target: "draft-07" }),
          };
        }
      },
    }),
  });
  queries.set(editor, read);
  return read;
}

async function saved(editor: CanvasEditor) {
  if (!await editor.flush()) throw new Error("画布未保存，请先处理冲突");
}

export async function scriptCall(editor: CanvasEditor, call: AgentCanvasToolCall, signal: AbortSignal) {
  const { store, files, fileId: canvasFileId, path: canvasPath } = editor;
  await saved(editor);
  signal.throwIfAborted();
  if (!canvasFileId) throw new Error("未能确认画布文件身份，请重新打开");
  const file = await files.stat(canvasPath, signal);
  if (file.id !== canvasFileId || (file.revision !== editor.revision() && file.sha256 !== editor.revision())) {
    throw new Error("画布文件或版本已更改，请重新打开");
  }
  signal.throwIfAborted();
  if (isCanvasRead(call.name)) return reader(editor)(call, canvasPath, signal);
  if (call.name === "addNode") {
    const args = canvasSchemas.addNode.parse(call.args);
    if (!allowedAddTypes.has(args.type)) throw new Error("请使用对应的媒体工具");
    const defaultLabel = nodeLabels[args.type as keyof typeof nodeLabels] ?? "节点";
    const title = nextAssetName(store.getState().document.nodes, args.label ?? defaultLabel);
    const extra = sanitizeArrangeData(args.data as Record<string, unknown> | undefined);
    const node: CanvasNode = {
      id: crypto.randomUUID(),
      type: args.type,
      position: args.position,
      data: { ...extra, label: title },
    };
    editor.edit(doc => ({ ...doc, nodes: [...doc.nodes, node] }), true);
    await saved(editor);
    return { node: { id: node.id, type: node.type, label: title, position: node.position } };
  }
  if (call.name === "connectEdges") {
    const args = canvasSchemas.connectEdges.parse(call.args);
    const next = applyConnectEdges(store.getState().document, args.edges);
    editor.edit(() => next, true);
    await saved(editor);
    return { ok: true, edgeCount: next.edges.length, revision: editor.revision() };
  }
  if (call.name === "arrangeStoryboard") {
    const args = canvasSchemas.arrangeStoryboard.parse(call.args);
    const arranged = applyArrangeStoryboard(store.getState().document, args);
    editor.edit(() => arranged.document, true);
    await saved(editor);
    return { editorId: args.editorId, shots: arranged.shots, revision: editor.revision() };
  }
  if (call.name === "getVideoEditorDraft") {
    const args = canvasSchemas.getVideoEditorDraft.parse(call.args);
    const doc = store.getState().document;
    const node = doc.nodes.find(item => item.id === args.editorId && item.type === "videoEditorNode");
    if (!node) throw new Error("未找到目标剪辑器节点");
    const draft = readEditorDraft(node, doc);
    return {
      editorId: args.editorId,
      fileId: canvasFileId,
      revision: editor.revision(),
      draft,
      connectedSources: connectedEditorSources(doc, args.editorId),
      replaceableSources: detectReplaceableSources(doc, args.editorId),
    };
  }
  if (call.name === "updateVideoEditorDraft") {
    const args = canvasSchemas.updateVideoEditorDraft.parse(call.args);
    if (args.expectedFileId && args.expectedFileId !== canvasFileId) {
      throw new Error("草稿版本冲突，画布文件已更换，已保留本地人工修改");
    }
    if (args.expectedRevision && args.expectedRevision !== editor.revision()) {
      throw new Error("草稿版本冲突，检测到人工已保存的新修改，请重新读取后再规划");
    }
    const beforeDoc = store.getState().document;
    const node = beforeDoc.nodes.find(item => item.id === args.editorId && item.type === "videoEditorNode");
    if (!node) throw new Error("未找到目标剪辑器节点");

    // 合并整批助手修改为一次草稿变更，单次撤销即可整体还原。
    const baseNode: CanvasNode = {
      ...node,
      data: {
        ...node.data,
        ...(args.videoClips ? { videoClips: args.videoClips } : {}),
        ...(args.audioClips ? { audioClips: args.audioClips } : {}),
        ...(args.subtitles ? { subtitles: args.subtitles } : {}),
        ...(args.audioTracks ? { audioTracks: args.audioTracks } : {}),
      },
    };
    let nextDraft: VideoEditorDraft = readEditorDraft(baseNode, beforeDoc);
    if (args.exportSettings) {
      nextDraft = {
        ...nextDraft,
        exportSettings: { ...nextDraft.exportSettings, ...args.exportSettings },
      };
    }
    if (args.videoOrder?.length) {
      const byId = new Map(nextDraft.videoClips.map(c => [c.id, c]));
      const ordered = args.videoOrder.map(id => byId.get(id)).filter((c): c is NonNullable<typeof c> => !!c);
      const rest = nextDraft.videoClips.filter(c => !args.videoOrder!.includes(c.id));
      nextDraft = syncLinkedTimes({ ...nextDraft, videoClips: [...ordered, ...rest], draftInitialized: true });
    }
    if (args.videoUpdates) {
      for (const patch of args.videoUpdates) {
        nextDraft = updateVideoClip(nextDraft, patch.id, patch);
      }
    }
    if (args.audioUpdates) {
      for (const patch of args.audioUpdates) {
        const { linkedClipId, ...rest } = patch;
        nextDraft = updateAudioClip(nextDraft, patch.id, rest);
        if (linkedClipId !== undefined) {
          nextDraft = linkAudioClip(nextDraft, patch.id, linkedClipId ?? undefined);
        }
      }
    }
    if (args.subtitleUpdates) {
      for (const patch of args.subtitleUpdates) {
        const { linkedClipId, ...rest } = patch;
        nextDraft = updateSubtitle(nextDraft, patch.id, rest);
        if (linkedClipId !== undefined) {
          nextDraft = linkSubtitle(nextDraft, patch.id, linkedClipId ?? undefined);
        }
      }
    }
    if (args.addSubtitles) {
      for (const item of args.addSubtitles) {
        nextDraft = addSubtitle(nextDraft, item);
      }
    }
    if (args.adoptSourceIds?.length) {
      const sources = connectedEditorSources(beforeDoc, args.editorId);
      for (const sourceId of args.adoptSourceIds) {
        const src = sources.find(item => item.sourceNodeId === sourceId && item.ready);
        if (src) nextDraft = adoptSourceVersion(nextDraft, src);
      }
    }

    let writtenData: CanvasNode["data"];
    const committed = await editor.commitUndoable(doc => {
      // 等待前序保存时版本和目标草稿都可能发生变化。
      if ((args.expectedRevision && args.expectedRevision !== editor.revision())
          || doc.nodes.find(item => item.id === node.id)?.data !== node.data) {
        throw new Error("草稿版本冲突，已保留人工修改，请重新读取后再规划");
      }
      const next = writeEditorDraft(doc, node.id, nextDraft);
      writtenData = next.nodes.find(item => item.id === node.id)?.data;
      return next;
    });
    if (!committed.ok) {
      throw new Error(committed.error);
    }
    if (!writtenData || store.getState().document.nodes.find(item => item.id === node.id)?.data !== writtenData) {
      throw new Error("草稿版本冲突，写入期间剪辑器已更改或删除，请重新读取后再规划");
    }
    return {
      editorId: args.editorId,
      fileId: canvasFileId,
      revision: editor.revision(),
      draft: nextDraft,
    };
  }
  if (call.name !== "nodeTools") {
    await changeNodes(editor, call);
    await saved(editor);
    return { ok: true, revision: editor.revision() };
  }
  if (call.args.name !== "node:setText") throw new Error("仅支持文本节点的剧本写入");
  const { nodeId, args } = canvasSchemas.nodeTools.parse(call.args);
  const node = store.getState().document.nodes.find(item => item.id === nodeId);
  if (node?.type !== "textNode") throw new Error("未找到目标文本节点");
  if (store.getState().scriptId === nodeId) throw new Error("正在手动编辑，请稍后重新读取正文");
  const path = "assets/" + nodeId + "/content.md";
  let fileId: string, revision: string;
  if (node.data?.textPath === undefined) {
    if (node.data?.textSnapshot !== undefined || (node.data?.outputs && Object.hasOwn(node.data.outputs, "text"))) {
      throw new Error("请先从画布打开并核对已有正文");
    }
    const { text } = fresh.parse(args);
    const savedRef = await editor.createScript(nodeId, text, signal);
    fileId = savedRef.fileId;
    revision = savedRef.revision;
  } else {
    if (node.data.textPath !== path) throw new Error("节点正文引用无效");
    const input = update.parse(args);
    const savedRef = await saveCanvasText(
      {
        canvas: editor.identity(),
        nodeId,
        fileId: input.fileId,
        revision: input.revision,
        text: input.text,
      },
      signal,
    );
    signal.throwIfAborted();
    if (store.getState().scriptId === nodeId || !store.getState().document.nodes.some(item => item.id === nodeId)) {
      throw new Error("节点已变化，请重新核对正文");
    }
    fileId = savedRef.fileId;
    revision = savedRef.revision;
  }
  void queryClient.invalidateQueries({ queryKey: previewKey(files, path) });
  return { delivery: { type: "script", projectId: files.projectId, canvasPath, canvasFileId, nodeId, label: label(node), fileId, revision, path } };
}
