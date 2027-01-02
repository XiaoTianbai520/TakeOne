import { Button } from "@heroui/react";
import { useQuery } from "@tanstack/react-query";
import { useState } from "react";
import { useStore } from "zustand";
import { errorText, request } from "../session";
import { pending } from "../canvas/generationRecovery";
import { useEditor } from "../canvas/editor";
import { mediaNames } from "@/components/assetLibrary/assetFormat";

const labels = {
  waiting: "等待上游", pending: "排队中", submitting: "提交中", running: "生成中",
  completed: "已完成", failed: "失败", skipped: "已跳过", cancelled: "已取消",
};

type Item = {
  planId: string;
  nodeId: string;
  mediaType: "image" | "video" | "audio";
  status: keyof typeof labels;
  note?: string;
};

const active = (item: Item) => ["waiting", "pending", "submitting", "running"].includes(item.status);

export function PlanProgress({ owner }: { owner: number }) {
  const editor = useEditor();
  const { fileId, path, files: { projectId }, store } = editor;
  const marked = useStore(store, state => state.document.nodes.some(node => pending(node)?.owner === owner));
  const params = { projectId, fileId };
  const plans = useQuery({
    queryKey: ["generationPlans", owner, projectId, fileId, path],
    queryFn: ({ signal }) => request<Item[]>({ url: "/api/ai/media/plans", params, signal }),
    enabled: !!fileId,
    refetchInterval: query => query.state.data?.some(active) || (marked && query.state.status === "error") ? 1800 : false,
    gcTime: 0,
  });
  if (!plans.data?.length) return plans.isError && marked
    ? <p role="alert" className="mx-4 text-xs text-danger">暂时无法读取生成进度，正在重连…</p> : null;
  const groups = Map.groupBy(plans.data, item => item.planId);
  return <div className="max-h-[28vh] shrink-0 overflow-auto border-b border-border text-xs">
    {plans.isError && <p role="alert" className="mx-4 text-danger">进度更新中断，正在重连…</p>}
    {[...groups].map(([id, items]) => <Progress key={id} items={items} onCancel={async () => {
      await request({ method: "POST", url: "/api/ai/media/plans/" + encodeURIComponent(id) + "/cancel", data: params });
      await plans.refetch();
    }} />)}
  </div>;
}

function Progress({ items, onCancel }: { items: Item[]; onCancel: () => Promise<void> }) {
  const editor = useEditor();
  const nodes = useStore(editor.store, state => state.document.nodes);
  const [error, setError] = useState("");
  const [busy, setBusy] = useState(false);
  const counts = (status: Item["status"]) => items.filter(item => item.status === status).length;
  const done = items.length - items.filter(active).length;
  const pending = counts("waiting") + counts("pending");
  const summary = [
    ["已完成", counts("completed")], ["生成中", items.length - pending - done],
    ["等待", pending], ["失败", counts("failed")], ["跳过", counts("skipped")], ["取消", counts("cancelled")],
  ].filter(([, count]) => count).map(([name, count]) => name + " " + count).join(" · ");
  return <details className="px-4 py-2.5" aria-label="生成进度">
    <summary className="cursor-pointer">
      <span role="status" className="tabular-nums">
        <strong className="font-medium">{done === items.length ? "计划已结束" : "后台生成"} · {done}/{items.length}</strong>
        <span className="ml-2 text-muted">{summary}</span>
      </span>
    </summary>
    <p className="mt-2 text-muted">{done < items.length
      ? "已受理，可关闭页面。停止对话不影响本计划。" : "需要重做时，选择对应的画布节点重新生成。"}</p>
    <ul className="my-2 grid gap-1.5">
      {items.map(item => {
        const node = nodes.find(node => node.id === item.nodeId);
        const label = node?.data?.label || mediaNames[item.mediaType];
        return <li key={item.nodeId} className="flex items-start justify-between gap-2">
          {node ? <Button size="sm" variant="ghost" className="h-auto min-w-0 justify-start whitespace-normal break-all px-0 text-left"
            aria-label={"定位 " + label} onPress={() => editor.locate(node.id)}>{String(label)}</Button>
            : <span className="min-w-0 break-all">{String(label)}（已移除）</span>}
          <span className="max-w-3/5 shrink-0 text-right text-muted">{labels[item.status]}{item.note && item.note !== labels[item.status] && " · " + item.note}</span>
        </li>;
      })}
    </ul>
    {pending > 0 && <Button size="sm" variant="secondary" isDisabled={busy} onPress={async () => {
      setBusy(true);
      setError("");
      try { await onCancel(); } catch (reason) { setError(errorText(reason)); } finally { setBusy(false); }
    }}>取消剩余任务</Button>}
    {error && <p role="alert" className="mt-1 text-danger">{error}</p>}
  </details>;
}
