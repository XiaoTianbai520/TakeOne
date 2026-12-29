import { Button, Modal } from "@heroui/react";
import { useEffect, useRef, useState } from "react";
import type { NodeMediaValue } from "@/nodes/nodeCore/values";
import { frameLabels, type FrameHandler } from "../media/frame";
import { MediaPlayer } from "../media/player";
import { adjacentPosition } from "./attachMedia";
import { nextAssetName } from "./assetActions";
import { useEditor, type CanvasEditor } from "./editor";

type PreviewProps = {
  file: NodeMediaValue; name: string; output: string; thumbnail?: boolean; nodeId?: string; onFrame?: FrameHandler;
};

export function MediaPreview({ file, name, output, thumbnail, nodeId, onFrame }: PreviewProps) {
  const pressStart = useRef<DOMRect | undefined>(undefined);
  const [expanded, setExpanded] = useState(false);
  const editor = useEditor();
  const { files } = editor;
  const [src, setSrc] = useState<string>();
  useEffect(() => {
    if (file.url.startsWith("/api/")) {
      setSrc(file.url);
      return;
    }
    let active = true;
    setSrc(undefined);
    const media = files.acquireUrl(file.url, file.mimeType);
    media.url.then(url => { if (active) setSrc(url); }, () => { if (active) setSrc(""); });
    return () => { active = false; media.release(); };
  }, [files, file.url, file.mimeType]);
  if (!src) return <>{src === "" ? "媒体读取失败" : "加载中…"}</>;
  if (thumbnail && output === "video") return <video aria-label={name} className="size-full object-contain" src={src} muted />;
  if (thumbnail && output === "audio") return <span>{name}</span>;
  if (nodeId && output === "image" && !thumbnail) return <>
    <Button variant="ghost" type="button" className="block h-auto min-w-0 whitespace-normal p-0 w-full cursor-grab" aria-label={"查看大图 " + name}
      onPressStart={event => { pressStart.current = event.target.getBoundingClientRect(); }}
      onPress={event => {
        // 拖动后按钮仍在指针下，HeroUI 可能补发 press。
        const from = pressStart.current;
        const to = event.target.getBoundingClientRect();
        if (event.pointerType === "keyboard" || !from || Math.hypot(to.x - from.x, to.y - from.y) < 1) setExpanded(true);
      }}>
      <MediaPlayer src={src} name={name} output={output} />
    </Button>
    {expanded && <Modal.Backdrop isOpen variant="opaque" onOpenChange={setExpanded}>
      <Modal.Container placement="center">
        <Modal.Dialog aria-label="查看大图" className="grid h-[90vh] w-[90vw] max-w-none grid-rows-[auto_minmax(0,1fr)] gap-3">
          <Modal.CloseTrigger aria-label="关闭大图" />
          <Modal.Heading className="truncate pr-12">{name}</Modal.Heading>
          <MediaPlayer src={src} name={name} output={output} expanded />
        </Modal.Dialog>
      </Modal.Container>
    </Modal.Backdrop>}
  </>;
  return <MediaPlayer src={src} name={name} output={output}
    onFrame={onFrame ?? (nodeId ? createFrameNode(editor, nodeId, name) : undefined)} />;
}

function createFrameNode(editor: CanvasEditor, nodeId: string, name: string): FrameHandler {
  return async (image, position, signal) => {
    const id = crypto.randomUUID();
    const path = "assets/" + id + "/frame.png";
    const created = await editor.files.createBinary(path, image);
    let added = false;
    try {
      signal.throwIfAborted();
      editor.edit(current => {
        const source = current.nodes.find(item => item.id === nodeId);
        if (!source) throw new Error("原视频节点已移除");
        const label = nextAssetName(current.nodes, name + " · " + frameLabels[position]);
        const outputs = { image: { dataType: "IMAGE", value: { url: path, mimeType: "image/png" } } };
        const node = { id, type: "imageNode", ...adjacentPosition(current.nodes, source), data: { label, outputs } };
        return { ...current, nodes: [...current.nodes, node] };
      }, true);
      added = true;
    } finally {
      if (!added) await editor.files.remove(path, false, created);
    }
  };
}
