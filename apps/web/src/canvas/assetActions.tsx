import { Button, Input, Label, Modal, TextField } from "@heroui/react";
import { hashKey } from "@tanstack/react-query";
import { Copy, Pencil, Redo2, Trash2, Undo2 } from "lucide-react";
import { useEffect, useState } from "react";
import { copyCanvasText, readCanvasText, type CanvasTextRef } from "@/lib/canvasText";
import { errorText } from "../session";
import { useCanvas, useEditor } from "./editor";
import type { CanvasDocument, CanvasNode } from "./files";
import { disconnect, rewriteReferences } from "./mentions";
import { adjacentPosition } from "./attachMedia";
import { label } from "./nodeTypes";

export function assetNames(nodes: CanvasNode[], except?: string) {
  return new Set(nodes.filter(n => n.type !== "canvasGroup" && n.id !== except).map(n => label(n).trim()));
}

export function nextAssetName(nodes: CanvasNode[], base: string) {
  const names = assetNames(nodes);
  let name = base.trim();
  for (let i = 1; names.has(name); i++) name = base.trim() + " " + i;
  return name;
}

export function removeAsset(current: CanvasDocument, id: string) {
  for (const edge of current.edges) {
    if (edge.source === id) current = disconnect(current, edge.id);
  }
  return { ...current, nodes: current.nodes.filter(item => item.id !== id),
    edges: current.edges.filter(edge => edge.source !== id && edge.target !== id) };
}

export function renameAsset(current: CanvasDocument, id: string, name: string) {
  current = rewriteReferences(current, id, name);
  return { ...current, nodes: current.nodes.map(item => item.id === id
    ? { ...item, data: { ...item.data, label: name } } : item) };
}

export function AssetActions({ node }: { node: CanvasNode }) {
  const editor = useEditor();
  const [name, change] = useState<string>();
  const [message, report] = useState("");
  const [busy, setBusy] = useState(false);
  const title = label(node);
  function rename() {
    const value = name?.trim();
    if (!value) return report("请输入资产名称");
    if (assetNames(editor.store.getState().document.nodes, node.id).has(value)) return report("画布已有同名资产，请另取名称");
    editor.edit(current => renameAsset(current, node.id, value), true);
    change(undefined);
  }

  async function copy() {
    if (busy) return;
    setBusy(true);
    report("");
    editor.store.getState().view?.reportError?.("");
    let copiedText = false;
    try {
      const id = crypto.randomUUID();
      const data = structuredClone(node.data ?? {});
      delete data.generation;
      delete data.exportJobId;
      if (node.type === "textNode") {
        delete data.originalPath;
        delete data.originalName;
        if (typeof data.textPath === "string") {
          if (data.textPath !== "assets/" + node.id + "/content.md") throw new Error("文本路径无效");
          if (!await editor.flush()) throw new Error(editor.store.getState().error);
          const canvas = editor.identity();
          const {document,view} = editor.store.getState();
          const current = document.nodes.find(item => item.id === node.id && item.data?.textPath === data.textPath);
          if (!current) throw new Error("正文引用已变化，请重新打开画布");
          const {source} = await readCanvasText<CanvasTextRef>({kind:"canvasText",canvas,nodeId:node.id});
          const copy = await copyCanvasText({
            source, canvas, label:nextAssetName(document.nodes,label(current)),
            ...adjacentPosition(document.nodes,current,view?.measure),
          });
          copiedText = true;
          // 服务端只复制正文。仅在同一回执版本上补回原节点的设置、提及和输入边。
          await editor.acceptPlacement(canvas.revision,copy.canvas.revision,doc => {
            const created = doc.nodes.find(item => item.id === copy.nodeId);
            if (!created || created.data?.textPath !== "assets/" + copy.nodeId + "/content.md") throw new Error("正文绑定已变化");
            const settings: Record<string,unknown> = { ...current.data, label:label(created),textPath:created.data.textPath };
            delete settings.originalPath;
            delete settings.originalName;
            if (hashKey([settings]) === hashKey([created.data])) return doc;
            const inputs = doc.edges.filter(edge => edge.target === node.id)
              .map(edge => ({ ...edge,id:crypto.randomUUID(),target:copy.nodeId }));
            return { ...doc, nodes:doc.nodes.map(item => item === created ? {...item,data:settings} : item),
              edges:[...doc.edges,...inputs] };
          });
          if (editor.revision() !== copy.canvas.revision) throw new Error("画布已有其他修改");
          if (!await editor.flush()) throw new Error(editor.store.getState().error);
          editor.reveal(copy.nodeId);
          return;
        }
      }
      editor.edit(current => {
        if (!current.nodes.some(item => item.id === node.id)) return current;
        data.label = nextAssetName(current.nodes, title);
        const duplicate = { ...node, id, ...adjacentPosition(current.nodes, node, editor.store.getState().view?.measure), data };
        const inputs = current.edges.filter(edge => edge.target === node.id)
          .map(edge => ({ ...edge, id: crypto.randomUUID(), target: id }));
        const edges = [...current.edges, ...inputs];
        return { ...current, nodes: [...current.nodes, duplicate], edges };
      }, true);
      editor.reveal(id);
    } catch (error) {
      const prefix = copiedText ? "正文已复制，请核对副本设置，不要重复复制。" : "";
      editor.store.getState().view?.reportError?.(prefix + errorText(error));
    } finally {
      setBusy(false);
    }
  }

  return <>
    <div className="nodrag ml-auto flex opacity-0 group-hover:opacity-100 focus-within:opacity-100">
      <Button variant="ghost" size="sm" isIconOnly aria-label={"重命名 " + title}
        onPress={() => { report(""); change(title); }}><Pencil size={14} /></Button>
      <Button variant="ghost" size="sm" isIconOnly aria-label={"复制 " + title} isDisabled={busy}
        onPress={() => void copy()}><Copy size={14} /></Button>
      <Button variant="ghost" size="sm" isIconOnly aria-label={"删除 " + title} isDisabled={busy}
        onPress={() => editor.edit(current => removeAsset(current, node.id), true)}><Trash2 size={14} /></Button>
    </div>
    {name !== undefined && <Modal.Backdrop isOpen variant="opaque" onOpenChange={open => {
      if (!open) { change(undefined); report(""); }
    }}>
      <Modal.Container placement="center">
        <Modal.Dialog aria-label="重命名资产">
          <Modal.Heading>重命名资产</Modal.Heading>
          <form className="nodrag mt-4 grid gap-4" onSubmit={event => { event.preventDefault(); rename(); }}>
            <TextField autoFocus value={name} onChange={value => { change(value); report(""); }}>
              <Label>资产名称</Label><Input />
            </TextField>
            {message && <p role="alert" className="text-sm text-danger">{message}</p>}
            <Modal.Footer>
              <Button variant="ghost" type="button" onPress={() => { report(""); change(undefined); }}>取消</Button>
              <Button type="submit">确定</Button>
            </Modal.Footer>
          </form>
        </Modal.Dialog>
      </Modal.Container>
    </Modal.Backdrop>}
  </>;
}

export function UndoAction() {
  const { undo, redo } = useEditor();
  const until = useCanvas(state => state.undoUntil);
  const redoUntil = useCanvas(state => state.redoUntil);
  const [now, tick] = useState(Date.now);
  useEffect(() => {
    if (!until && !redoUntil) return;
    function onKey(e: KeyboardEvent) {
      if (e.defaultPrevented || !(e.ctrlKey || e.metaKey)
        || document.querySelector('[role="dialog"], [role="menu"], [role="listbox"]')
        || e.target instanceof Element && e.target.closest("input,textarea,[contenteditable],#agentPanel,#canvasManager")) return;
      const lower = e.key.toLowerCase();
      if (!e.shiftKey && lower === "z" && until) {
        e.preventDefault();
        void undo();
      } else if (((e.shiftKey && lower === "z") || (!e.shiftKey && lower === "y")) && redoUntil) {
        e.preventDefault();
        void redo();
      }
    }
    const nextExpiry = [until, redoUntil].filter((v): v is number => typeof v === "number").sort((a, b) => a - b)[0];
    const timer = nextExpiry ? setTimeout(() => tick(Date.now()), Math.max(1, nextExpiry - Date.now())) : undefined;
    document.addEventListener("keydown", onKey);
    return () => { if (timer) clearTimeout(timer); document.removeEventListener("keydown", onKey); };
  }, [undo, redo, until, redoUntil]);
  const showUndo = !!until && now < until;
  const showRedo = !!redoUntil && now < redoUntil;
  if (!showUndo && !showRedo) return null;
  return <>
    {showUndo && <Button variant="ghost" isIconOnly aria-label="撤销" onPress={() => void undo()}><Undo2 size={16} /></Button>}
    {showRedo && <Button variant="ghost" isIconOnly aria-label="重做" onPress={() => void redo()}><Redo2 size={16} /></Button>}
  </>;
}
