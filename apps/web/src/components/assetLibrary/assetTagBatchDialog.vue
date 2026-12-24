<template>
  <Teleport to="body">
    <div v-if="modelValue" class="assetModalMask assetModalScrim" @mousedown.self="cancel">
      <section
        class="assetModal tagBatchDialog assetModalPanel"
        role="dialog"
        aria-modal="true"
        aria-labelledby="assetTagBatchTitle"
        data-testid="asset-tag-batch-dialog">
        <header class="modalHeader">
          <div class="modalHeading">
            <h2 id="assetTagBatchTitle" class="modalTitle">{{ mode === "add" ? "批量添加标签" : "批量移除标签" }}</h2>
            <p class="modalSubtitle">
              {{
                mode === "add"
                  ? `为所选的 ${count} 个素材追加以下标签；标签会在已有标签基础上合并去重。`
                  : `从所选的 ${count} 个素材移除以下标签；未包含该标签的素材不受影响。`
              }}
              单份素材失败不影响其余素材，结果会逐项列出。
            </p>
          </div>
          <button type="button" class="modalClose" aria-label="关闭标签批量窗口" :disabled="busy" @click="cancel">
            <IconX :size="17" aria-hidden="true" />
          </button>
        </header>

        <div class="modalBody">
          <label class="tagField">
            <span class="tagFieldLabel">标签</span>
            <textarea
              ref="inputEl"
              v-model="raw"
              class="tagTextarea"
              rows="3"
              aria-label="批量标签输入"
              placeholder="输入标签，多个标签用逗号、中文逗号或换行分隔，例如：角色, 场景"
              :disabled="busy"
              @keydown="onInputKeydown"></textarea>
          </label>
          <p class="tagHint">最多 {{ MAX_BATCH_TAGS }} 个标签，单个标签不超过 {{ MAX_BATCH_TAG_LENGTH }} 个字符；前导 # 会自动去掉。</p>

          <div v-if="parsedTags.length" class="tagPreview" aria-label="将应用的标签">
            <span v-for="tag in parsedTags" :key="tag" class="tagPreviewChip">#{{ tag }}</span>
          </div>

          <p v-if="displayError" class="tagError" role="alert" data-testid="asset-tag-batch-error">{{ displayError }}</p>
        </div>

        <footer class="modalFooter">
          <button type="button" class="tagCancel" data-testid="asset-tag-batch-cancel" :disabled="busy" @click="cancel">
            取消
          </button>
          <liquidButton
            variant="primary"
            shape="pill"
            data-testid="asset-tag-batch-confirm"
            :disabled="busy || !canSubmit"
            @click="confirm">
            <template #icon><IconTag :size="15" /></template>
            {{ busy ? "处理中…" : mode === "add" ? `添加到 ${count} 项` : `从 ${count} 项移除` }}
          </liquidButton>
        </footer>
      </section>
    </div>
  </Teleport>
</template>

<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from "vue";
import { IconTag, IconX } from "@tabler/icons-vue";
import liquidButton from "@/components/ui/liquidButton.vue";
import { MAX_BATCH_TAGS, MAX_BATCH_TAG_LENGTH, normalizeBatchTags } from "./assetBatch";

const props = defineProps<{
  modelValue: boolean;
  mode: "add" | "remove";
  count: number;
  busy?: boolean;
  error?: string;
}>();

const emit = defineEmits<{
  "update:modelValue": [value: boolean];
  confirm: [raw: string];
}>();

const raw = ref("");
const inputEl = ref<HTMLTextAreaElement | null>(null);

const parseResult = computed<{ tags: string[]; error: string }>(() => {
  if (!raw.value.trim()) return { tags: [], error: "" };
  try {
    return { tags: normalizeBatchTags(raw.value), error: "" };
  } catch (error) {
    return { tags: [], error: error instanceof Error ? error.message : "标签格式不正确" };
  }
});

const parsedTags = computed(() => parseResult.value.tags);
const displayError = computed(() => props.error || parseResult.value.error);
const canSubmit = computed(() => raw.value.trim().length > 0 && parseResult.value.error === "");

function reset(): void {
  raw.value = "";
  void nextTick(() => {
    if (props.modelValue) inputEl.value?.focus();
  });
}

watch(
  () => props.modelValue,
  open => {
    if (open) reset();
  },
  { immediate: true },
);

function cancel(): void {
  if (props.busy) return;
  emit("update:modelValue", false);
}

function confirm(): void {
  if (props.busy || !canSubmit.value) return;
  emit("confirm", raw.value);
}

function onInputKeydown(event: KeyboardEvent): void {
  if (event.key !== "Enter" || event.shiftKey || event.isComposing) return;
  event.preventDefault();
  confirm();
}

function onWindowKeydown(event: KeyboardEvent): void {
  if (event.key !== "Escape" || !props.modelValue) return;
  event.preventDefault();
  event.stopImmediatePropagation();
  cancel();
}

onMounted(() => window.addEventListener("keydown", onWindowKeydown, true));
onBeforeUnmount(() => window.removeEventListener("keydown", onWindowKeydown, true));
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
  width: min(480px, 100%);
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

  &:hover:not(:disabled) {
    color: var(--tf-text);
    background: var(--tf-glass-card);
  }

  &:disabled {
    opacity: 0.45;
    cursor: not-allowed;
  }
}

.modalBody {
  display: flex;
  flex-direction: column;
  gap: 10px;
  padding: 4px 22px 16px;
}

.tagField {
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.tagFieldLabel {
  font-size: 12px;
  font-weight: 600;
  color: var(--tf-text-2);
}

.tagTextarea {
  width: 100%;
  min-height: 84px;
  padding: 10px 12px;
  border-radius: var(--tf-r-control, 12px);
  border: 1px solid var(--tf-line);
  background: var(--tf-glass-inset);
  color: var(--tf-text);
  font-size: 13px;
  line-height: 1.55;
  resize: vertical;
  transition: border-color var(--tf-dur-fast) var(--tf-ease-standard);

  &::placeholder {
    color: var(--tf-text-3);
  }

  &:focus-visible {
    border-color: color-mix(in srgb, var(--tf-accent) 55%, transparent);
  }

  &:disabled {
    opacity: 0.6;
  }
}

.tagHint {
  margin: 0;
  font-size: 11.5px;
  line-height: 1.5;
  color: var(--tf-text-3);
}

.tagPreview {
  display: flex;
  flex-wrap: wrap;
  gap: 5px;
  max-height: 96px;
  overflow-y: auto;
}

.tagPreviewChip {
  padding: 2px 8px;
  border-radius: 999px;
  border: 1px solid color-mix(in srgb, var(--tf-accent) 34%, var(--tf-line));
  background: var(--tf-accent-soft);
  color: var(--tf-text-2);
  font-size: 11.5px;
  line-height: 1.6;
}

.tagError {
  margin: 0;
  font-size: 12px;
  line-height: 1.5;
  color: var(--tf-danger);
}

.modalFooter {
  display: flex;
  align-items: center;
  justify-content: flex-end;
  gap: 8px;
  padding: 12px 22px 18px;
  border-top: 1px solid var(--tf-line);
}

.tagCancel {
  height: 32px;
  padding: 0 14px;
  border-radius: 999px;
  border: 1px solid var(--tf-line);
  background: var(--tf-glass-card);
  color: var(--tf-text-2);
  font-size: 12.5px;
  cursor: pointer;

  &:hover:not(:disabled) {
    color: var(--tf-text);
  }

  &:disabled {
    opacity: 0.5;
    cursor: not-allowed;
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

/* T6: honor prefers-reduced-motion by disabling transitions/animations. */
@media (prefers-reduced-motion: reduce) {
  *,
  *::before,
  *::after {
    transition: none !important;
    animation: none !important;
  }
}
</style>
