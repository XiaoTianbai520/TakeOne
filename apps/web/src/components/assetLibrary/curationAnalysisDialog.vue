<template>
  <Teleport to="body">
    <AnimatePresence>
      <Motion
        v-if="open"
        key="curation-analysis-scrim"
        class="assetModalMask assetModalScrim"
        :initial="{ opacity: 0 }"
        :animate="{ opacity: 1 }"
        :exit="{ opacity: 0, transition: { duration: 0.16 } }"
        @mousedown.self="requestClose">
        <Motion
          key="curation-analysis-panel"
          as="section"
          class="assetModal analysisDialog assetModalPanel"
          role="dialog"
          aria-modal="true"
          aria-labelledby="curationAnalysisTitle"
          data-testid="curation-analysis-dialog"
          :initial="{ opacity: 0, y: 14, scale: 0.97 }"
          :animate="{ opacity: 1, y: 0, scale: 1 }"
          :exit="{ opacity: 0, y: 8, scale: 0.97, transition: { duration: 0.15 } }"
          :transition="springPanel">
        <header class="modalHeader">
          <div class="modalHeading">
            <h2 id="curationAnalysisTitle" class="modalTitle">模型分析授权</h2>
            <p class="modalSubtitle">调用模型前请核对拟处理对象、范围与可能费用；未明确授权不会发起任何模型请求。</p>
          </div>
          <button
            type="button"
            class="modalClose"
            aria-label="关闭模型分析授权窗口"
            data-testid="curation-analysis-close-x"
            :disabled="busy"
            @click="requestClose">
            <IconX :size="17" aria-hidden="true" />
          </button>
        </header>

        <div class="modalBody">
          <dl v-if="analysis" class="summaryList" aria-label="授权范围与费用摘要">
            <div v-for="item in summary.items" :key="item.label" class="summaryRow">
              <dt>{{ item.label }}</dt>
              <dd>{{ item.value }}</dd>
            </div>
          </dl>

          <div v-if="analysis" class="statusBlock" :class="statusToneClass" data-testid="curation-analysis-status">
            <div class="statusHead">
              <span class="statusDot" aria-hidden="true"></span>
              <strong data-testid="curation-analysis-status-label">{{ analysisStatusLabel(analysis.status) }}</strong>
              <span v-if="analysis.providerCallCount !== undefined && analysis.providerCallCount !== null" class="callCount">
                模型调用次数：{{ analysis.providerCallCount }}
              </span>
            </div>
            <p class="statusMessage" data-testid="curation-analysis-feedback">{{ feedback || message }}</p>
          </div>

          <p v-if="error" class="dialogError" role="alert" data-testid="curation-analysis-error">{{ error }}</p>

          <ul v-if="modelSuggestions.length" class="modelSuggestions" aria-label="模型候选建议">
            <li v-for="item in modelSuggestions" :key="item.id" :data-testid="`curation-analysis-suggestion-${item.id}`">
              <span class="modelSuggestionTitle">{{ suggestionTitle(item) }}</span>
              <span v-if="item.kind === 'field'" class="modelSuggestionValue">建议值：{{ proposedValueText(item.proposedValue) }}</span>
              <span class="modelSuggestionMeta">{{ suggestionStatusLabel(item.status) }} · {{ suggestionSourceLabel(item.source) }}</span>
            </li>
          </ul>
          <p v-if="modelSuggestions.length" class="suggestionHint">
            模型建议仅进入待精选，不覆盖任何人工决定；可在列表中选择确认、更正、跳过或解除。
          </p>
        </div>

        <footer class="modalFooter">
          <template v-if="canAuthorize">
            <button
              type="button"
              class="cancelButton"
              data-testid="curation-analysis-cancel"
              :disabled="busy"
              @click="emit('reject')">
              {{ phase === "rejecting" ? "取消中…" : summary.cancelLabel }}
            </button>
            <liquidButton
              variant="primary"
              shape="pill"
              data-testid="curation-analysis-authorize"
              :disabled="busy"
              @click="emit('authorize')">
              <template #icon><IconSparkles :size="15" /></template>
              {{ phase === "authorizing" ? "分析中…" : summary.confirmLabel }}
            </liquidButton>
          </template>
          <template v-else-if="busy">
            <button type="button" class="cancelButton" disabled data-testid="curation-analysis-busy">
              {{ phase === "authorizing" ? "分析中…" : phase === "rejecting" ? "取消中…" : "加载中…" }}
            </button>
          </template>
          <template v-else>
            <button
              type="button"
              class="cancelButton"
              data-testid="curation-analysis-refresh"
              :disabled="!analysis"
              @click="emit('refresh')">
              刷新状态
            </button>
            <liquidButton
              variant="primary"
              shape="pill"
              data-testid="curation-analysis-done"
              :disabled="busy"
              @click="requestClose">
              关闭
            </liquidButton>
          </template>
        </footer>
        </Motion>
      </Motion>
    </AnimatePresence>
  </Teleport>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted } from "vue";
import { AnimatePresence, Motion } from "motion-v";
import { springPanel } from "@/components/ui/motionTokens";
import { IconSparkles, IconX } from "@tabler/icons-vue";
import liquidButton from "@/components/ui/liquidButton.vue";
import {
  analysisStatusLabel,
  analysisStatusTone,
  buildAuthorizationSummary,
  proposedValueText,
  suggestionSourceLabel,
  suggestionStatusLabel,
  suggestionTitle,
  type AnalysisPhase,
  type CurationAnalysis,
} from "./curationWorkbench";

const props = defineProps<{
  modelValue: boolean;
  phase: AnalysisPhase;
  analysis: CurationAnalysis | null;
  message?: string;
  error?: string;
  busy?: boolean;
  canClose?: boolean;
  projectName?: string | null;
}>();

const emit = defineEmits<{
  "update:modelValue": [value: boolean];
  authorize: [];
  reject: [];
  refresh: [];
  close: [];
}>();

const open = computed(() => props.modelValue);
const summary = computed(() =>
  props.analysis
    ? buildAuthorizationSummary(props.analysis, { projectName: props.projectName ?? null })
    : { items: [], lines: [], confirmLabel: "授权并分析", cancelLabel: "取消" },
);
const statusTone = computed(() => analysisStatusTone(props.analysis?.status ?? ""));
const STATUS_TONE_CLASS: Record<string, string> = {
  neutral: "toneNeutral",
  progress: "toneProgress",
  success: "toneSuccess",
  danger: "toneDanger",
  muted: "toneMuted",
};
const statusToneClass = computed(() => STATUS_TONE_CLASS[statusTone.value] ?? "toneNeutral");
const feedback = computed(() => props.message || "");
const modelSuggestions = computed(() => props.analysis?.suggestions ?? []);
const canAuthorize = computed(
  () =>
    props.phase === "preview" &&
    props.analysis?.status === "pending_authorization" &&
    props.analysis?.scopeHash !== "" &&
    !!props.analysis?.scopeHash,
);

function requestClose(): void {
  if (props.busy || props.canClose === false) return;
  emit("update:modelValue", false);
  emit("close");
}

function onKeydown(event: KeyboardEvent): void {
  if (!props.modelValue || event.key !== "Escape") return;
  if (props.busy) {
    event.preventDefault();
    return;
  }
  event.preventDefault();
  requestClose();
}

onMounted(() => window.addEventListener("keydown", onKeydown, true));
onBeforeUnmount(() => window.removeEventListener("keydown", onKeydown, true));
</script>

<style scoped>
.assetModalMask {
  position: fixed;
  inset: 0;
  z-index: 3420;
  display: flex;
  align-items: center;
  justify-content: center;
  padding: 24px;
}
.assetModal {
  width: min(640px, calc(100vw - 48px));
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
  padding: 20px 22px 12px;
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
.modalBody {
  display: flex;
  flex-direction: column;
  gap: 14px;
  padding: 6px 22px 16px;
  overflow-y: auto;
}
.summaryList {
  margin: 0;
  display: flex;
  flex-direction: column;
  gap: 8px;
  padding: 14px;
  border-radius: var(--tf-r-card, 16px);
  border: 1px solid var(--tf-line);
  background: var(--tf-glass-inset);
}
.summaryRow {
  display: grid;
  grid-template-columns: 92px 1fr;
  gap: 10px;
  font-size: 12.5px;
  line-height: 1.55;
}
.summaryRow dt {
  color: var(--tf-text-3);
}
.summaryRow dd {
  margin: 0;
  color: var(--tf-text);
  word-break: break-word;
}
.statusBlock {
  display: flex;
  flex-direction: column;
  gap: 6px;
  padding: 12px 14px;
  border-radius: var(--tf-r-card, 16px);
  border: 1px solid var(--tf-line);
  background: var(--tf-glass-card);
}
.statusHead {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 13px;
}
.statusDot {
  width: 8px;
  height: 8px;
  border-radius: 50%;
  background: var(--tf-text-3);
}
.toneProgress .statusDot {
  background: var(--tf-accent);
  animation: pulse 1.2s ease-in-out infinite;
}
.toneSuccess .statusDot {
  background: var(--tf-success);
}
.toneDanger .statusDot {
  background: var(--tf-danger);
}
.callCount {
  margin-left: auto;
  font-size: 12px;
  color: var(--tf-text-3);
}
.statusMessage {
  margin: 0;
  font-size: 12.5px;
  line-height: 1.6;
  color: var(--tf-text-2);
}
.dialogError {
  margin: 0;
  padding: 10px 12px;
  border-radius: 12px;
  border: 1px solid color-mix(in srgb, var(--tf-danger) 40%, transparent);
  background: color-mix(in srgb, var(--tf-danger) 12%, transparent);
  color: var(--tf-danger);
  font-size: 12.5px;
}
.modelSuggestions {
  margin: 0;
  padding: 0;
  list-style: none;
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.modelSuggestions li {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
  padding: 9px 12px;
  border-radius: 12px;
  border: 1px solid var(--tf-line);
  background: var(--tf-glass-inset);
  font-size: 12.5px;
}
.modelSuggestionTitle {
  color: var(--tf-text);
  font-weight: 600;
}
.modelSuggestionValue {
  color: var(--tf-text-2);
}
.modelSuggestionMeta {
  margin-left: auto;
  color: var(--tf-text-3);
  font-size: 12px;
}
.suggestionHint {
  margin: 0;
  font-size: 12px;
  color: var(--tf-text-3);
}
.modalFooter {
  display: flex;
  justify-content: flex-end;
  gap: 10px;
  padding: 12px 22px 18px;
}
.cancelButton {
  height: 36px;
  padding: 0 16px;
  border-radius: 999px;
  border: 1px solid var(--tf-line);
  background: var(--tf-glass-card);
  color: var(--tf-text-2);
  font-size: 13px;
  cursor: pointer;
}
.cancelButton:disabled {
  opacity: 0.5;
  cursor: not-allowed;
}
.cancelButton:focus-visible,
.modalClose:focus-visible {
  outline: 2px solid var(--tf-accent);
  outline-offset: 2px;
}
@keyframes pulse {
  0%,
  100% {
    opacity: 0.4;
  }
  50% {
    opacity: 1;
  }
}
@media (prefers-reduced-motion: reduce) {
  .toneProgress .statusDot {
    animation: none;
  }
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
