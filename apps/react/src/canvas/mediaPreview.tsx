import { useEffect, useState } from "react";
import type { NodeMediaValue } from "../../../web/src/nodes/nodeCore/values";
import { frameLabels, type FrameHandler } from "../media/frame";
import { MediaPlayer } from "../media/player";
import { nextAssetName } from "./assetActions";
import { useEditor, type CanvasEditor } from "./editor";

type PreviewProps = {
  file: NodeMediaValue; name: string; output: string; thumbnail?: boolean; nodeId?: string; onFrame?: FrameHandler;
};

export function MediaPreview({ file, name, output, thumbnail, nodeId, onFrame }: PreviewProps) {
  const editor = useEditor();
  const { files } = editor;
  const [src, setSrc] = useState<string>();
  useEffect(() => {
    let active = true;
    setSrc(undefined);
    const media = files.acquireUrl(file.url, file.mimeType);
    media.url.then(url => { if (active) setSrc(url); }, () => { if (active) setSrc(""); });
    return () => { active = false; media.release(); };
  }, [files, file.url, file.mimeType]);
  if (!src) return <>{src === "" ? "媒体读取失败" : "加载中…"}</>;
  if (thumbnail && output === "video") return <video aria-label={name} className="size-full object-contain" src={src} muted />;
  if (thumbnail && output === "audio") return <span>{name}</span>;
  return <MediaPlayer src={src} name={name} output={output}
    onFrame={onFrame ?? (nodeId ? createFrameNode(editor, nodeId, name) : undefined)} />;
}

function createFrameNode(editor: CanvasEditor, nodeId: string, name: string): FrameHandler {
  return async (image, position, signal) => {
    const id = crypto.randomUUID();
    const path = "assets/" + id + "/frame.png";
    await editor.files.write(path, image, true);
    let added = false;
    try {
      signal.throwIfAborted();
      editor.edit(current => {
        const source = current.nodes.find(item => item.id === nodeId);
        if (!source) throw new Error("原视频节点已移除");
        const x = source.position.x + 336;
        let y = source.position.y;
        while (current.nodes.some(item => item.parentNode === source.parentNode &&
          Math.abs(item.position.x - x) < 320 && Math.abs(item.position.y - y) < 300)) y += 320;
        const label = nextAssetName(current.nodes, name + " · " + frameLabels[position]);
        const outputs = { image: { dataType: "IMAGE", value: { url: path, mimeType: "image/png" } } };
        const node = { id, type: "imageNode", parentNode: source.parentNode, position: { x, y }, data: { label, outputs } };
        return { ...current, nodes: [...current.nodes, node] };
      }, true);
      added = true;
    } finally {
      if (!added) await editor.files.remove(path);
    }
  };
}
