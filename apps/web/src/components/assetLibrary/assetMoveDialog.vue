<template>
  <Teleport to="body">
    <div v-if="modelValue" class="assetModalMask assetModalScrim" @mousedown.self="cancel">
      <section
        class="assetModal moveDialog assetModalPanel"
        role="dialog"
        aria-modal="true"
        aria-labelledby="assetMoveTitle"
        data-testid="asset-move-dialog">
        <header class="modalHeader">
          <div class="modalHeading">
            <h2 id="assetMoveTitle" class="modalTitle">{{ titleText }}</h2>
            <p class="modalSubtitle">
              {{ subtitleText }}
            </p>
          </div>
          <button type="button" class="modalClose" aria-label="关闭移动窗口" :disabled="busy" @click="cancel">
            <IconX :size="17" aria-hidden="true" />
          </button>
        </header>

        <div class="modalBody moveBody">
          <div class="moveTarget" :title="targetName">
            <span class="moveTargetIcon" aria-hidden="true">
              <component :is="modeIcon" :size="16" />
            </span>
            <span class="moveTargetName">{{ targetName }}</span>
          </div>

          <label class="moveField">
            <span class="moveFieldLabel">目标文件夹</span>
            <select
              v-model="selected"
              class="moveSelect"
              aria-label="目标文件夹"
              data-testid="asset-move-select"
              :disabled="busy">
              <option v-for="option in options" :key="option.id ?? '__root__'" :value="option.id ?? ''">
                {{ option.label }}
              </option>
            </select>
          </label>

          <p v-if="error" class="moveError" role="alert" data-testid="asset-move-error">{{ error }}</p>
        </div>

        <footer class="modalFooter moveFooter">
          <button type="button" class="moveButton" data-testid="asset-move-cancel" :disabled="busy" @click="cancel">
            取消
          </button>
          <liquidButton
            variant="primary"
            shape="pill"
            data-testid="asset-move-confirm"
            :disabled="busy || unchanged"
            @click="confirm">
            <template #icon><IconArrowsMove :size="15" /></template>
            {{ busy ? "移动中…" : "确认移动" }}
          </liquidButton>
        </footer>
      </section>
    </div>
  </Teleport>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from "vue";
import { IconArrowsMove, IconFolder, IconPhoto, IconX } from "@tabler/icons-vue";
import liquidButton from "@/components/ui/liquidButton.vue";
import { isSameMoveTarget, normalizeMoveTarget, type FolderOption } from "./assetFolders";

const props = defineProps<{
  modelValue: boolean;
  mode: "folder" | "asset" | "batch";
  targetName: string;
  options: FolderOption[];
  currentTargetId?: string | null;
  busy?: boolean;
  error?: string;
}>();

const emit = defineEmits<{
  "update:modelValue": [value: boolean];
  confirm: [targetId: string | null];
}>();

const selected = ref("");

const titleText = computed(() => {
  if (props.mode === "folder") return "移动文件夹";
  return props.mode === "batch" ? "批量移动素材" : "移动素材";
});

const subtitleText = computed(() => {
  if (props.mode === "folder") {
    return "选择新的上级文件夹；原文件夹及其下级内容会整体移动，不会复制或改变归属。";
  }
  if (props.mode === "batch") {
    return "选择目标文件夹；所选素材的 ID、内容与归属保持不变，仅调整所在文件夹。单份失败不影响其余素材。";
  }
  return "选择目标文件夹；素材的 ID、内容与归属保持不变，仅调整所在文件夹。";
});

const modeIcon = computed(() => (props.mode === "folder" ? IconFolder : IconPhoto));

const unchanged = computed(() => isSameMoveTarget(props.currentTargetId, normalizeMoveTarget(selected.value)));

function syncSelection(): void {
  const current = normalizeMoveTarget(props.currentTargetId);
  const exists = props.options.some(option => option.id === current);
  selected.value = exists && current ? current : "";
}

watch(
  () => [props.modelValue, props.currentTargetId, props.options] as const,
  () => {
    if (props.modelValue) syncSelection();
  },
  { immediate: true },
);

function cancel(): void {
  if (props.busy) return;
  emit("update:modelValue", false);
}

function confirm(): void {
  if (props.busy || unchanged.value) return;
  emit("confirm", normalizeMoveTarget(selected.value));
}

function onKeydown(event: KeyboardEvent): void {
  if (event.key !== "Escape" || !props.modelValue) return;
  event.preventDefault();
  event.stopImmediatePropagation();
  cancel();
}

onMounted(() => window.addEventListener("keydown", onKeydown, true));
onBeforeUnmount(() => window.removeEventListener("keydown", onKeydown, true));
</script>

<style scoped lang="scss">
.assetModalMask {
  position: fixed;
  inset: 0;
  z-index: 3300;
  display: flex;
  align-items: center;
  justify-content: center;
  padding: 32px;
}

.assetModal {
  display: flex;
  flex-direction: column;
  width: min(460px, 100%);
  overflow: hidden;
  border-radius: var(--tf-r-card, 20px);
  border: 1px solid var(--tf-line);
  background: var(--tf-glass-elevated, var(--tf-glass-card));
  color: var(--tf-text);
  backdrop-filter: blur(28px) saturate(1.2);
  -webkit-backdrop-filter: blur(28px) saturate(1.2);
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
  gap: 5px;
  min-width: 0;
}

.modalTitle {
  margin: 0;
  font-size: 17px;
  font-weight: 650;
  letter-spacing: -0.01em;
  color: var(--tf-text);
}

.modalSubtitle {
  margin: 0;
  font-size: 12.5px;
  line-height: 1.55;
  color: var(--tf-text-2);
}

.modalClose {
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

.modalClose:hover:not(:disabled) {
  color: var(--tf-text);
  background: var(--tf-glass-card);
}

.modalClose:disabled {
  opacity: 0.45;
  cursor: not-allowed;
}

.modalBody {
  display: flex;
  flex-direction: column;
  gap: 14px;
  padding: 4px 22px 16px;
}

.moveTarget {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 9px 12px;
  border-radius: var(--tf-r-control, 12px);
  border: 1px solid var(--tf-line);
  background: var(--tf-glass-inset);
  font-size: 13px;
  font-weight: 600;
  color: var(--tf-text);
}

.moveTargetIcon {
  display: inline-grid;
  place-items: center;
  color: var(--tf-accent);
}

.moveTargetName {
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.moveField {
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.moveFieldLabel {
  font-size: 12.5px;
  color: var(--tf-text-2);
}

.moveSelect {
  width: 100%;
  height: 36px;
  padding: 0 10px;
  border-radius: var(--tf-r-control, 12px);
  border: 1px solid var(--tf-line);
  background: var(--tf-glass-inset);
  color: var(--tf-text);
  font-size: 13px;
  cursor: pointer;
}

.moveSelect:focus-visible {
  outline: 2px solid color-mix(in srgb, var(--tf-accent) 55%, transparent);
  outline-offset: 1px;
}

.moveSelect:disabled {
  opacity: 0.6;
  cursor: not-allowed;
}

.moveSelect option {
  background: var(--tf-panel);
  color: var(--tf-text);
}

.moveError {
  margin: 0;
  font-size: 12.5px;
  line-height: 1.5;
  color: var(--tf-danger);
  word-break: break-word;
}

.modalFooter {
  display: flex;
  align-items: center;
  justify-content: flex-end;
  gap: 8px;
  padding: 14px 22px 18px;
  border-top: 1px solid var(--tf-line);
}

.moveButton {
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

.moveButton:hover:not(:disabled) {
  color: var(--tf-text);
  background: var(--tf-glass-card);
}

.moveButton:disabled {
  opacity: 0.5;
  cursor: not-allowed;
}

@media (prefers-reduced-motion: reduce) {
  .modalClose,
  .moveButton {
    transition-duration: 0.01ms !important;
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
