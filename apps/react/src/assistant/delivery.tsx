import { Button } from "@heroui/react";
import { useQuery } from "@tanstack/react-query";
import { Film, FileText, NotebookPen } from "lucide-react";
import { z } from "zod";
import type { AgentToolCall } from "../../../web/src/lib/agentTypes";
import { errorText, request } from "../session";
import { useProjectOpener } from "../files/open";

const field = z.string().min(1);
const file = z.object({ type: z.literal("file"), projectId: z.number(), path: field, fileId: field, revision: field });
const script = z.object({
  type: z.literal("script"), projectId: z.number(), canvasPath: field, canvasFileId: field,
  nodeId: field, label: field, fileId: field, revision: field, path: field,
});

function delivery(tool: AgentToolCall) {
  if (!tool.result || !["nodeTools", "write", "edit", "downloadImage", "composeVideo", "getComposition"].includes(tool.name)) return;
  try {
    // AgentScope 把 Java 工具返回的 JSON 字符串编码为文本块。
    const result = JSON.parse(z.string().parse(JSON.parse(tool.result)));
    if (tool.name === "composeVideo" || tool.name === "getComposition") {
      if (result.success === false && typeof result.message === "string") return { type: "failure" as const, message: result.message };
      const job = z.object({ success: z.literal(true), jobId: z.string().uuid(), projectId: z.number() }).parse(result);
      if (tool.name === "getComposition" && job.jobId !== tool.args?.jobId) return;
      return { type: "composition" as const, ...job };
    }
    if (tool.name !== "nodeTools") {
      const item = file.parse(result.delivery);
      if (tool.name === "downloadImage" || item.path === tool.args?.path) return item;
      return;
    }
    if (tool.args?.name !== "node:setText") return;
    const item = script.parse(result.delivery);
    if (item.nodeId === tool.args.nodeId && item.path === "assets/" + item.nodeId + "/content.md") return item;
  } catch {
    // 工具日志、普通文本和错误信息都不作为交付标识。
  }
}

export function Delivery({ tool, projectId }: { tool: AgentToolCall; projectId: number }) {
  const { busy, openNode, openFile } = useProjectOpener();
  const item = delivery(tool);
  if (item?.type === "failure") return <p role="alert" className="text-danger">{item.message}</p>;
  if (!item || item.projectId !== projectId) return null;
  if (item.type === "composition") return <Composition projectId={projectId} jobId={item.jobId} />;
  if (item.type === "file") return <Button variant="secondary" className="max-w-full" isDisabled={busy}
    onPress={() => openFile(item.path, { id: item.fileId })}>
    <FileText size={16} /><span className="truncate" title={item.path}>打开文件 {item.path}</span>
  </Button>;
  return <Button variant="secondary" className="max-w-full" isDisabled={busy}
    onPress={() => void openNode(item.canvasPath, item.nodeId, true, item)}>
    <NotebookPen size={16} /><span className="truncate" title={item.canvasPath}>打开剧本 {item.label}</span>
  </Button>;
}

const jobView = z.object({
  id: z.string().uuid(), projectId: z.number(), status: z.enum(["queued","running","succeeded","failed","cancelled"]),
  errorMessage: z.string().nullish(), result: z.object({ delivery: file.optional() }).nullish(),
});

// 通过作业身份重开对话，重新鉴权并查询同一份输出，不重放合成请求。
function Composition({ projectId, jobId }: { projectId: number; jobId: string }) {
  const { busy, openFile } = useProjectOpener();
  const query = useQuery({
    queryKey: ["composition", projectId, jobId],
    gcTime: 0,
    queryFn: async ({ signal }) => {
      const job = jobView.parse(await request({ url: "/api/compositions/" + jobId, signal }));
      if (job.id !== jobId || job.projectId !== projectId) throw new Error("成片不属于当前项目");
      return job;
    },
    refetchInterval: ({ state }) => state.data && ["queued", "running"].includes(state.data.status) ? 1000 : false,
  });
  if (query.error) return <p role="alert" className="text-danger">{errorText(query.error)}</p>;
  const job = query.data;
  if (!job || job.status === "queued" || job.status === "running") return <p role="status">正在合成成片…</p>;
  if (job.status === "cancelled") return <p role="status">合成已取消</p>;
  if (job.status === "failed") return <p role="alert" className="text-danger">{job.errorMessage || "合成失败"}</p>;
  const item = job.result?.delivery;
  if (item?.projectId !== projectId) return <p role="alert">未找到交付文件，请检查项目文件。</p>;
  return <Button variant="secondary" className="max-w-full" isDisabled={busy}
    onPress={() => openFile(item.path, { id: item.fileId, revision: item.revision })}>
    <Film size={16} /><span className="truncate" title={item.path}>打开成片 {item.path}</span>
  </Button>;
}
