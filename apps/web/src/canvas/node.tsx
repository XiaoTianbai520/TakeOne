import { SubjectBody } from "./subjectDialog";
import { completeSubject } from "./subject";
import { AssetActions } from "./assetActions";
import { MediaPreview } from "./mediaPreview";
import { Generation } from "./generation";
import { VideoEditorCard } from "./videoEditorCard";
import { InlinePromptComposer } from "./inlinePromptComposer";
import { isComposedVideo, waitingInputs } from "./connections";
import { Handle, Position, type Node, type NodeProps } from "@xyflow/react";
import { AudioLines, Box, UserRound, Clock, Film, Image, NotebookPen, Sparkles, Type, Video } from "lucide-react";
import { Button } from "@heroui/react";
import { useQuery } from "@tanstack/react-query";
import { PromptToolbar } from "./promptToolbar";
import { previewKey } from "../markdown/draft";
import { stripMarkdownPreview } from "../markdown/outline";
import { nodeLabels as baseLabels } from "@/nodes/catalog";
import { isNodeOutput } from "@/nodes/nodeCore/values";
import { useCanvas, useEditor } from "./editor";
import type { CanvasNode } from "./files";

export const nodeLabels = { ...baseLabels, subjectNode: "主体" };
type NodeType = keyof typeof nodeLabels;
export const kinds = {
  subjectNode: { icon: UserRound, output: "subject", inputs: ["image", "audio", "video"] },
  textNode: { icon: Type, output: "text", inputs: ["text", "image", "video"] },
  imageGenerationNode: { icon: Image, output: "image", inputs: ["text", "image", "subject"] },
  videoGenerationNode: { icon: Video, output: "video", inputs: ["text", "image", "video", "audio", "subject"] },
  audioGenerationNode: { icon: AudioLines, output: "audio", inputs: ["text", "image", "audio"] },
  imageNode: { icon: Image, output: "image", inputs: ["image"] },
  videoNode: { icon: Video, output: "video", inputs: [] },
  audioNode: { icon: AudioLines, output: "audio", inputs: [] },
  videoEditorNode: { icon: Film, output: undefined, inputs: ["video", "audio"] },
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
    queryFn: ({ signal }) => files.readText(path, 4096, signal),
  });
  if (preview.isError) return <>正文读取失败</>;
  if (preview.isPending) return <>加载中…</>;
  const cleaned = stripMarkdownPreview(preview.data ?? "");
  return <>{cleaned || "暂无正文"}</>;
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
  if (typeof data?.prompt === "string" && data.prompt) return <span className="line-clamp-6">{data.prompt}</span>;
  const Icon = kind(node)?.icon ?? Box;
  return <Icon className="m-auto" size={28} strokeWidth={1.25} />;
}

export type FlowNode = Node<{ node: CanvasNode }>;

export function NodeCard({ data: { node }, selected }: NodeProps<FlowNode>) {
  const { openScript } = useEditor();
  const document = useCanvas(state => state.document);
  const single = useCanvas(state => state.selected?.size === 1 && state.selected.has(node.id));
  const definition = kind(node);
  const Icon = definition?.icon ?? Box;
  const group = node.type === "canvasGroup";
  const isEditorNode = node.type === "videoEditorNode";
  const original = node.type === "videoNode" ? "video" : node.type === "imageNode" ? "image" : node.type === "audioNode" ? "audio" : undefined;
  const composed = isComposedVideo(node);
  const waiting = !group && (node.type?.endsWith("GenerationNode") || isEditorNode)
    ? waitingInputs(document, node.id)
    : { waiting: false, missing: [], reason: "" };
  const showWaiting = waiting.waiting && !node.data?.generation;
  const appearance = isEditorNode ? "editor" : definition?.output ?? "other";

  return <article className={group ? "size-full rounded-2xl bg-foreground/5" : "ws-node kind-" + appearance}
    data-selected={selected || undefined}
    style={{
      border: selected ? "1px solid var(--foreground)" : "1px solid var(--border)",
      borderStyle: showWaiting && !selected ? "dashed" : "solid",
    }}>
    <header className="group flex items-center gap-2 px-4 py-2 text-sm font-medium">
      <Icon className="shrink-0" size={16} />
      <h3 className="truncate" title={label(node)}>{label(node)}</h3>
      {node.type === "textNode" && typeof node.data?.originalName === "string" && (
        <span className="shrink-0 rounded-md bg-default px-1.5 py-0.5 text-[11px] font-normal text-muted">导入 .md</span>
      )}
      {composed && <span className="inline-flex shrink-0 items-center gap-0.5 rounded bg-default px-1.5 py-0.5 text-[11px] font-medium text-foreground">
        <Sparkles size={11} />合成
      </span>}
      {showWaiting && !isEditorNode && <span className="inline-flex shrink-0 items-center gap-0.5 rounded border border-dashed border-border bg-background px-1.5 py-0.5 text-[11px] text-muted">
        <Clock size={11} />等待输入
      </span>}
      {!group && <AssetActions node={node} />}
      {node.type === "textNode" && <span className="nodrag nopan" title="编辑正文">
        <Button size="sm" variant="ghost" isIconOnly aria-label="编辑正文" onPress={() => openScript(node.id)}>
          <NotebookPen size={16} />
        </Button>
      </span>}
    </header>
    {!group && <>
      {node.type === "subjectNode" ? <SubjectBody node={node} />
        : isEditorNode ? <VideoEditorCard node={node} />
        : <div
          onDoubleClick={node.type === "textNode" ? () => openScript(node.id) : undefined}
          className="ws-body">
          <div className="w-full break-all"><Preview node={node} /></div>
        </div>}
      {node.type === "imageGenerationNode" && <Generation inline={single} node={node} type="image" />}
      {node.type === "videoGenerationNode" && <Generation inline={single} node={node} type="video" />}
      {node.type === "audioGenerationNode" && <Generation inline={single} node={node} type="audio" />}
      {single && original && <PromptToolbar>
        <InlinePromptComposer node={node} type={original} />
      </PromptToolbar>}
      {!!definition?.inputs.length && <Handle type="target" aria-label={label(node) + "输入"} id="in" position={Position.Left} />}
      {!!definition?.output && (node.type !== "subjectNode" || completeSubject(node)) && <Handle type="source" aria-label={label(node) + "输出"} id={definition.output} position={Position.Right} />}
    </>}
  </article>;
}
