import { useEffect, useState } from "react";
import type { NodeMediaValue } from "../../../web/src/nodes/nodeCore/values";
import { useEditor } from "./editor";

export function MediaPreview({ file, name, output }: { file: NodeMediaValue; name: string; output: string }) {
  const { files } = useEditor();
  const [src, setSrc] = useState<string>();
  useEffect(() => {
    let active = true;
    const media = files.acquireUrl(file.url, file.mimeType);
    media.url.then(url => { if (active) setSrc(url); }, () => { if (active) setSrc(""); });
    return () => { active = false; media.release(); };
  }, [files, file.url, file.mimeType]);
  if (!src) return <>{src === "" ? "媒体读取失败" : "加载中…"}</>;
  if (output === "video") return <video className="nodrag w-full" aria-label={name} src={src} controls />;
  if (output === "audio") return <audio className="nodrag w-full" aria-label={name} src={src} controls />;
  return <img className="max-h-80 w-full object-contain" alt={name} src={src} draggable={false} />;
}
