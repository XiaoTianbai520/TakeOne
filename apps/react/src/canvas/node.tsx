import { SubjectBody } from "./subjectDialog";
import { completeSubject } from "./subject";
import { AssetActions } from "./assetActions";
import { MediaPreview } from "./mediaPreview";
import { Generation } from "./generation";
import { Handle, Position, type Node, type NodeProps } from "@xyflow/react";
import { AudioLines, Box, Image, NotebookPen, Type, Video } from "lucide-react";
import { Button } from "@heroui/react";
import { useQuery } from "@tanstack/react-query";
import { previewKey } from "../markdown/draft";
import { nodeLabels as baseLabels } from "../../../web/src/nodes/catalog";
import { isNodeOutput } from "../../../web/src/nodes/nodeCore/values";
import { useEditor } from "./editor";
import type { CanvasNode } from "./files";

export const nodeLabels = { ...baseLabels, subjectNode: "主体" };
type NodeType = keyof typeof nodeLabels;
export const kinds = {
  subjectNode: { icon: Box, output: "subject", inputs: ["image", "audio", "video"] },
  textNode: { icon: Type, output: "text", inputs: ["text", "image", "video"] },
  imageGenerationNode: { icon: Image, output: "image", inputs: ["text", "image", "subject"] },
  videoGenerationNode: { icon: Video, output: "video", inputs: ["text", "image", "video", "audio", "subject"] },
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
  const preview = useQuery({
    queryKey: previewKey(files, path),
    queryFn: ({signal}) => files.readText(path, 4096, signal),
  });
  if (preview.isError) return <>正文读取失败</>;
  return <>{preview.isPending ? "加载中…" : preview.data || "暂无正文"}</>;
}

export function Preview({ node }: { node: CanvasNode }) {
  const output = kind(node)?.output;
  const data = node.data;
  if (output === "text" && typeof data?.textPath === "string") return <TextPreview path={data.textPath} />;
  const outputs = data?.outputs;
  const result = output && outputs && typeof outputs === "object" && Reflect.get(outputs, output);
  if (output && isNodeOutput(result)) {
    if (typeof result.value === "string") return <>{result.value}</>;
    if (typeof result.value === "object") return <MediaPreview nodeId={node.id} key={result.value.url} file={result.value} name={label(node)} output={output} />;
  }
  if (typeof data?.prompt === "string" && data.prompt) return <>{data.prompt}</>;
  const Icon = kind(node)?.icon ?? Box;
  return <Icon className="m-auto" size={28} strokeWidth={1.25} />;
}

export type FlowNode = Node<{ node: CanvasNode }>;

export function NodeCard({ data: { node }, selected }: NodeProps<FlowNode>) {
  const { openScript } = useEditor();
  const definition = kind(node);
  const Icon = definition?.icon ?? Box;
  const group = node.type === "canvasGroup";
  return <article className={group ? "size-full rounded-2xl bg-foreground/5" : "w-72 rounded-2xl bg-surface shadow-lg"}
    style={{ border: selected ? "1px solid var(--foreground)" : "1px solid var(--border)" }}>
    <header className="group flex items-center gap-2 px-4 py-2 text-sm font-medium">
      <Icon className="shrink-0" size={16} />
      <h3 className="truncate" title={label(node)}>{label(node)}</h3>
      {!group && <AssetActions node={node} />}
      {node.type === "textNode" && <span className="nodrag nopan" title="编辑剧本">
        <Button size="sm" variant="ghost" isIconOnly aria-label="编辑剧本" onPress={() => openScript(node.id)}>
          <NotebookPen size={16} />
        </Button>
      </span>}
    </header>
    {!group && <>
      {node.type === "subjectNode" ? <SubjectBody node={node} /> : <div className="mx-2 mb-2 flex min-h-32 items-center overflow-hidden rounded-xl bg-background px-3 py-2 text-sm leading-6 whitespace-pre-wrap text-muted">
        <div className="line-clamp-6 w-full break-all"><Preview node={node} /></div>
      </div>}
      {node.type === "imageGenerationNode" && <Generation node={node} type="image" />}
      {node.type === "videoGenerationNode" && <Generation node={node} type="video" />}
      {node.type === "audioGenerationNode" && <Generation node={node} type="audio" />}
      {!!definition?.inputs.length && <Handle type="target" aria-label={label(node) + "输入"} id="in" position={Position.Left} />}
      {(node.type !== "subjectNode" || completeSubject(node)) && <Handle type="source" aria-label={label(node) + "输出"} id={definition?.output} position={Position.Right} />}
    </>}
  </article>;
}
