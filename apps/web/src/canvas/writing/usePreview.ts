import { hashKey, useQuery } from "@tanstack/react-query";
import { useEffect, useLayoutEffect, useReducer, useRef } from "react";
import axios from "axios";
import type { useTextModels } from "@/assistant/modelPicker";
import { errorText, request, useUser } from "@/session";
import type { WritingInput } from "@/settings/providers";
import { isTextVersionConflict } from "@/lib/canvasText";
import { getNodeOutputMedia, hasNodeOutput } from "../connections";
import { useCanvas, useEditor } from "../editor";
import type { CanvasNode } from "../files";
import { kind, label, nodeLabels } from "../nodeTypes";
import type { useWriting } from "./useWriting";

export type Preview = {
  prompt: string;
  text: string;
  media: { sourceId: string; kind: "image" | "video"; label: string; number: number }[];
};

export type WritingInputState = Pick<ReturnType<typeof useWriting>,
  "source" | "text" | "reading" | "readError" | "reload" | "remember" | "waitForText" | "rejected" | "clear" | "submit">;

function nameOf(node: CanvasNode) {
  return nodeLabels[node.type as keyof typeof nodeLabels];
}

function writingProblem(sources: CanvasNode[], inputs?: WritingInput[]) {
  const audio = sources.find(source => source.type === "audioNode");
  if (audio) return "写作不支持音频，请移除「" + label(audio) + "」。";
  const missing = sources.find(source => !hasNodeOutput(source));
  if (missing) return "等待输入，请先为「" + label(missing) + "」添加" + nameOf(missing) + "。";
  const unsupported = sources.filter(source => {
    const output = kind(source)?.output;
    if (output === "text") return false;
    return (output !== "image" && output !== "video") || !inputs?.includes(output);
  });
  if (!unsupported.length) return "";
  const names = unsupported.map(source => nameOf(source) + "「" + label(source) + "」").join("、");
  if (!inputs) return "没有可用模型处理" + names + "。请切换模型，或在「设置 → 文本模型」中补全 API 地址和密钥。";
  return "当前模型不支持" + names + "。请切换模型，或移除这些参考。可在「设置 → 文本模型」中确认写作参考。";
}

export function useWritingPreview(writing: WritingInputState | undefined, sources: CanvasNode[], prompt: string,
  hasModelId: boolean, model?: ReturnType<typeof useTextModels>[number]) {
  const editor = useEditor();
  const { id } = useUser();
  const revision = useCanvas(state => state.status === "saved" ? editor.revision() : undefined);
  const missingModel = !model && (hasModelId || sources.length > 0 || !!prompt.trim());
  const local = writing ? writingProblem(sources, model?.writingInputs) || (missingModel
    ? "请先选择可用模型，或在「设置 → 文本模型」中补全 API 地址和密钥。" : "") : "";
  const source = writing?.source;
  const remote = !!writing && sources.length > 0;
  // 同一批参考的拒绝不能被改名、无关编辑、切换选段或画布版本刷新清掉。
  const key = remote ? hashKey([model?.providerId, model?.modelId, model?.writingInputs,
    sources.map(item => {
      const media = getNodeOutputMedia(item);
      return [item.id, item.data?.textPath, media?.resultId, media?.version];
    }).sort()]) : undefined;
  const rejection = writing?.rejected?.key === key ? writing?.rejected : undefined;
  const data = remote && !local && source && model && revision && editor.fileId && prompt.trim() ? {
    source: { ...source, canvas: editor.identity() }, prompt, providerId:model.providerId, modelId:model.modelId,
  } : undefined;
  // 同一画布版本下协作者也能单独更新上游正文。展开或手动核对使用新查询，旧结果不再可见。
  const [attempt, recheck] = useReducer(n => n + 1, 0);
  const retrying = useRef<symbol>(undefined);
  const inputKey = hashKey([id, data, key, attempt]);
  useLayoutEffect(() => () => { retrying.current = undefined; }, [inputKey, editor]);
  const check = useQuery({
    queryKey: ["writingPreview", id, data, key, attempt],
    queryFn: ({ signal }) => request<Preview>({ url:"/api/workspaces/text/preview", method:"POST", data, signal }),
    enabled: !!data && !rejection,
    retry: false,
    gcTime: 0,
    refetchOnWindowFocus: false,
    refetchOnMount: "always",
  });
  const failed = data && check.isError && !check.isFetching;
  const remember = writing?.remember;
  const waitForText = writing?.waitForText;
  const failure = failed && axios.isAxiosError(check.error) ? check.error.response?.data?.data : undefined;
  const verified = !!data && !rejection && check.isSuccess && !check.isFetching;
  useEffect(() => {
    if (failed) remember?.();
    if (failure?.code === "WAITING_FOR_INPUT") waitForText?.(failure.sourceId);
    else if (verified) waitForText?.();
  }, [failed, failure, remember, verified, waitForText]);
  const problem = writing?.readError || local || (failed ? errorText(check.error) : rejection?.message ?? "");
  const pending = !!data && check.isFetching;
  const hint = writing?.reading ? "正在读取正文…" : problem || !source ? "解决以上问题后可预览"
    : remote && !revision ? "画布保存后可预览" : "暂无可预览内容";
  let preview: Preview | undefined;
  if (writing && source && !problem && prompt.trim()) {
    if (!remote) {
      const { range } = source;
      preview = { prompt, media:[], text:range ? writing.text.slice(range.start, range.end) : writing.text };
    } else if (data && check.fetchStatus === "idle") {
      preview = check.data;
    }
  }
  let retry: (() => void) | undefined;
  if (writing?.readError && !writing.reading) retry = writing.reload;
  else if (data && !pending && (failed || rejection)) {
    retry = failed && isTextVersionConflict(check.error) ? writing?.reload : async () => {
      const token = Symbol();
      retrying.current = token;
      const result = await check.refetch();
      if (retrying.current !== token) return;
      if (rejection && (result.isSuccess || isTextVersionConflict(result.error))) writing?.clear(rejection);
    };
  }
  const submit = preview && writing?.submit ? () => writing.submit?.(key, remote ? revision : undefined) : undefined;
  const refresh = data && sources.some(item => item.type === "textNode") ? retry ?? recheck : undefined;
  return { problem, pending, preview, retry, submit, hint, refresh };
}
