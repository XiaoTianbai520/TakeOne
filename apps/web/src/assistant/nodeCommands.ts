import type { AgentCanvasToolCall } from "@/lib/agentTypes";
import { canvasSchemas } from "@/pages/workspace/panels/canvas/canvasSchemas";
import { assetNames, renameAsset } from "../canvas/assetActions";
import type { CanvasEditor } from "../canvas/editor";
import { subjectNameError } from "../canvas/subject";

// 整批核对后只写一次。目标缺失、重名或重复指定时不保留部分修改。
export async function changeNodes(editor: CanvasEditor, { name, args }: AgentCanvasToolCall) {
  const { document, view } = editor.store.getState();
  const nodes = new Map(document.nodes.map(node => [node.id, node]));
  function requireNodes(ids: string[]) {
    if (new Set(ids).size !== ids.length || ids.some(id => !nodes.has(id))) throw new Error("节点重复或已不存在");
  }
  if (name === "moveNodes") {
    const { moves } = canvasSchemas.moveNodes.parse(args);
    requireNodes(moves.map(move => move.nodeId));
    const positions = new Map(moves.map(move => [move.nodeId, move.position]));
    editor.edit(current => ({ ...current, nodes: current.nodes.map(node => {
      const position = positions.get(node.id);
      return position ? { ...node, position } : node;
    }) }), true);
    return;
  }
  if (name === "renameNodes") {
    const { renames } = canvasSchemas.renameNodes.parse(args);
    requireNodes(renames.map(item => item.nodeId));
    editor.edit(current => {
      for (const { nodeId, label } of renames) {
        const node = nodes.get(nodeId)!;
        if (node.type === "canvasGroup") throw new Error("请选择资产节点");
        const issue = node.type === "subjectNode" && subjectNameError(label);
        if (issue) throw new Error(issue);
        if (assetNames(current.nodes, nodeId).has(label)) throw new Error("画布已有同名资产，请另取名称");
        current = renameAsset(current, nodeId, label);
      }
      return current;
    }, true);
    return;
  }
  if (!view) throw new Error("请先打开本次对话绑定的画布");
  if (name === "arrangeCanvas") {
    canvasSchemas.arrangeCanvas.parse(args);
    await view.arrange();
  } else if (name === "fitCanvas") {
    const { nodeIds = [] } = canvasSchemas.fitCanvas.parse(args);
    requireNodes(nodeIds);
    await view.fit(nodeIds);
  } else if (name === "selectNodes") {
    const { nodeIds } = canvasSchemas.selectNodes.parse(args);
    requireNodes(nodeIds);
    view.select(nodeIds);
  } else throw new Error("未知的画布操作");
}
