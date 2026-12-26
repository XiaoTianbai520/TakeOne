import { Button } from "@heroui/react";
import { useMutation } from "@tanstack/react-query";
import { errorText, queryClient, request, useUser } from "./session";
import { getComfyUiTaskStatusMeta, type ComfyUiTaskItem } from "../../web/src/components/settings/panels/mediaModel/comfyUiTaskApi";

export type QueueTask = Pick<ComfyUiTaskItem, "id" | "status" | "progress" | "canCancel" | "queueAheadCount" |
  "cancelState" | "cancelMessage" | "workflowVersionNumber">;

export function queueProgress(task: QueueTask) {
  const label = getComfyUiTaskStatusMeta(task.status).label;
  if (task.status === "pending") return label + " · 前方 " + task.queueAheadCount + " 个任务";
  return task.status === "running" ? label + " " + task.progress + "%" : label;
}

export function CancelTask({ task }: { task: QueueTask }) {
  const { id } = useUser();
  const cancel = useMutation({
    mutationFn: () => request({method:"POST", url:"/api/comfyui/tasks/" + encodeURIComponent(task.id) + "/cancel"}),
    onSettled: () => Promise.all(["canvasTask","comfy"].map(name => queryClient.invalidateQueries({queryKey:[name,id]}))),
  });
  if (!task.canCancel) return null;
  return <div className="flex shrink-0 flex-col items-end gap-1">
    <Button size="sm" variant="secondary" isDisabled={cancel.isPending || task.cancelState === "requested"}
      onPress={() => cancel.mutate()}>取消任务</Button>
    {(cancel.error || task.cancelState) && <span className="max-w-44 text-xs wrap-anywhere" role="status">
      {cancel.error ? errorText(cancel.error) : task.cancelMessage || "等待确认取消"}
    </span>}
  </div>;
}
