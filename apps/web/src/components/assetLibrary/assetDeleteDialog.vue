<template>
  <Teleport to="body">
    <div v-if="modelValue" class="deleteModalMask assetModalScrim" @mousedown.self="requestClose">
      <section
        class="deleteModal assetModalPanel"
        role="dialog"
        aria-modal="true"
        aria-labelledby="assetDeleteTitle"
        aria-describedby="assetDeleteSubtitle"
        data-testid="asset-delete-dialog">
        <header class="deleteHeader">
          <div class="deleteHeading">
            <h2 id="assetDeleteTitle" class="deleteTitle">{{ titleText }}</h2>
            <p id="assetDeleteSubtitle" class="deleteSubtitle">
              请确认以下目标、关联与引用影响；取消会保留全部内容，确认删除后不可恢复。
            </p>
          </div>
          <button
            type="button"
            class="deleteClose"
            aria-label="关闭删除确认窗口"
            data-testid="asset-delete-close"
            :disabled="busy"
            @click="requestClose">
            <IconX :size="17" aria-hidden="true" />
          </button>
        </header>

        <div class="deleteBody">
          <p v-if="loading" class="deleteLoading" role="status" data-testid="asset-delete-loading">
            <IconLoader2 :size="15" class="deleteSpin" aria-hidden="true" />
            正在获取删除影响说明…
          </p>

          <template v-else>
            <div v-if="loadError" class="deleteInlineError" role="alert" data-testid="asset-delete-load-error">
              <span>{{ loadError }}</span>
              <button type="button" class="deleteTextButton" data-testid="asset-delete-retry" @click="retryLoad">
                重试
              </button>
            </div>

            <article
              v-for="impact in impacts"
              :key="impact.assetId"
              class="deleteImpact"
              :data-asset-id="impact.assetId"
              data-testid="asset-delete-impact">
              <header class="impactHeader">
                <span class="scopeBadge">{{ deleteScopeLabel(impact.target.scope) }}</span>
                <strong class="impactName" :title="impact.target.name">{{ impact.target.name }}</strong>
                <span class="impactVersion">v{{ impact.expectedVersion }}</span>
              </header>

              <div v-if="impact.blocking.length" class="deleteBlocking" role="alert" data-testid="asset-delete-blocking">
                <p v-for="(item, index) in impact.blocking" :key="index" class="blockingLine">
                  <IconAlertTriangle :size="14" aria-hidden="true" />
                  <span>{{ item.message }}</span>
                </p>
              </div>

              <section class="impactSection" data-testid="asset-delete-associations">
                <h3 class="sectionTitle">关联</h3>
                <dl class="impactRows">
                  <div v-for="row in deleteAssociationRows(impact)" :key="row.key" class="impactRow">
                    <div class="rowHead">
                      <dt class="rowLabel">{{ row.label }}</dt>
                      <dd class="rowValue">{{ row.value }}</dd>
                    </div>
                    <p v-if="row.hint" class="rowHint">{{ row.hint }}</p>
                  </div>
                </dl>
              </section>

              <section class="impactSection" data-testid="asset-delete-references">
                <h3 class="sectionTitle">引用影响</h3>
                <dl class="impactRows">
                  <div v-for="row in deleteReferenceRows(impact)" :key="row.key" class="impactRow">
                    <div class="rowHead">
                      <dt class="rowLabel">{{ row.label }}</dt>
                      <dd class="rowValue">{{ row.value }}</dd>
                    </div>
                    <p v-if="row.hint" class="rowHint">{{ row.hint }}</p>
                  </div>
                </dl>
                <p class="rowPrivacy">仅展示聚合数量，不包含他人的私有引用内容。</p>
              </section>
            </article>

            <p v-if="noticeText" class="deleteNotice" data-testid="asset-delete-notice">{{ noticeText }}</p>

            <p v-if="actionError" class="deleteInlineError" role="alert" data-testid="asset-delete-error">
              {{ actionError }}
            </p>
          </template>
        </div>

        <footer class="deleteFooter">
          <p v-if="confirmHint" class="deleteHint" role="status" data-testid="asset-delete-hint">{{ confirmHint }}</p>
          <div class="deleteActions">
            <button
              type="button"
              class="deleteCancelButton"
              data-testid="asset-delete-cancel"
              :disabled="busy"
              @click="requestClose">
              取消
            </button>
            <button
              type="button"
              class="deleteConfirmButton"
              data-testid="asset-delete-confirm"
              :disabled="!canConfirm"
              @click="confirmDelete">
              <IconTrash :size="14" aria-hidden="true" />
              {{ busy ? "正在删除…" : confirmLabel }}
            </button>
          </div>
        </footer>
      </section>
    </div>
  </Teleport>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from "vue";
import { IconAlertTriangle, IconLoader2, IconTrash, IconX } from "@tabler/icons-vue";
import { cancelDeleteConfirmation, deleteAsset, preflightDeleteAsset } from "./api";
import { describeAssetError } from "./assetErrors";
import {
  classifyDeleteFailure,
  deleteAssociationRows,
  deleteCanConfirm,
  deleteConfirmHint,
  deleteFailureMessage,
  deleteReferenceRows,
  deleteScopeLabel,
  normalizeDeleteTargets,
  type AssetDeleteImpact,
  type AssetDeleteTargetRef,
} from "./assetDelete";

const props = defineProps<{
  modelValue: boolean;
  assets: AssetDeleteTargetRef[];
}>();

const emit = defineEmits<{
  "update:modelValue": [value: boolean];
  deleted: [ids: string[]];
}>();

const impacts = ref<AssetDeleteImpact[]>([]);
const loading = ref(false);
const busy = ref(false);
const loadError = ref("");
const actionError = ref("");
const now = ref(Date.now());
let seq = 0;
let ticker: ReturnType<typeof setInterval> | null = null;

const pendingTargets = computed(() => normalizeDeleteTargets(props.assets ?? []));

const titleText = computed(() => {
  const count = impacts.value.length || pendingTargets.value.length;
  if (count > 1) return `删除 ${count} 个素材？`;
  const name = impacts.value[0]?.target?.name ?? pendingTargets.value[0]?.name ?? "";
  return name ? `确定删除素材「${name}」？` : "删除素材";
});

const confirmLabel = computed(() => (impacts.value.length > 1 ? `确认删除 ${impacts.value.length} 个素材` : "确认删除"));

const noticeText = computed(() => impacts.value.find(impact => impact.notice)?.notice ?? "");

const confirmHint = computed(() => {
  if (loading.value || busy.value) return busy.value ? "正在删除，请稍候…" : "";
  if (impacts.value.length === 0) return "";
  const hints = impacts.value.map(impact => deleteConfirmHint(impact, false, now.value)).filter(Boolean);
  return hints[0] ?? "";
});

const canConfirm = computed(() => {
  if (loading.value || busy.value || impacts.value.length === 0) return false;
  return impacts.value.every(impact => deleteCanConfirm(impact, false, now.value));
});

function startTicker(): void {
  stopTicker();
  ticker = setInterval(() => {
    now.value = Date.now();
  }, 1000);
}

function stopTicker(): void {
  if (ticker) {
    clearInterval(ticker);
    ticker = null;
  }
}

async function cancelTokens(list: AssetDeleteImpact[]): Promise<void> {
  for (const impact of list) {
    try {
      await cancelDeleteConfirmation(impact.assetId, impact.token);
    } catch {
      // 令牌可能已过期或已被消费：取消失败不影响「取消后保留全部内容」的语义。
    }
  }
}

async function loadFor(ids: string[]): Promise<void> {
  const mySeq = ++seq;
  loading.value = true;
  loadError.value = "";
  const loaded: AssetDeleteImpact[] = [];
  const gone: string[] = [];
  try {
    for (const id of ids) {
      try {
        const impact = await preflightDeleteAsset(id);
        if (mySeq !== seq) {
          void cancelDeleteConfirmation(impact.assetId, impact.token).catch(() => undefined);
          return;
        }
        loaded.push(impact);
      } catch (error) {
        if (mySeq !== seq) return;
        if (classifyDeleteFailure(error) === "gone") {
          gone.push(id);
          continue;
        }
        throw error;
      }
    }
    if (mySeq !== seq) return;
    impacts.value = loaded;
    if (gone.length > 0) emit("deleted", gone);
    if (loaded.length === 0) emit("update:modelValue", false);
  } catch (error) {
    if (mySeq !== seq) return;
    void cancelTokens(loaded);
    impacts.value = [];
    loadError.value = describeAssetError(error, "获取删除影响失败，请重试");
  } finally {
    if (mySeq === seq) loading.value = false;
  }
}

function openDialog(): void {
  now.value = Date.now();
  busy.value = false;
  actionError.value = "";
  loadError.value = "";
  impacts.value = [];
  startTicker();
  const ids = pendingTargets.value.map(target => target.id);
  if (ids.length === 0) {
    loading.value = false;
    loadError.value = "没有可删除的素材";
    return;
  }
  void loadFor(ids);
}

function retryLoad(): void {
  if (loading.value || busy.value) return;
  actionError.value = "";
  const ids = pendingTargets.value.map(target => target.id);
  if (ids.length === 0) return;
  void loadFor(ids);
}

async function reloadImpacts(): Promise<void> {
  const ids = impacts.value.map(impact => impact.assetId);
  if (ids.length === 0) {
    emit("update:modelValue", false);
    return;
  }
  await loadFor(ids);
}

function requestClose(): void {
  if (busy.value) return;
  emit("update:modelValue", false);
}

async function confirmDelete(): Promise<void> {
  if (busy.value || loading.value || impacts.value.length === 0) return;
  now.value = Date.now();
  if (!canConfirm.value) {
    actionError.value = "删除确认已过期或存在阻塞项，正在重新获取影响说明，请确认后再试";
    await reloadImpacts();
    return;
  }
  busy.value = true;
  actionError.value = "";
  const removed: string[] = [];
  let failure: unknown = null;
  try {
    for (const impact of [...impacts.value]) {
      try {
        await deleteAsset(impact.assetId, impact.expectedVersion, impact.token);
        removed.push(impact.assetId);
        impacts.value = impacts.value.filter(item => item.assetId !== impact.assetId);
      } catch (error) {
        if (classifyDeleteFailure(error) === "gone") {
          removed.push(impact.assetId);
          impacts.value = impacts.value.filter(item => item.assetId !== impact.assetId);
          continue;
        }
        failure = error;
        break;
      }
    }
    if (removed.length > 0) emit("deleted", removed);
    if (failure !== null) {
      actionError.value = deleteFailureMessage(failure, "删除失败，请重试");
      await reloadImpacts();
    } else if (impacts.value.length === 0) {
      emit("update:modelValue", false);
    }
  } finally {
    busy.value = false;
  }
}

function onKeydown(event: KeyboardEvent): void {
  if (event.key !== "Escape" || !props.modelValue) return;
  event.preventDefault();
  event.stopImmediatePropagation();
  if (busy.value) return;
  requestClose();
}

watch(
  () => props.modelValue,
  visible => {
    if (visible) {
      openDialog();
      return;
    }
    stopTicker();
    seq += 1;
    const pending = impacts.value;
    impacts.value = [];
    loading.value = false;
    if (!busy.value && pending.length > 0) void cancelTokens(pending);
  },
);

onMounted(() => window.addEventListener("keydown", onKeydown, true));
onBeforeUnmount(() => {
  window.removeEventListener("keydown", onKeydown, true);
  stopTicker();
  seq += 1;
  if (impacts.value.length > 0) void cancelTokens(impacts.value);
});
</script>

<style scoped lang="scss">
.deleteModalMask {
  position: fixed;
  inset: 0;
  z-index: 3450;
  display: flex;
  align-items: center;
  justify-content: center;
  padding: 32px;
}

.deleteModal {
  display: flex;
  flex-direction: column;
  width: min(640px, 100%);
  max-height: calc(100vh - 64px);
  overflow: hidden;
  border-radius: var(--tf-r-card, 20px);
  border: 1px solid var(--tf-line);
  background: var(--tf-glass-elevated, var(--tf-glass-card));
  color: var(--tf-text);
  backdrop-filter: blur(28px) saturate(1.2);
  -webkit-backdrop-filter: blur(28px) saturate(1.2);
}

.deleteHeader {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 16px;
  padding: 20px 22px 12px;
}

.deleteHeading {
  display: flex;
  flex-direction: column;
  gap: 5px;
  min-width: 0;
}

.deleteTitle {
  margin: 0;
  font-size: 17px;
  font-weight: 650;
  letter-spacing: -0.01em;
  color: var(--tf-text);
  overflow-wrap: anywhere;
}

.deleteSubtitle {
  margin: 0;
  font-size: 12.5px;
  line-height: 1.55;
  color: var(--tf-text-2);
}

.deleteClose {
  flex: none;
  width: 32px;
  height: 32px;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  border-radius: 999px;
  border: 1px solid var(--tf-line);
  background: var(--tf-glass-inset);
  color: var(--tf-text-2);
  cursor: pointer;
  transition:
    color var(--tf-dur-fast) var(--tf-ease-standard),
    background-color var(--tf-dur-fast) var(--tf-ease-standard);
}

.deleteClose:hover:not(:disabled) {
  color: var(--tf-text);
  background: var(--tf-glass-card);
}

.deleteClose:disabled {
  opacity: 0.45;
  cursor: not-allowed;
}

.deleteBody {
  display: flex;
  flex-direction: column;
  gap: 14px;
  padding: 4px 22px 16px;
  overflow-y: auto;
  min-height: 0;
}

.deleteLoading {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  margin: 8px 0;
  font-size: 13px;
  color: var(--tf-text-2);
}

.deleteSpin {
  animation: deleteSpin 1s linear infinite;
}

@keyframes deleteSpin {
  to {
    transform: rotate(360deg);
  }
}

.deleteImpact {
  display: flex;
  flex-direction: column;
  gap: 12px;
  padding: 14px;
  border-radius: var(--tf-r-control, 12px);
  border: 1px solid var(--tf-line);
  background: var(--tf-glass-inset);
}

.impactHeader {
  display: flex;
  align-items: center;
  gap: 8px;
  min-width: 0;
}

.scopeBadge {
  flex: none;
  padding: 2px 8px;
  border-radius: 999px;
  border: 1px solid var(--tf-line);
  background: var(--tf-glass-card);
  color: var(--tf-text-2);
  font-size: 11.5px;
  line-height: 1.6;
}

.impactName {
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-size: 14px;
  font-weight: 650;
  color: var(--tf-text);
}

.impactVersion {
  flex: none;
  margin-left: auto;
  font-size: 11.5px;
  color: var(--tf-text-3);
}

.deleteBlocking {
  display: flex;
  flex-direction: column;
  gap: 6px;
  padding: 9px 11px;
  border-radius: 10px;
  border: 1px solid color-mix(in srgb, var(--tf-danger) 36%, transparent);
  background: color-mix(in srgb, var(--tf-danger) 9%, transparent);
}

.blockingLine {
  display: flex;
  align-items: flex-start;
  gap: 6px;
  margin: 0;
  font-size: 12.5px;
  line-height: 1.5;
  color: var(--tf-danger);
}

.impactSection {
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.sectionTitle {
  margin: 0;
  font-size: 12px;
  font-weight: 650;
  letter-spacing: 0.02em;
  color: var(--tf-text-2);
}

.impactRows {
  display: flex;
  flex-direction: column;
  gap: 7px;
  margin: 0;
}

.impactRow {
  display: flex;
  flex-direction: column;
  gap: 2px;
}

.rowHead {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: 12px;
}

.rowLabel {
  margin: 0;
  font-size: 12.5px;
  color: var(--tf-text-2);
}

.rowValue {
  margin: 0;
  font-size: 12.5px;
  font-weight: 600;
  color: var(--tf-text);
  text-align: right;
}

.rowHint {
  margin: 0;
  font-size: 11.5px;
  line-height: 1.5;
  color: var(--tf-text-3);
  overflow-wrap: anywhere;
}

.rowPrivacy {
  margin: 2px 0 0;
  font-size: 11.5px;
  color: var(--tf-text-3);
}

.deleteNotice {
  margin: 0;
  font-size: 12.5px;
  line-height: 1.55;
  color: var(--tf-text-2);
}

.deleteInlineError {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  margin: 0;
  font-size: 12.5px;
  line-height: 1.5;
  color: var(--tf-danger);
  word-break: break-word;
}

.deleteTextButton {
  flex: none;
  padding: 2px 8px;
  border-radius: 999px;
  border: 1px solid var(--tf-line);
  background: var(--tf-glass-inset);
  color: var(--tf-text);
  font-size: 12px;
  cursor: pointer;
}

.deleteFooter {
  display: flex;
  flex-direction: column;
  gap: 8px;
  padding: 14px 22px 18px;
  border-top: 1px solid var(--tf-line);
}

.deleteHint {
  margin: 0;
  font-size: 12px;
  line-height: 1.5;
  color: var(--tf-text-2);
}

.deleteActions {
  display: flex;
  align-items: center;
  justify-content: flex-end;
  gap: 8px;
}

.deleteCancelButton {
  height: 32px;
  padding: 0 14px;
  border-radius: 999px;
  border: 1px solid var(--tf-line);
  background: var(--tf-glass-inset);
  color: var(--tf-text-2);
  font-size: 12.5px;
  cursor: pointer;
  transition:
    color var(--tf-dur-fast) var(--tf-ease-standard),
    background-color var(--tf-dur-fast) var(--tf-ease-standard);
}

.deleteCancelButton:hover:not(:disabled) {
  color: var(--tf-text);
  background: var(--tf-glass-card);
}

.deleteCancelButton:disabled {
  opacity: 0.5;
  cursor: not-allowed;
}

.deleteConfirmButton {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  gap: 6px;
  height: 32px;
  padding: 0 16px;
  border-radius: 999px;
  border: 1px solid color-mix(in srgb, var(--tf-danger) 45%, transparent);
  background: color-mix(in srgb, var(--tf-danger) 16%, transparent);
  color: var(--tf-danger);
  font-size: 12.5px;
  font-weight: 600;
  cursor: pointer;
  transition:
    background-color var(--tf-dur-fast) var(--tf-ease-standard),
    color var(--tf-dur-fast) var(--tf-ease-standard);
}

.deleteConfirmButton:hover:not(:disabled) {
  background: color-mix(in srgb, var(--tf-danger) 26%, transparent);
}

.deleteConfirmButton:disabled {
  opacity: 0.5;
  cursor: not-allowed;
}

.deleteClose:focus-visible,
.deleteCancelButton:focus-visible,
.deleteConfirmButton:focus-visible,
.deleteTextButton:focus-visible {
  outline: 2px solid color-mix(in srgb, var(--tf-accent) 55%, transparent);
  outline-offset: 1px;
}

@media (prefers-reduced-motion: reduce) {
  .deleteClose,
  .deleteCancelButton,
  .deleteConfirmButton {
    transition-duration: 0.01ms !important;
  }

  .deleteSpin {
    animation-duration: 2s !important;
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
