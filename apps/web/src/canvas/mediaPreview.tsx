import { useEffect, useState } from "react";
import type { NodeMediaValue } from "@/nodes/nodeCore/values";
import { MediaPlayer } from "../media/player";
import { useEditor } from "./editor";

type PreviewProps = {
  file: NodeMediaValue; name: string; output: string; thumbnail?: boolean;
};

export function MediaPreview({ file, name, output, thumbnail }: PreviewProps) {
  const { files } = useEditor();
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
  return <MediaPlayer src={src} name={name} output={output} />;
}
