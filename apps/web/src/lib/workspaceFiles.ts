import { toValue, type MaybeRefOrGetter } from "vue";
import { useWorkspaceStore } from "@/stores/workspace";
import { guardAxiosError, guardedFetch } from "@/lib/http";
import { createWorkspaceFileClient, workspaceTransport } from "./workspaceFileClient";

export { isWorkspaceRevisionConflict, type TextSnapshot } from "./workspaceFileClient";

const transport = workspaceTransport(guardAxiosError, guardedFetch);

export default function useWorkspaceFiles(directory?: MaybeRefOrGetter<string | number | undefined>) {
  const workspace = directory === undefined ? useWorkspaceStore() : undefined;
  return createWorkspaceFileClient(() => directory === undefined ? workspace?.project?.id : toValue(directory), transport);
}
