import { Button } from "@heroui/react";
import { FileText, NotebookPen } from "lucide-react";
import { z } from "zod";
import type { AgentToolCall } from "../../../web/src/lib/agentTypes";
import { useProjectOpener } from "../files/open";

const field = z.string().min(1);
const file = z.object({ type: z.literal("file"), projectId: z.number(), path: field, fileId: field, revision: field });
const script = z.object({
  type: z.literal("script"), projectId: z.number(), canvasPath: field, canvasFileId: field,
  nodeId: field, label: field, fileId: field, revision: field, path: field,
});

function delivery(tool: AgentToolCall) {
  if (!tool.result || !["nodeTools", "write", "edit", "downloadImage"].includes(tool.name)) return;
  try {
    // AgentScope 把 Java 工具返回的 JSON 字符串编码为文本块。
    const result = JSON.parse(z.string().parse(JSON.parse(tool.result)));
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
  if (!item || item.projectId !== projectId) return null;
  if (item.type === "file") return <Button variant="secondary" className="max-w-full" isDisabled={busy}
    onPress={() => openFile(item.path, { id: item.fileId })}>
    <FileText size={16} /><span className="truncate" title={item.path}>打开文件 {item.path}</span>
  </Button>;
  return <Button variant="secondary" className="max-w-full" isDisabled={busy}
    onPress={() => void openNode(item.canvasPath, item.nodeId, true, item)}>
    <NotebookPen size={16} /><span className="truncate" title={item.canvasPath}>打开剧本 {item.label}</span>
  </Button>;
}
