import { queryClient } from "../session";
import type { Submission } from "./runtime";

// 仅路由标识进浏览历史。需求和附件保存在当前账号内存，消费后即失效。
export function stageCreation(userId: number, projectId: number, submission: Submission) {
  const creation = crypto.randomUUID();
  queryClient.removeQueries({ queryKey: ["creation", userId] });
  queryClient.setQueryData(["creation", userId, projectId, creation], submission);
  return { creation };
}

export function takeCreation(userId: number, projectId: number, creation: string) {
  const queryKey = ["creation", userId, projectId, creation];
  const submission = queryClient.getQueryData<Submission>(queryKey);
  queryClient.removeQueries({ queryKey, exact: true });
  return submission;
}
