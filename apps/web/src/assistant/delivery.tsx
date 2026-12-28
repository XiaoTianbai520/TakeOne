import { Button } from "@heroui/react";
import { useQuery } from "@tanstack/react-query";
import { Film, FileText, NotebookPen } from "lucide-react";
import { z } from "zod";
import type { AgentToolCall } from "@/lib/agentTypes";
import { errorText, request, useUser } from "../session";
import { useProjectOpener } from "../files/open";

const field = z.string().min(1);
const file = z.object({ type: z.literal("file"), projectId: z.number(), path: field, fileId: field, revision: field });
const scriptDelivery = z.object({
  type: z.literal("script"),
  projectId: z.number(),
  canvasPath: field,
  canvasFileId: field,
  nodeId: field,
  label: field,
  fileId: field,
  revision: field,
  path: field,
});
const canvasTextDelivery = z.object({
  kind: z.literal("canvasText"),
  canvas: z.object({ projectId: z.number(), path: field, fileId: field, revision: field }),
  nodeId: field,
  fileId: field,
  revision: field,
  label: field.optional(),
});
const canvasVideoDelivery = z.object({
  type: z.literal("canvasVideo"),
  projectId: z.number(),
  path: field,
  fileId: field,
  revision: field,
  nodeId: field.optional(),
  exportedNodeId: field.optional(),
  assetId: field.optional(),
  mimeType: field.optional(),
  durationMs: z.number().optional(),
});

function isInternalRecordPath(path: string) {
  return /^\.(?:agent|toonflow)(?:\/|$)/i.test(path);
}

function toScriptDelivery(raw: unknown, result: Record<string, unknown>, expectedNodeId?: string) {
  const modern = canvasTextDelivery.safeParse(raw);
  if (modern.success && (!expectedNodeId || modern.data.nodeId === expectedNodeId)) {
    return {
      type: "script" as const,
      projectId: modern.data.canvas.projectId,
      canvasPath: modern.data.canvas.path,
      canvasFileId: modern.data.canvas.fileId,
      nodeId: modern.data.nodeId,
      label: modern.data.label ?? (typeof result.label === "string" && result.label ? result.label : "正文"),
      fileId: modern.data.fileId,
      revision: modern.data.revision,
      path: "assets/" + modern.data.nodeId + "/content.md",
    };
  }
  const item = scriptDelivery.safeParse(raw);
  if (
    item.success &&
    (!expectedNodeId || item.data.nodeId === expectedNodeId) &&
    item.data.path === "assets/" + item.data.nodeId + "/content.md"
  ) {
    return item.data;
  }
}

function delivery(tool: AgentToolCall) {
  // 内部工作记录（write / edit）不再作为项目文档交付；仅画布正文节点、下载媒体与合成成片展示交付入口。
  if (!tool.result || !["nodeTools", "writeCanvasText", "downloadImage", "composeVideo", "getComposition"].includes(tool.name)) return;
  try {
    // AgentScope 把 Java 工具返回的 JSON 字符串编码为文本块。
    const result = JSON.parse(z.string().parse(JSON.parse(tool.result)));
    if (tool.name === "composeVideo" || tool.name === "getComposition") {
      if (result.success === false && typeof result.message === "string") return { type: "failure" as const, message: result.message };
      const job = z.object({ success: z.literal(true), jobId: field, projectId: z.number() }).parse(result);
      if (tool.name === "getComposition" && job.jobId !== tool.args?.jobId) return;
      return { type: "composition" as const, ...job };
    }
    if (tool.name === "downloadImage") {
      const item = file.parse(result.delivery);
      if (isInternalRecordPath(item.path)) return;
      return item;
    }
    if (tool.name === "writeCanvasText") {
      const expectedNodeId =
        tool.args?.source && typeof tool.args.source === "object" && "nodeId" in tool.args.source && typeof tool.args.source.nodeId === "string"
          ? tool.args.source.nodeId
          : undefined;
      return toScriptDelivery(result.delivery ?? result.source, result, expectedNodeId);
    }
    if (tool.args?.name !== "node:setText") return;
    const expectedNodeId = typeof tool.args.nodeId === "string" ? tool.args.nodeId : undefined;
    return toScriptDelivery(result.delivery ?? result.source, result, expectedNodeId);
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
  if (item.type === "file") {
    return (
      <Button
        variant="secondary"
        className="max-w-full"
        isDisabled={busy}
        onPress={() => openFile(item.path, { id: item.fileId })}>
        <FileText size={16} />
        <span className="truncate" title={item.path}>查看媒体 {item.path}</span>
      </Button>
    );
  }
  return (
    <Button
      variant="secondary"
      className="max-w-full"
      isDisabled={busy}
      onPress={() => void openNode(item.canvasPath, item.nodeId, "script", item)}>
      <NotebookPen size={16} />
      <span className="truncate" title={item.canvasPath}>打开正文 {item.label}</span>
    </Button>
  );
}

const jobView = z.object({
  id: field,
  projectId: z.number(),
  status: z.enum(["queued", "running", "succeeded", "failed", "cancelled"]),
  errorMessage: z.string().nullish(),
  result: z.object({
    exportedNodeId: field.optional(),
    canvasPath: field.optional(),
    canvasFileId: field.optional(),
    canvasRevision: field.optional(),
    assetId: field.optional(),
    durationMs: z.number().optional(),
    delivery: canvasVideoDelivery.optional(),
  }).nullish(),
});

// 通过作业身份重开对话，重新鉴权并查询同一份输出，不重放合成请求。
function Composition({ projectId, jobId }: { projectId: number; jobId: string }) {
  const { id: userId } = useUser();
  const { busy, openNode } = useProjectOpener();
  const query = useQuery({
    queryKey: ["composition", userId, projectId, jobId],
    gcTime: 0,
    queryFn: async ({ signal }) => {
      const job = jobView.parse(await request({ url: "/api/compositions/" + jobId, signal }));
      if (job.id !== jobId || job.projectId !== projectId) throw new Error("成片不属于当前项目");
      return job;
    },
    refetchInterval: ({ state }) => (state.data && ["queued", "running"].includes(state.data.status) ? 1000 : false),
  });
  if (query.error) return <p role="alert" className="text-danger">{errorText(query.error)}</p>;
  const job = query.data;
  if (!job || job.status === "queued" || job.status === "running") return <p role="status">正在合成成片…</p>;
  if (job.status === "cancelled") return <p role="status">合成已取消</p>;
  if (job.status === "failed") return <p role="alert" className="text-danger">{job.errorMessage || "合成失败"}</p>;

  const result = job.result;
  const deliveryItem = result?.delivery;
  if (deliveryItem && deliveryItem.projectId !== projectId) {
    return <p role="alert">未找到交付成片，请在素材库中查看。</p>;
  }
  const canvasPath = deliveryItem?.path ?? result?.canvasPath;
  const canvasFileId = deliveryItem?.fileId ?? result?.canvasFileId;
  const exportedNodeId = deliveryItem?.exportedNodeId ?? deliveryItem?.nodeId ?? result?.exportedNodeId;

  if (!canvasPath || !canvasFileId || !exportedNodeId) {
    return <p role="alert">未找到交付成片，请在素材库中查看。</p>;
  }
  return (
    <Button
      variant="secondary"
      className="max-w-full"
      isDisabled={busy}
      onPress={() => void openNode(canvasPath, exportedNodeId, "locate", { canvasFileId })}>
      <Film size={16} />
      <span className="truncate" title={canvasPath}>在画布查看成片</span>
    </Button>
  );
}
