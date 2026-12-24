<template>
  <Teleport to="body">
    <AnimatePresence>
      <Motion
        v-if="modelValue"
        key="curation-workbench-scrim"
        class="assetModalMask assetModalScrim"
        :initial="{ opacity: 0 }"
        :animate="{ opacity: 1 }"
        :exit="{ opacity: 0, transition: { duration: 0.16 } }"
        @mousedown.self="requestClose">
        <Motion
          key="curation-workbench-panel"
          as="section"
          class="assetModal curationWorkbench assetModalPanel"
          role="dialog"
          aria-modal="true"
          aria-labelledby="curationWorkbenchTitle"
          data-testid="curation-workbench"
          :initial="{ opacity: 0, y: 14, scale: 0.97 }"
          :animate="{ opacity: 1, y: 0, scale: 1 }"
          :exit="{ opacity: 0, y: 8, scale: 0.97, transition: { duration: 0.15 } }"
          :transition="springPanel">
        <header class="modalHeader">
          <div class="modalHeading">
            <h2 id="curationWorkbenchTitle" class="modalTitle">待精选</h2>
            <p class="modalSubtitle">
              素材导入与生成收录后先由规则自动建立确定关联；信息不足或存在冲突时只给出候选建议，素材本身立即可用。
              确认、更正、跳过或解除关联都会记为人工决定，后续自动整理与模型分析不会覆盖。
            </p>
          </div>
          <button
            type="button"
            class="modalClose"
            aria-label="关闭待精选窗口"
            data-testid="curation-close"
            :disabled="panelBusy"
            @click="requestClose">
            <IconX :size="17" aria-hidden="true" />
          </button>
        </header>

        <div class="curationToolbar">
          <div class="toolbarLeft">
            <span class="summaryText" data-testid="curation-summary">{{ summaryLine }}</span>
          </div>
          <div class="toolbarRight">
            <button
              type="button"
              class="ghostButton"
              data-testid="curation-refresh"
              :disabled="panelBusy || loading"
              @click="reloadAll">
              {{ loading ? "刷新中…" : "刷新" }}
            </button>
            <liquidButton
              variant="primary"
              shape="pill"
              data-testid="curation-run"
              :disabled="panelBusy || running"
              @click="runRules">
              <template #icon><IconWand :size="15" /></template>
              {{ running ? "整理中…" : "重新整理" }}
            </liquidButton>
          </div>
        </div>

        <p v-if="runMessage" class="runMessage" role="status" data-testid="curation-run-result">{{ runMessage }}</p>
        <p v-if="actionError || runError" class="errorBanner" role="alert" data-testid="curation-error">
          {{ actionError || runError }}
        </p>

        <div class="curationBody">
          <div v-if="loading && !list.items.length" class="emptyState" data-testid="curation-loading">正在加载待精选建议…</div>
          <div v-else-if="!list.items.length" class="emptyState" data-testid="curation-empty">
            暂无待精选建议。规则可确定的关联已自动完成；需要模型帮助时可选择素材与模型后预览授权。
          </div>
          <ul v-else class="groupList" data-testid="curation-list">
            <li v-for="group in groups" :key="group.assetId" class="assetGroup" :data-testid="`curation-group-${group.assetId}`">
              <label class="groupHead">
                <input
                  type="checkbox"
                  :checked="selectedAssetIds.includes(group.assetId)"
                  :disabled="analysisOpen || panelBusy"
                  :aria-label="`选择素材 ${group.assetName}`"
                  :data-testid="`curation-select-${group.assetId}`"
                  @change="toggleAsset(group.assetId)" />
                <span class="assetName">{{ group.assetName }}</span>
                <span class="candidateCount">{{ group.items.length }} 条候选</span>
              </label>
              <ul class="suggestionList">
                <curationSuggestionItem
                  v-for="item in group.items"
                  :key="item.id"
                  :suggestion="item"
                  :profiles="profiles"
                  :busy="actionBusyId === item.id || analysisOpen"
                  @confirm="onConfirm"
                  @correct="onCorrect"
                  @skip="onSkip"
                  @dismiss="onDismiss" />
              </ul>
            </li>
          </ul>
        </div>

        <section class="analysisBar" aria-label="授权后模型分析">
          <div class="analysisRow">
            <label class="modelField">
              <span class="modelLabel">分析模型</span>
              <select
                v-model="selectedModelKey"
                data-testid="curation-model-select"
                :disabled="analysisOpen || panelBusy || !models.length">
                <option value="">{{ models.length ? "请选择可用模型" : "暂无可用的模型配置" }}</option>
                <option v-for="model in models" :key="modelKey(model)" :value="modelKey(model)">{{ modelOptionLabel(model) }}</option>
              </select>
            </label>
            <span class="selectedCount" data-testid="curation-selected-count">已选 {{ selectedAssetIds.length }} 个素材</span>
            <button
              type="button"
              class="previewButton"
              data-testid="curation-analyze-open"
              :disabled="analysisOpen || panelBusy || !selectedAssetIds.length || !selectedModel || !!contentIssue"
              @click="openPreview">
              {{ creating ? "正在准备授权信息…" : "预览授权与费用…" }}
            </button>
          </div>
          <p v-if="selectedModel" class="modelHint" data-testid="curation-model-hint">{{ modelPricingHint(selectedModel) }}</p>
          <p v-if="selectedModel" class="modelHint" data-testid="curation-model-capabilities">
            {{ modelCapabilitiesHint(selectedModel) }}
          </p>
          <p
            v-if="!selectedModel && !loading && !models.length && !modelsError"
            class="modelHint"
            data-testid="curation-models-empty">
            当前没有可用的模型配置（需已启用的供应商与模型）。规则整理与手动纠错不受影响。
          </p>
          <p v-if="contentIssue" class="modelHint errorText" role="alert" data-testid="curation-content-unsupported">
            {{ contentIssue }}
          </p>
          <p v-if="modelsError" class="modelHint errorText" role="alert">{{ modelsError }}</p>
          <p v-if="createError" class="errorBanner inline" role="alert" data-testid="curation-create-error">{{ createError }}</p>
          <p class="modelHint">
            未授权不会调用模型；不支持的内容类型会在授权前提示并阻止调用，仍可继续手动整理与创作。分析建议仅进入待精选，不覆盖人工决定。
          </p>
        </section>
        </Motion>
      </Motion>
    </AnimatePresence>

    <curationAnalysisDialog
      :model-value="dialogOpen"
      :phase="analysisState.phase"
      :analysis="analysisState.analysis"
      :message="analysisState.message"
      :error="dialogError"
      :busy="analysisState.busy || creating"
      :can-close="analysisState.canClose && !creating"
      :project-name="projectName ?? null"
      @update:model-value="onDialogModel"
      @authorize="authorizeAnalysis"
      @reject="rejectAnalysis"
      @refresh="refreshAnalysisStatus"
      @close="closeAnalysis" />
  </Teleport>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from "vue";
import { AnimatePresence, Motion } from "motion-v";
import { springPanel } from "@/components/ui/motionTokens";
import { IconWand, IconX } from "@tabler/icons-vue";
import liquidButton from "@/components/ui/liquidButton.vue";
import curationAnalysisDialog from "./curationAnalysisDialog.vue";
import curationSuggestionItem from "./curationSuggestionItem.vue";
import {
  authorizeCurationAnalysis,
  confirmCurationSuggestion,
  correctCurationSuggestion,
  createCurationAnalysis,
  dismissCurationSuggestion,
  getCurationAnalysis,
  listCurationModels,
  listCurationSuggestions,
  rejectCurationAnalysis,
  runCuration,
  skipCurationSuggestion,
} from "./api";
import {
  buildAnalysisCreatePayload,
  buildAuthorizePayload,
  buildRejectPayload,
  contentSupportIssue,
  describeAnalysisFeedback,
  describeCurationError,
  groupSuggestionsByAsset,
  initialAnalysisState,
  isBusyPhase,
  modelOptionLabel,
  modelCapabilitiesHint,
  modelPricingHint,
  normalizeSuggestionList,
  phaseFromStatus,
  reduceAnalysisState,
  summarizeRunResult,
  suggestionListSummary,
  type AnalysisState,
  type CurationAnalysis,
  type CurationCorrectPayload,
  type CurationModelOption,
  type CurationSuggestion,
  type CurationSuggestionList,
} from "./curationWorkbench";
import type { AssetScope, CreativeProfileView } from "./types";

const POLL_INTERVAL_MS = 1200;
const POLL_MAX_ATTEMPTS = 50;

const props = defineProps<{
  modelValue: boolean;
  scope: AssetScope;
  projectId?: number | null;
  projectName?: string | null;
  profiles?: CreativeProfileView[];
}>();

const emit = defineEmits<{
  "update:modelValue": [value: boolean];
  changed: [];
}>();

const loading = ref(false);
const list = ref<CurationSuggestionList>({ items: [], total: 0, conflictCount: 0 });
const actionError = ref("");
const runError = ref("");
const runMessage = ref("");
const running = ref(false);
const actionBusyId = ref("");

const models = ref<CurationModelOption[]>([]);
const modelsError = ref("");
const selectedModelKey = ref("");
const selectedAssetIds = ref<string[]>([]);
const idempotencyKey = ref("");
const creating = ref(false);
const createError = ref("");

const analysisState = ref<AnalysisState>(initialAnalysisState());
const dialogError = ref("");
let pollTimer: ReturnType<typeof setTimeout> | null = null;
let pollAttempts = 0;
let loadSeq = 0;

const groups = computed(() => groupSuggestionsByAsset(list.value.items));
const summaryLine = computed(() => suggestionListSummary(list.value));
const selectedModel = computed<CurationModelOption | null>(
  () => models.value.find(model => modelKey(model) === selectedModelKey.value) ?? null,
);
const selectedContentSubjects = computed(() => {
  const selected = new Set(selectedAssetIds.value);
  return groups.value
    .filter(group => selected.has(group.assetId))
    .map(group => ({
      assetId: group.assetId,
      assetName: group.assetName,
      assetMediaType: group.assetMediaType ?? null,
    }));
});
const contentIssue = computed(() => contentSupportIssue(selectedContentSubjects.value, selectedModel.value));
const analysisOpen = computed(() => analysisState.value.phase !== "idle");
const dialogOpen = computed(() => analysisOpen.value && props.modelValue);
const panelBusy = computed(() => analysisState.value.busy || creating.value);

function modelKey(model: { providerId: string; modelId: string }): string {
  return `${model.providerId}::${model.modelId}`;
}

function resetAnalysis(): void {
  stopPolling();
  analysisState.value = initialAnalysisState();
  dialogError.value = "";
  createError.value = "";
  creating.value = false;
  idempotencyKey.value = "";
}

async function loadSuggestions(): Promise<void> {
  const seq = ++loadSeq;
  loading.value = true;
  actionError.value = "";
  try {
    const result = await listCurationSuggestions(props.scope, props.projectId ?? null);
    if (seq !== loadSeq) return;
    list.value = normalizeSuggestionList(result);
    const known = new Set(list.value.items.map(item => item.assetId));
    selectedAssetIds.value = selectedAssetIds.value.filter(id => known.has(id));
  } catch (error) {
    if (seq !== loadSeq) return;
    actionError.value = describeCurationError(error, "加载待精选建议失败，请稍后重试");
  } finally {
    if (seq === loadSeq) loading.value = false;
  }
}

async function loadModels(): Promise<void> {
  modelsError.value = "";
  try {
    const result = await listCurationModels();
    models.value = Array.isArray(result?.items) ? result.items : [];
    if (selectedModelKey.value && !models.value.some(model => modelKey(model) === selectedModelKey.value)) {
      selectedModelKey.value = "";
    }
  } catch (error) {
    models.value = [];
    modelsError.value = describeCurationError(error, "加载可用模型失败，请稍后重试");
  }
}

async function reloadAll(): Promise<void> {
  if (panelBusy.value) return;
  await Promise.all([loadSuggestions(), loadModels()]);
}

async function runRules(): Promise<void> {
  if (panelBusy.value || running.value) return;
  running.value = true;
  runError.value = "";
  runMessage.value = "";
  actionError.value = "";
  try {
    const result = await runCuration({ scope: props.scope, projectId: props.projectId ?? null });
    runMessage.value = summarizeRunResult(result);
    await loadSuggestions();
    emit("changed");
  } catch (error) {
    runError.value = describeCurationError(error, "规则整理失败，请稍后重试");
  } finally {
    running.value = false;
  }
}

function toggleAsset(assetId: string): void {
  if (analysisOpen.value || panelBusy.value) return;
  const next = selectedAssetIds.value.includes(assetId)
    ? selectedAssetIds.value.filter(id => id !== assetId)
    : [...selectedAssetIds.value, assetId];
  selectedAssetIds.value = next;
  idempotencyKey.value = "";
  createError.value = "";
}

async function applySuggestionAction(
  id: string,
  fallback: string,
  action: (suggestionId: string) => Promise<unknown>,
): Promise<void> {
  if (actionBusyId.value !== "" || running.value || analysisOpen.value) return;
  actionBusyId.value = id;
  actionError.value = "";
  try {
    await action(id);
    await loadSuggestions();
    emit("changed");
  } catch (error) {
    actionError.value = describeCurationError(error, fallback);
  } finally {
    actionBusyId.value = "";
  }
}

function onConfirm(id: string): void {
  void applySuggestionAction(id, "确认失败，请稍后重试", confirmCurationSuggestion);
}

function onCorrect(id: string, payload: CurationCorrectPayload): void {
  void applySuggestionAction(id, "保存更正失败，请稍后重试", suggestionId => correctCurationSuggestion(suggestionId, payload));
}

function onSkip(id: string): void {
  void applySuggestionAction(id, "跳过失败，请稍后重试", skipCurationSuggestion);
}

function onDismiss(id: string): void {
  void applySuggestionAction(id, "解除关联失败，请稍后重试", dismissCurationSuggestion);
}

async function openPreview(): Promise<void> {
  if (panelBusy.value || analysisOpen.value) return;
  createError.value = "";
  if (!selectedAssetIds.value.length) {
    createError.value = "请先选择要分析的素材";
    return;
  }
  const model = selectedModel.value;
  if (!model) {
    createError.value = "请先选择可用模型";
    return;
  }
  if (contentIssue.value) {
    createError.value = contentIssue.value;
    return;
  }
  if (!idempotencyKey.value) {
    const suffix = Math.random().toString(36).slice(2, 10);
    idempotencyKey.value = `curation-${props.scope}-${Date.now()}-${suffix}`;
  }
  let payload;
  try {
    payload = buildAnalysisCreatePayload(selectedAssetIds.value, model.providerId, model.modelId, idempotencyKey.value);
  } catch (error) {
    createError.value = error instanceof Error ? error.message : "无法创建分析预览";
    return;
  }
  dialogError.value = "";
  analysisState.value = reduceAnalysisState(analysisState.value, { type: "preview_requested" });
  creating.value = true;
  try {
    const analysis = await createCurationAnalysis(payload);
    creating.value = false;
    idempotencyKey.value = "";
    analysisState.value = reduceAnalysisState(analysisState.value, { type: "preview_ready", analysis });
  } catch (error) {
    creating.value = false;
    const message = describeCurationError(error, "创建分析预览失败，请稍后重试");
    createError.value = message;
    analysisState.value = reduceAnalysisState(analysisState.value, { type: "create_failed", message });
  }
}

function stopPolling(): void {
  if (pollTimer !== null) {
    clearTimeout(pollTimer);
    pollTimer = null;
  }
  pollAttempts = 0;
}

function schedulePoll(): void {
  if (pollTimer !== null) return;
  pollTimer = setTimeout(() => {
    pollTimer = null;
    void pollOnce();
  }, POLL_INTERVAL_MS);
}

async function pollOnce(): Promise<void> {
  const current = analysisState.value;
  const analysis = current.analysis;
  if (current.phase !== "authorizing" || !analysis) return;
  pollAttempts += 1;
  try {
    const latest = await getCurationAnalysis(analysis.id);
    if (analysisState.value.phase !== "authorizing" || analysisState.value.analysis?.id !== analysis.id) return;
    analysisState.value = {
      phase: phaseFromStatus(latest.status),
      analysis: latest,
      message: describeAnalysisFeedback(latest),
      busy: false,
      canClose: true,
    };
    if (latest.status === "running") {
      if (pollAttempts < POLL_MAX_ATTEMPTS) {
        schedulePoll();
      } else {
        analysisState.value = {
          ...analysisState.value,
          message: "模型分析仍在进行中，可稍后点击「刷新状态」核对结果。",
        };
      }
      return;
    }
    stopPolling();
    void loadSuggestions();
    emit("changed");
  } catch (error) {
    stopPolling();
    if (analysisState.value.phase === "authorizing") {
      const message = describeCurationError(error, "无法获取任务状态，请刷新核对");
      dialogError.value = message;
      analysisState.value = { ...analysisState.value, phase: "error", busy: false, canClose: true, message };
    }
  }
}

async function authorizeAnalysis(): Promise<void> {
  const state = analysisState.value;
  if (state.phase !== "preview" || state.busy || state.analysis?.status !== "pending_authorization") return;
  const analysis = state.analysis;
  let payload;
  try {
    payload = buildAuthorizePayload(analysis);
  } catch (error) {
    dialogError.value = error instanceof Error ? error.message : "授权范围不完整，请重新发起分析";
    return;
  }
  const started = reduceAnalysisState(state, { type: "authorize_started" });
  if (started === state) return;
  analysisState.value = started;
  dialogError.value = "";
  try {
    const result = await authorizeCurationAnalysis(analysis.id, payload);
    const settled = reduceAnalysisState(analysisState.value, { type: "authorize_settled", analysis: result });
    analysisState.value =
      result.status === "running"
        ? {
            phase: "authorizing",
            analysis: result,
            message: describeAnalysisFeedback(result),
            busy: true,
            canClose: false,
          }
        : settled;
    await loadSuggestions();
    emit("changed");
    if (result.status === "running") {
      pollAttempts = 0;
      schedulePoll();
    }
  } catch (error) {
    const message = describeCurationError(error, "授权或分析请求失败，请刷新状态核对");
    analysisState.value = reduceAnalysisState(analysisState.value, { type: "authorize_failed", message });
    dialogError.value = message;
    await refreshAnalysisStatus(true);
    void loadSuggestions();
  }
}

async function rejectAnalysis(): Promise<void> {
  const state = analysisState.value;
  if (state.phase !== "preview" || state.busy || state.analysis?.status !== "pending_authorization") return;
  const analysis = state.analysis;
  const started = reduceAnalysisState(state, { type: "reject_started" });
  if (started === state) return;
  analysisState.value = started;
  dialogError.value = "";
  try {
    const result = await rejectCurationAnalysis(analysis.id, buildRejectPayload(analysis));
    analysisState.value = reduceAnalysisState(analysisState.value, { type: "reject_settled", analysis: result });
    emit("changed");
  } catch (error) {
    const message = describeCurationError(error, "取消授权失败，请重试");
    analysisState.value = reduceAnalysisState(analysisState.value, { type: "reject_failed", message });
    dialogError.value = message;
  }
}

async function refreshAnalysisStatus(silent = false): Promise<void> {
  const state = analysisState.value;
  const analysis = state.analysis;
  if (state.busy || !analysis) return;
  try {
    const latest = await getCurationAnalysis(analysis.id);
    if (analysisState.value.busy) return;
    analysisState.value = reduceAnalysisState(analysisState.value, { type: "status_refreshed", analysis: latest });
    if (!silent) dialogError.value = "";
  } catch (error) {
    if (!silent) dialogError.value = describeCurationError(error, "刷新任务状态失败，请稍后重试");
  }
}

function closeAnalysis(): void {
  if (analysisState.value.busy || creating.value) return;
  resetAnalysis();
  void loadSuggestions();
  emit("changed");
}

function onDialogModel(value: boolean): void {
  if (!value) closeAnalysis();
}

function requestClose(): void {
  if (panelBusy.value) return;
  emit("update:modelValue", false);
}

function onKeydown(event: KeyboardEvent): void {
  if (!props.modelValue || event.key !== "Escape" || analysisOpen.value) return;
  if (panelBusy.value) {
    event.preventDefault();
    return;
  }
  event.preventDefault();
  requestClose();
}

watch(
  () => props.modelValue,
  open => {
    if (!open) {
      if (!analysisState.value.busy && !creating.value) resetAnalysis();
      return;
    }
    selectedAssetIds.value = [];
    runMessage.value = "";
    runError.value = "";
    actionError.value = "";
    createError.value = "";
    idempotencyKey.value = "";
    analysisState.value = initialAnalysisState();
    void reloadAll();
  },
);

watch([selectedAssetIds, selectedModelKey], () => {
  idempotencyKey.value = "";
  createError.value = "";
});

watch(
  () => [props.scope, props.projectId],
  () => {
    if (analysisState.value.busy || creating.value) return;
    resetAnalysis();
    selectedAssetIds.value = [];
    selectedModelKey.value = "";
    list.value = { items: [], total: 0, conflictCount: 0 };
    if (props.modelValue) void reloadAll();
  },
);

onMounted(() => window.addEventListener("keydown", onKeydown, true));
onBeforeUnmount(() => {
  window.removeEventListener("keydown", onKeydown, true);
  stopPolling();
  loadSeq += 1;
});
</script>

<style scoped>
.assetModalMask {
  position: fixed;
  inset: 0;
  z-index: 3400;
  display: flex;
  align-items: center;
  justify-content: center;
  padding: 24px;
}
.assetModal {
  width: min(880px, calc(100vw - 48px));
  max-height: calc(100vh - 48px);
  display: flex;
  flex-direction: column;
  border-radius: var(--tf-r-card, 20px);
  border: 1px solid var(--tf-line);
  background: var(--tf-glass-elevated, var(--tf-glass-card));
  color: var(--tf-text);
  overflow: hidden;
}
.modalHeader {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 16px;
  padding: 20px 22px 10px;
}
.modalHeading {
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.modalTitle {
  margin: 0;
  font-size: 17px;
  font-weight: 650;
  color: var(--tf-text);
}
.modalSubtitle {
  margin: 0;
  font-size: 12.5px;
  line-height: 1.6;
  color: var(--tf-text-2);
}
.modalClose {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 32px;
  height: 32px;
  flex-shrink: 0;
  border-radius: 999px;
  border: 1px solid var(--tf-line);
  background: var(--tf-glass-card);
  color: var(--tf-text-2);
  cursor: pointer;
}
.modalClose:disabled {
  opacity: 0.45;
  cursor: not-allowed;
}
.curationToolbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 4px 22px 10px;
}
.toolbarRight {
  display: flex;
  align-items: center;
  gap: 8px;
}
.summaryText {
  font-size: 12.5px;
  color: var(--tf-text-2);
}
.ghostButton {
  height: 34px;
  padding: 0 14px;
  border-radius: 999px;
  border: 1px solid var(--tf-line);
  background: var(--tf-glass-card);
  color: var(--tf-text-2);
  font-size: 12.5px;
  cursor: pointer;
}
.ghostButton:disabled {
  opacity: 0.5;
  cursor: not-allowed;
}
.runMessage {
  margin: 0 22px 8px;
  padding: 8px 12px;
  border-radius: 12px;
  border: 1px solid color-mix(in srgb, var(--tf-success) 35%, transparent);
  background: color-mix(in srgb, var(--tf-success) 10%, transparent);
  color: var(--tf-success);
  font-size: 12.5px;
}
.errorBanner {
  margin: 0 22px 8px;
  padding: 8px 12px;
  border-radius: 12px;
  border: 1px solid color-mix(in srgb, var(--tf-danger) 40%, transparent);
  background: color-mix(in srgb, var(--tf-danger) 12%, transparent);
  color: var(--tf-danger);
  font-size: 12.5px;
}
.errorBanner.inline {
  margin: 0;
}
.curationBody {
  flex: 1;
  min-height: 160px;
  padding: 2px 22px 12px;
  overflow-y: auto;
}
.emptyState {
  padding: 28px 12px;
  text-align: center;
  font-size: 13px;
  color: var(--tf-text-3);
  border-radius: var(--tf-r-card, 16px);
  border: 1px dashed var(--tf-line);
  background: var(--tf-glass-inset);
}
.groupList,
.suggestionList {
  margin: 0;
  padding: 0;
  list-style: none;
  display: flex;
  flex-direction: column;
  gap: 10px;
}
.assetGroup {
  display: flex;
  flex-direction: column;
  gap: 8px;
  padding: 12px;
  border-radius: var(--tf-r-card, 18px);
  border: 1px solid var(--tf-line);
  background: var(--tf-glass-card);
}
.groupHead {
  display: flex;
  align-items: center;
  gap: 8px;
  cursor: pointer;
}
.assetName {
  font-size: 13.5px;
  font-weight: 600;
  color: var(--tf-text);
  word-break: break-all;
}
.candidateCount {
  margin-left: auto;
  font-size: 12px;
  color: var(--tf-text-3);
}
.analysisBar {
  display: flex;
  flex-direction: column;
  gap: 8px;
  padding: 14px 22px 18px;
  border-top: 1px solid var(--tf-line);
  background: var(--tf-glass-inset);
}
.analysisRow {
  display: flex;
  flex-wrap: wrap;
  align-items: flex-end;
  gap: 12px;
}
.modelField {
  display: flex;
  flex-direction: column;
  gap: 4px;
  min-width: 240px;
  flex: 1;
}
.modelLabel {
  font-size: 12px;
  color: var(--tf-text-3);
}
.modelField select {
  height: 34px;
  padding: 0 10px;
  border-radius: 10px;
  border: 1px solid var(--tf-line);
  background: var(--tf-glass-card);
  color: var(--tf-text);
  font-size: 12.5px;
}
.selectedCount {
  font-size: 12.5px;
  color: var(--tf-text-2);
  padding-bottom: 8px;
}
.previewButton {
  height: 36px;
  padding: 0 16px;
  border-radius: 999px;
  border: 1px solid var(--tf-accent);
  background: var(--tf-accent-soft);
  color: var(--tf-accent);
  font-size: 13px;
  font-weight: 600;
  cursor: pointer;
}
.previewButton:disabled {
  opacity: 0.5;
  cursor: not-allowed;
}
.modelHint {
  margin: 0;
  font-size: 12px;
  line-height: 1.55;
  color: var(--tf-text-3);
}
.modelHint.errorText {
  color: var(--tf-danger);
}
.ghostButton:focus-visible,
.modalClose:focus-visible,
.previewButton:focus-visible,
.modelField select:focus-visible,
.groupHead input:focus-visible {
  outline: 2px solid var(--tf-accent);
  outline-offset: 2px;
}

/* T5: keyboard focus ring for custom controls (docs/design.md focus-visible contract). */
button:focus-visible,
a:focus-visible,
input:focus-visible,
select:focus-visible,
textarea:focus-visible,
[role="button"]:focus-visible {
  outline: 2px solid var(--tf-accent);
  outline-offset: 2px;
}
</style>
