import { Handle, Position, type Node, type NodeProps } from "@xyflow/react";
import { AudioLines, Box, Image, Type, Video } from "lucide-react";
import { useEffect, useState } from "react";
import { nodeLabels, type NodeType } from "../../../web/src/nodes/catalog";
import { isNodeOutput, type NodeMediaValue } from "../../../web/src/nodes/nodeCore/values";
import { useEditor } from "./editor";
import type { CanvasNode } from "./files";

export const kinds = {
  textNode: { icon: Type, output: "text", inputs: ["text", "image", "video"] },
  imageGenerationNode: { icon: Image, output: "image", inputs: ["text", "image"] },
  videoGenerationNode: { icon: Video, output: "video", inputs: ["text", "image", "video", "audio"] },
  audioGenerationNode: { icon: AudioLines, output: "audio", inputs: ["text", "image", "audio"] },
  imageNode: { icon: Image, output: "image", inputs: ["image"] },
  videoNode: { icon: Video, output: "video", inputs: [] },
  audioNode: { icon: AudioLines, output: "audio", inputs: [] },
};

export function kind(node: CanvasNode) {
  const type = node.type as NodeType;
  return Object.hasOwn(kinds, type) ? kinds[type] : undefined;
}

export function label(node: CanvasNode) {
  const name = node.data?.label;
  if (typeof name === "string" && name) return name;
  return kind(node) ? nodeLabels[node.type as NodeType] : node.type === "canvasGroup" ? "编组" : node.id;
}

function TextPreview({ path }: { path: string }) {
  const { files } = useEditor();
  const [preview, setPreview] = useState("加载中…");
  useEffect(() => {
    const controller = new AbortController();
    files.readText(path, 4096, controller.signal).then(
      text => { if (!controller.signal.aborted) setPreview(text || "暂无正文"); },
      () => { if (!controller.signal.aborted) setPreview("正文读取失败"); },
    );
    return () => controller.abort();
  }, [files, path]);
  return <>{preview}</>;
}

function MediaPreview({ file, name, output }: { file: NodeMediaValue; name: string; output: string }) {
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

export function Preview({ node }: { node: CanvasNode }) {
  const output = kind(node)?.output;
  const data = node.data;
  if (output === "text" && typeof data?.textPath === "string") return <TextPreview path={data.textPath} />;
  const outputs = data?.outputs;
  const result = output && outputs && typeof outputs === "object" && Reflect.get(outputs, output);
  if (output && isNodeOutput(result)) {
    if (typeof result.value === "string") return <>{result.value}</>;
    if (typeof result.value === "object") return <MediaPreview key={result.value.url} file={result.value} name={label(node)} output={output} />;
  }
  if (typeof data?.prompt === "string" && data.prompt) return <>{data.prompt}</>;
  const Icon = kind(node)?.icon ?? Box;
  return <Icon className="m-auto" size={28} strokeWidth={1.25} />;
}

export type FlowNode = Node<{ node: CanvasNode }>;

export function NodeCard({ data: { node }, selected }: NodeProps<FlowNode>) {
  const definition = kind(node);
  const Icon = definition?.icon ?? Box;
  const group = node.type === "canvasGroup";
  return <article className={group ? "size-full rounded-2xl bg-foreground/5" : "w-72 rounded-2xl bg-surface shadow-lg"}
    style={{ border: selected ? "1px solid var(--foreground)" : "1px solid var(--border)" }}>
    <h3 className="flex items-center gap-2 px-4 py-3 text-sm font-medium"><Icon size={16} /><span className="truncate">{label(node)}</span></h3>
    {!group && <>
      <div className="mx-2 mb-2 flex min-h-32 items-center overflow-hidden rounded-xl bg-background px-3 py-2 text-sm leading-6 whitespace-pre-wrap text-muted">
        <div className="line-clamp-6 w-full break-all"><Preview node={node} /></div>
      </div>
      {!!definition?.inputs.length && <Handle type="target" aria-label={label(node) + "输入"} id="in" position={Position.Left} />}
      <Handle type="source" aria-label={label(node) + "输出"} id={definition?.output} position={Position.Right} />
    </>}
  </article>;
}
