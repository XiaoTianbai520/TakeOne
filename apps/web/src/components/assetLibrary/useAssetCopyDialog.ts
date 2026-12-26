import { computed, ref } from "vue";
import { ElMessage } from "element-plus";
import { copyAsset, listCopyProjects, prepareShare, type SharePlan } from "./api";
import type { AssetView, CopyProjectOption } from "./types";
import { assetErrorCode, describeAssetError } from "./assetErrors";
import {
  beginCopyOperation,
  buildCopyRequest,
  copyErrorAction,
  copyResultMessage,
  copyShareSummary,
  copyTargetProjects,
  retargetCopyOperation,
  type CopyOperation,
} from "./assetCopy";

export interface AssetCopyDialogDeps {
  /** 复制成功后设置顶部操作提示。 */
  showNotice: (notice: { kind: "copy"; text: string }) => void;
  /** 复制成功后刷新素材列表与标签。 */
  refreshAfterCopy: () => void;
  /** 识别被主动取消的请求，避免把取消当成错误展示。 */
  isCanceled: (error: unknown) => boolean;
}

/**
 * 「复制到项目」对话的独立状态机：打开时拉取可写入项目、维护幂等操作、提交复制并处理冲突续期。
 * 与素材列表/筛选/上传逻辑解耦，视图只负责展示与把结果写回列表。
 */
export function useAssetCopyDialog(deps: AssetCopyDialogDeps) {
  const copyOpen = ref(false);
  const copyAssetRef = ref<AssetView | null>(null);
  const copyProjects = ref<CopyProjectOption[]>([]);
  const copyProjectsLoading = ref(false);
  const copyProjectsError = ref("");
  const copyTargetId = ref<number | null>(null);
  const copyOperation = ref<CopyOperation | null>(null);
  const copySubmitting = ref(false);
  const copyError = ref("");
  const copyPlan = ref<SharePlan | null>(null);
  let copySeq = 0;
  let copyAbort: AbortController | null = null;

  const copyTargets = computed<CopyProjectOption[]>(() =>
    copyTargetProjects(copyProjects.value, copyAssetRef.value?.projectId ?? null),
  );
  const selectedCopyProject = computed<CopyProjectOption | null>(
    () => copyTargets.value.find(project => project.id === copyTargetId.value) ?? null,
  );
  const copySummary = computed(() =>
    copyAssetRef.value ? copyShareSummary(copyAssetRef.value, selectedCopyProject.value) : null,
  );
  const copyCanConfirm = computed(
    () =>
      !!selectedCopyProject.value && !!copyPlan.value &&
      !!copyOperation.value &&
      !!buildCopyRequest(copyOperation.value) &&
      !copySubmitting.value,
  );

  async function fetchCopyProjects(seq: number): Promise<void> {
    copyProjectsLoading.value = true;
    copyProjectsError.value = "";
    copyAbort?.abort();
    const controller = new AbortController();
    copyAbort = controller;
    try {
      const list = await listCopyProjects(controller.signal);
      if (seq !== copySeq) return;
      copyProjects.value = list;
      if (copyTargetId.value !== null && !copyTargets.value.some(project => project.id === copyTargetId.value)) {
        copyTargetId.value = null;
        const asset = copyAssetRef.value;
        copyOperation.value = asset ? beginCopyOperation({ sourceAssetId: asset.id, targetProjectId: null }) : null;
      }
    } catch (error) {
      if (seq !== copySeq || deps.isCanceled(error)) return;
      copyProjects.value = [];
      copyProjectsError.value = describeAssetError(error, "可写入的项目加载失败，请重试");
    } finally {
      if (seq === copySeq) copyProjectsLoading.value = false;
    }
  }

  /** 所有复制入口统一打开「复制到项目」对话，由用户明确选择目标项目并确认共享范围。 */
  function onCardCopy(asset: AssetView): void {
    openCopyDialog(asset);
  }

  function openCopyDialog(asset: AssetView): void {
    if (!asset.capabilities.canCopyToProject && asset.scope !== "project") return;
    copySeq += 1;
    const seq = copySeq;
    copyAbort?.abort();
    copyAbort = null;
    copyAssetRef.value = asset;
    copyProjects.value = [];
    copyProjectsLoading.value = true;
    copyProjectsError.value = "";
    copyTargetId.value = null;
    copyPlan.value = null;
    copyOperation.value = beginCopyOperation({ sourceAssetId: asset.id, targetProjectId: null });
    copySubmitting.value = false;
    copyError.value = "";
    copyOpen.value = true;
    void fetchCopyProjects(seq);
  }

  function retryCopyProjects(): void {
    if (copyProjectsLoading.value) return;
    copySeq += 1;
    void fetchCopyProjects(copySeq);
  }

  async function onCopyTargetChange(value: unknown): Promise<void> {
    const asset = copyAssetRef.value;
    if (!asset || copySubmitting.value) return;
    const targetId = typeof value === "number" && Number.isSafeInteger(value) && value > 0 ? value : null;
    const previous = copyOperation.value;
    copyOperation.value =
      previous && previous.sourceAssetId === asset.id
        ? retargetCopyOperation(previous, targetId)
        : beginCopyOperation({ sourceAssetId: asset.id, targetProjectId: targetId });
    copyError.value = "";
    copyPlan.value = null;
    const seq = ++copySeq;
    if (!targetId) return;
    try {
      const plan = await prepareShare(asset.id, targetId);
      if (seq !== copySeq) return;
      if (plan.sourceVersion !== asset.version || plan.projectName !== selectedCopyProject.value?.name) {
        throw new Error("素材或项目已变更，请重新选择");
      }
      copyPlan.value = plan;
    } catch (error) {
      if (seq === copySeq) copyError.value = describeAssetError(error, "请重新选择素材和目标项目");
    }
  }

  function closeCopyDialog(): void {
    if (copySubmitting.value) return;
    copyOpen.value = false;
  }

  function clearCopyState(): void {
    copySeq += 1;
    copyAbort?.abort();
    copyAbort = null;
    copyAssetRef.value = null;
    copyProjects.value = [];
    copyProjectsLoading.value = false;
    copyProjectsError.value = "";
    copyTargetId.value = null;
    copyPlan.value = null;
    copyOperation.value = null;
    copySubmitting.value = false;
    copyError.value = "";
  }

  function onCopyDialogClosed(): void {
    if (copyOpen.value) return;
    clearCopyState();
  }

  async function confirmCopy(): Promise<void> {
    const asset = copyAssetRef.value;
    const op = copyOperation.value;
    const target = selectedCopyProject.value;
    const payload = buildCopyRequest(op);
    const plan = copyPlan.value;
    if (!asset || !op || !target || !payload || !plan || target.id !== payload.targetProjectId || copySubmitting.value) return;
    copySubmitting.value = true;
    copyError.value = "";
    const seq = copySeq;
    try {
      const created = await copyAsset(asset.id, payload, plan.token);
      if (seq !== copySeq) return;
      deps.showNotice({ kind: "copy", text: copyResultMessage(created, target) });
      ElMessage.success("已复制到项目");
      copyOpen.value = false;
      deps.refreshAfterCopy();
    } catch (error) {
      if (seq !== copySeq || deps.isCanceled(error)) return;
      copyError.value = describeAssetError(error, "复制失败，未创建任何项目副本，请重试");
      if (copyErrorAction(assetErrorCode(error)) === "renew") {
        // 幂等键失效/冲突时，视为一次新的复制操作。
        copyOperation.value = beginCopyOperation({ sourceAssetId: asset.id, targetProjectId: target.id });
      }
    } finally {
      if (seq === copySeq) copySubmitting.value = false;
    }
  }

  /** 卸载时停止在途请求并让迟到的响应失效。 */
  function disposeCopy(): void {
    copySeq += 1;
    copyAbort?.abort();
    copyAbort = null;
  }

  return {
    copyOpen,
    copyAssetRef,
    copyProjects,
    copyProjectsLoading,
    copyProjectsError,
    copyTargetId,
    copyOperation,
    copySubmitting,
    copyError,
    copyTargets,
    selectedCopyProject,
    copySummary,
    copyPlan,
    copyCanConfirm,
    onCardCopy,
    openCopyDialog,
    retryCopyProjects,
    onCopyTargetChange,
    closeCopyDialog,
    clearCopyState,
    onCopyDialogClosed,
    confirmCopy,
    disposeCopy,
  };
}
