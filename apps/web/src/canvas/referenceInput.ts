import { useQuery } from "@tanstack/react-query";
import type { NodeMediaValue } from "@/nodes/nodeCore/values";
import type { MediaModel, MediaMode } from "../mediaModels";
import { errorText, request, useUser } from "../session";
import { waitingInputs } from "./connections";
import { useCanvas, useEditor } from "./editor";
import type { CanvasNode } from "./files";
import { fileInputs, promptOf } from "./mentions";

type Reference = { sourceId: string; name: string; file: NodeMediaValue; role: string };
type Preview = {
  fields: {
    prompt: string;
    mode: MediaMode;
    images?: {path: string}[];
    videos?: {path: string}[];
    audios?: {path: string; role?: string}[];
    revision?: string;
  };
  images: Reference[];
  videos: Reference[];
  audios: Reference[];
  frames: {sourceId: string; sha256: string; jpeg: string}[];
  text: string;
  problem: string;
};

// 只解析已保存的版本。保存中不复用上个版本的结果，切换文档或模型自动取消旧查询。
export function useReferenceInput(node: CanvasNode, model: MediaModel | undefined, parameters: object): Preview {
  const { id } = useUser();
  const editor = useEditor();
  const document = useCanvas(state => state.document);
  const revision = useCanvas(state => state.status === "saved" ? editor.revision() : null);
  const { prompt, mentions } = promptOf(node);
  const files = fileInputs(node);
  const waiting = waitingInputs(document, node.id);
  const incoming = document.edges.some(edge =>
    edge.target === node.id && !files.some(item => item.sourceId === edge.source) && !mentions.some(item => item.sourceId === edge.source));
  const enabled = !!model && !!prompt.trim();
  const data = { projectId: editor.files.projectId, mediaType: model?.type,
    providerId: model?.providerId, modelId: model?.modelId, ...parameters,
    canvasInput: { path: editor.path, fileId: editor.fileId, revision, nodeId: node.id } };
  const preview = useQuery({
    queryKey: ["canvasInput", id, data, model?.workflowVersionId],
    queryFn: ({signal}) => request<Preview>({url:"/api/ai/media/preview", method:"POST", data, signal}),
    enabled: enabled && !!revision && !!editor.fileId && !incoming && !waiting.waiting,
    gcTime: 0,
  });
  if (waiting.waiting) return { fields: { prompt, mode: "text" }, images: [], videos: [], audios: [], frames: [], text: prompt, problem: waiting.reason };
  if (incoming) return {fields:{prompt, mode:"text"}, images:[], videos:[], audios:[], frames:[], text:prompt,
    problem:"请核对未绑定连线，添加提及或断开连线"};
  if (enabled && revision && editor.fileId && preview.data) {
    if (model?.protocol === "comfyui" && preview.data.fields.revision !== model.workflowVersionId) {
      return { ...preview.data, problem: "工作流已更新，请重新打开编辑器核对版本和参数" };
    }
    return preview.data;
  }
  const problem = enabled ? preview.error ? errorText(preview.error) : "正在核对模型输入…"
    : incoming || mentions.length ? "当前模型尚未适配该参考" : "";
  return { fields: {prompt, mode:"text"}, images: [], videos: [], audios: [], frames: [], text: prompt, problem };
}
