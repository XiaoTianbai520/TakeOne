import { describe, expect, it } from "vitest";
import {
  formatTaskVersionBadge,
  getComfyUiTaskSourceLabel,
  getComfyUiTaskStatusMeta,
  isComfyUiTaskActive,
  summarizeCancelFeedback,
} from "@/components/settings/panels/mediaModel/comfyUiTaskApi";

describe("comfyUiTaskApi", () => {
  it("maps task statuses, sources and version badges accurately", () => {
    expect(isComfyUiTaskActive("pending")).toBe(true);
    expect(isComfyUiTaskActive("submitting")).toBe(true);
    expect(isComfyUiTaskActive("running")).toBe(true);
    expect(isComfyUiTaskActive("completed")).toBe(false);
    expect(isComfyUiTaskActive("failed")).toBe(false);
    expect(isComfyUiTaskActive("cancelled")).toBe(false);

    expect(getComfyUiTaskStatusMeta("pending")).toEqual({ label: "排队中", type: "info" });
    expect(getComfyUiTaskStatusMeta("submitting")).toEqual({ label: "提交中", type: "warning" });
    expect(getComfyUiTaskStatusMeta("running")).toEqual({ label: "生成中", type: "primary" });
    expect(getComfyUiTaskStatusMeta("completed")).toEqual({ label: "已完成", type: "success" });
    expect(getComfyUiTaskStatusMeta("failed")).toEqual({ label: "失败", type: "danger" });
    expect(getComfyUiTaskStatusMeta("cancelled")).toEqual({ label: "已取消", type: "info" });

    expect(getComfyUiTaskSourceLabel("canvas")).toBe("画布");
    expect(getComfyUiTaskSourceLabel("agent")).toBe("助手");
    expect(getComfyUiTaskSourceLabel("dry_run")).toBe("试运行");

    expect(formatTaskVersionBadge({ workflowVersionNumber: 2, workflowVersionId: "ver-2", taskSource: "canvas" })).toBe("v2");
    expect(formatTaskVersionBadge({ workflowVersionNumber: 0, workflowVersionId: null, taskSource: "dry_run" })).toBe("草稿");
  });

  it("reports honest feedback when cancellation is confirmed vs uncertain", () => {
    expect(summarizeCancelFeedback({
      status: "cancelled",
      cancelState: "confirmed",
      cancelMessage: "任务已在排队阶段取消，未提交至 ComfyUI",
    })).toEqual({
      kind: "success",
      message: "任务已在排队阶段取消，未提交至 ComfyUI",
    });

    expect(summarizeCancelFeedback({
      status: "running",
      cancelState: "uncertain",
      cancelMessage: "ComfyUI 当前正在执行其他任务，未触发全局中断，无法确认目标任务是否已取消",
    })).toEqual({
      kind: "warning",
      message: "ComfyUI 当前正在执行其他任务，未触发全局中断，无法确认目标任务是否已取消",
    });
  });
});
