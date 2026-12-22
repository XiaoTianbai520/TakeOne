/**
 * 节点「保留完整上游工作流」选项的纯逻辑。
 * 只有用户显式勾选（严格 boolean true）才在提交生成任务的 input 中携带 preserveWorkflow=true；
 * 默认关闭时显式提交 false，后端据此不写完整快照，仅保存脱敏生成信息。
 */

export const WORKFLOW_RETENTION_HINT =
  "默认关闭：只保存脱敏生成信息。勾选后额外保存上游工作流版本引用、节点、连接、参数与工作区输入引用；凭据、令牌、临时地址和本地路径会被剔除，无权保存的引用不会写入。";

export function isWorkflowRetentionEnabled(value: unknown): boolean {
  return value === true;
}

export function buildWorkflowRetentionInput<T extends Record<string, unknown>>(
  base: T,
  enabled: unknown,
): T & { preserveWorkflow: boolean } {
  return { ...base, preserveWorkflow: isWorkflowRetentionEnabled(enabled) };
}
