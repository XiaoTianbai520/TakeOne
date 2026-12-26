import { useQuery } from "@tanstack/react-query";
import type { NodeMediaValue } from "../../../web/src/nodes/nodeCore/values";
import type { MediaModel, MediaMode } from "../mediaModels";
import { errorText, request, useUser } from "../session";
import { useCanvas, useEditor } from "./editor";
import type { CanvasNode } from "./files";
import { promptOf } from "./mentions";

type Image = { sourceId: string; name: string; file: NodeMediaValue; role: string };
type Preview = {
  fields: { prompt: string; mode: MediaMode; images?: {path: string}[]; revision?: string };
  images: Image[];
  text: string;
  problem: string;
};

// 只解析已保存的版本。保存中不复用上个版本的结果，切换文档或模型自动取消旧查询。
export function useReferenceInput(node: CanvasNode, model: MediaModel | undefined, parameters: object): Preview {
  const { id } = useUser();
  const editor = useEditor();
  const revision = useCanvas(state => state.status === "saved" ? editor.revision() : null);
  const incoming = useCanvas(state => state.document.edges.some(edge => edge.target === node.id));
  const { prompt, mentions } = promptOf(node);
  const enabled = model?.type === "image" && model.protocol !== "comfyui" && !!prompt.trim();
  const data = { projectId: editor.files.projectId, mediaType: model?.type,
    providerId: model?.providerId, modelId: model?.modelId, ...parameters,
    canvasInput: { path: editor.path, revision, nodeId: node.id } };
  const preview = useQuery({
    queryKey: ["canvasInput", id, data],
    queryFn: ({signal}) => request<Preview>({url:"/api/ai/media/preview", method:"POST", data, signal}),
    enabled: enabled && !!revision,
    gcTime: 0,
  });
  if (enabled && revision && preview.data) return preview.data;
  const problem = enabled ? preview.error ? errorText(preview.error) : "正在核对模型输入…"
    : incoming || mentions.length ? "当前模型尚未适配该参考" : "";
  return { fields: {prompt, mode:"text"}, images: [], text: prompt, problem };
}
