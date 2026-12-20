<template>
  <div class="modelPickerWrap el-select modelSelect">
    <el-popover
      v-model:visible="open"
      role="listbox"
      trigger="click"
      placement="top-start"
      :width="292"
      :disabled="disabled"
      :showArrow="false"
      popperClass="modelPickerPopper"
      @beforeEnter="handleBeforeOpen">
      <template #reference>
        <button
          ref="triggerRef"
          type="button"
          class="modelPickerTrigger"
          :class="{ open, placeholder: !displayLabel, unavailable: Boolean(unavailableLabel) }"
          :disabled="disabled"
          :title="displayLabel || placeholder"
          :aria-label="ariaLabel"
          aria-haspopup="listbox"
          :aria-controls="open ? listboxId : undefined"
          :aria-expanded="open"
          @pointerdown.stop
          @mousedown.stop>
          <icon-loader2 v-if="loading" class="loadingSpinner" :size="13" aria-hidden="true" />
          <span v-else class="categoryDot" :class="`type-${category}`" aria-hidden="true" />
          <span class="modelName">{{ displayLabel || placeholder }}</span>
          <icon-chevron-down class="chevronIcon" :size="13" aria-hidden="true" />
        </button>
      </template>
      <div
        class="modelPickerPopover nodrag nopan nowheel"
        @pointerdown.stop
        @mousedown.stop
        @dblclick.stop
        @keydown.stop
        @wheel.stop>
        <div v-if="showSearch" class="modelSearchBar">
          <icon-search class="searchIcon" :size="14" aria-hidden="true" />
          <input
            ref="searchInput"
            v-model="keyword"
            type="text"
            class="searchInput"
            placeholder="搜索模型或供应商..."
            aria-label="搜索模型" />
        </div>
        <div
          :id="listboxId"
          ref="listRef"
          class="modelList"
          role="listbox"
          :aria-label="ariaLabel"
          @keydown="onListKeydown">
          <div v-if="unavailableLabel && !normalizedKeyword" class="modelItem disabled" role="option" aria-disabled="true" aria-selected="true">
            <span class="itemLabel">{{ unavailableLabel }}</span>
          </div>
          <template v-if="filteredGroups.length">
            <div v-for="group in filteredGroups" :key="group.id" class="modelGroup">
              <div class="groupTitle">{{ group.label }}</div>
              <button
                v-for="item in group.models"
                :key="`${item.providerId}:${item.modelId}`"
                type="button"
                class="modelItem"
                role="option"
                :class="{ active: isSelected(item) }"
                :aria-selected="isSelected(item)"
                @click="selectModel(item)">
                <span class="itemLabel">{{ item.label }}</span>
                <icon-check v-if="isSelected(item)" class="checkIcon" :size="14" aria-hidden="true" />
              </button>
            </div>
          </template>
          <div v-else class="emptyState">
            {{ loading ? "正在加载模型…" : normalizedKeyword ? "未找到匹配的模型" : noDataText }}
          </div>
        </div>
      </div>
    </el-popover>
  </div>
</template>

<script lang="ts">
export interface ModelPickerItem {
  providerId: string;
  modelId: string;
  label: string;
}

export interface ModelPickerGroup {
  id: string;
  label: string;
  models: ModelPickerItem[];
}

export function modelKey(item: Pick<ModelPickerItem, "providerId" | "modelId">) {
  return JSON.stringify([item.providerId, item.modelId]);
}
</script>

<script setup lang="ts">
import { computed, nextTick, ref, useId, watch } from "vue";
import { ElPopover } from "element-plus";
import { IconCheck, IconChevronDown, IconLoader2, IconSearch } from "@tabler/icons-vue";

const props = withDefaults(
  defineProps<{
    modelValue: string;
    groups: ModelPickerGroup[];
    category: "text" | "image" | "video" | "audio";
    placeholder?: string;
    ariaLabel?: string;
    noDataText?: string;
    loading?: boolean;
    disabled?: boolean;
    unavailableLabel?: string;
  }>(),
  {
    placeholder: "选择模型",
    ariaLabel: "生成模型",
    noDataText: "请先在设置中添加模型",
    loading: false,
    disabled: false,
    unavailableLabel: "",
  }
);

const emit = defineEmits<{
  "update:modelValue": [value: string];
  open: [];
}>();

const open = ref(false);
const keyword = ref("");
const triggerRef = ref<HTMLButtonElement>();
const searchInput = ref<HTMLInputElement>();
const listRef = ref<HTMLElement>();
const listboxId = `model-picker-list-${useId()}`;

const totalModelCount = computed(() => props.groups.reduce((sum, group) => sum + group.models.length, 0));
const showSearch = computed(() => totalModelCount.value > 6);
const normalizedKeyword = computed(() => keyword.value.trim().toLowerCase());

const selectedItem = computed(() => {
  for (const group of props.groups) {
    for (const item of group.models) {
      if (modelKey(item) === props.modelValue) {
        return item;
      }
    }
  }
  return undefined;
});

const displayLabel = computed(() => selectedItem.value?.label || props.unavailableLabel || "");

const filteredGroups = computed(() => {
  const q = normalizedKeyword.value;
  if (!q) return props.groups;
  return props.groups
    .map((group) => {
      if (group.label.toLowerCase().includes(q)) return group;
      const matched = group.models.filter(
        (item) => item.label.toLowerCase().includes(q) || item.modelId.toLowerCase().includes(q)
      );
      return matched.length ? { ...group, models: matched } : null;
    })
    .filter((group): group is ModelPickerGroup => group !== null);
});

watch(open, async (visible) => {
  if (!visible) {
    keyword.value = "";
    return;
  }
  if (showSearch.value) {
    await nextTick();
    searchInput.value?.focus();
  }
});

function handleBeforeOpen() {
  emit("open");
}

function isSelected(item: ModelPickerItem) {
  return modelKey(item) === props.modelValue;
}

function selectModel(item: ModelPickerItem) {
  emit("update:modelValue", modelKey(item));
  open.value = false;
  void nextTick(() => triggerRef.value?.focus());
}

function onListKeydown(event: KeyboardEvent) {
  if (event.key === "Escape") {
    event.preventDefault();
    open.value = false;
    void nextTick(() => triggerRef.value?.focus());
    return;
  }
  if (!["ArrowDown", "ArrowUp", "Home", "End"].includes(event.key)) return;
  const items = Array.from(listRef.value?.querySelectorAll<HTMLButtonElement>("button.modelItem:not(:disabled)") ?? []);
  if (!items.length) return;
  event.preventDefault();
  const currentIndex = items.indexOf(document.activeElement as HTMLButtonElement);
  let nextIndex = 0;
  if (event.key === "ArrowDown") nextIndex = currentIndex < 0 ? 0 : (currentIndex + 1) % items.length;
  else if (event.key === "ArrowUp") nextIndex = currentIndex <= 0 ? items.length - 1 : currentIndex - 1;
  else if (event.key === "Home") nextIndex = 0;
  else if (event.key === "End") nextIndex = items.length - 1;
  items[nextIndex]?.focus();
}
</script>

<style lang="scss" scoped>
.modelPickerWrap.el-select {
  display: inline-flex;
  align-items: center;
  width: auto;
  flex: 0 1 auto;
  min-width: 0;
  max-width: 228px;
}

.modelPickerTrigger {
  display: inline-flex;
  align-items: center;
  gap: 7px;
  height: 32px;
  max-width: 100%;
  padding: 0 11px 0 10px;
  border: 1px solid var(--tf-line);
  border-radius: var(--tf-r-pill);
  background: var(--tf-glass-pill-track);
  box-shadow: inset 0 1px 0 var(--tf-specular-ring);
  color: var(--tf-text);
  font-size: 12.5px;
  font-weight: 500;
  line-height: 1;
  cursor: pointer;
  user-select: none;
  transition:
    background-color var(--tf-dur-fast) ease,
    border-color var(--tf-dur-fast) ease,
    color var(--tf-dur-fast) ease,
    box-shadow var(--tf-dur-fast) ease,
    transform var(--tf-dur-spring) var(--tf-ease-bouncy);

  &:hover:not(:disabled) {
    background: var(--tf-glass-pill-active);
    border-color: var(--tf-line-strong);
    transform: translateY(-1px);
  }

  &:active:not(:disabled) {
    transform: scale(0.97);
    transition-duration: 90ms;
  }

  &:focus-visible {
    outline: 2px solid var(--tf-accent);
    outline-offset: 2px;
  }

  &.open {
    background: var(--tf-glass-pill-active);
    border-color: var(--tf-accent-ring);
    box-shadow: inset 0 1px 0 var(--tf-specular-ring), 0 0 0 3px var(--tf-accent-soft);

    .chevronIcon {
      transform: rotate(180deg);
      color: var(--tf-text);
    }
  }

  &.placeholder {
    color: var(--tf-text-2);
  }

  &.unavailable {
    border-color: color-mix(in srgb, var(--tf-warning) 45%, transparent);
    color: var(--tf-warning);
  }

  &:disabled {
    opacity: 0.5;
    cursor: not-allowed;
  }

  .categoryDot {
    width: 7px;
    height: 7px;
    flex-shrink: 0;
    border-radius: 50%;

    &.type-text { background: var(--tf-type-text); }
    &.type-image { background: var(--tf-type-image); }
    &.type-video { background: var(--tf-type-video); }
    &.type-audio { background: var(--tf-type-audio); }
  }

  .loadingSpinner {
    flex-shrink: 0;
    color: var(--tf-accent);
    animation: modelPickerSpin 1s linear infinite;
  }

  .modelName {
    min-width: 0;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }

  .chevronIcon {
    flex-shrink: 0;
    color: var(--tf-text-3);
    transition: transform var(--tf-dur-base) var(--tf-ease-bouncy), color var(--tf-dur-fast) ease;
  }
}

.modelPickerPopover {
  display: flex;
  flex-direction: column;
  gap: 8px;

  .modelSearchBar {
    display: flex;
    align-items: center;
    gap: 6px;
    height: 32px;
    padding: 0 10px;
    border: 1px solid var(--tf-line-soft);
    border-radius: var(--tf-r-control);
    background: var(--tf-glass-inset);
    transition: border-color var(--tf-dur-fast) ease, box-shadow var(--tf-dur-fast) ease;

    &:focus-within {
      border-color: var(--tf-accent-ring);
      box-shadow: 0 0 0 2px var(--tf-accent-soft);
    }

    .searchIcon {
      flex-shrink: 0;
      color: var(--tf-text-3);
    }

    .searchInput {
      flex: 1;
      min-width: 0;
      border: 0;
      outline: none;
      background: transparent;
      color: var(--tf-text);
      font-size: 12.5px;

      &::placeholder {
        color: var(--tf-text-3);
      }
    }
  }

  .modelList {
    max-height: 264px;
    padding: 2px;
    overflow-y: auto;
    display: flex;
    flex-direction: column;
    gap: 6px;
  }

  .modelGroup {
    display: flex;
    flex-direction: column;
    gap: 2px;

    .groupTitle {
      padding: 4px 8px 2px;
      color: var(--tf-text-3);
      font-size: 11px;
      font-weight: 600;
      letter-spacing: 0.02em;
    }
  }

  .modelItem {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 8px;
    width: 100%;
    padding: 7px 10px;
    border: 0;
    border-radius: var(--tf-r-control);
    background: transparent;
    color: var(--tf-text-2);
    font-size: 12.5px;
    text-align: left;
    cursor: pointer;
    transition: background-color var(--tf-dur-fast) ease, color var(--tf-dur-fast) ease;

    .itemLabel {
      flex: 1;
      min-width: 0;
      overflow: hidden;
      text-overflow: ellipsis;
      white-space: nowrap;
    }

    .checkIcon {
      flex-shrink: 0;
      color: var(--tf-accent);
    }

    &:hover:not(.disabled) {
      background: var(--tf-glass-pill-active);
      color: var(--tf-text);
    }

    &:focus-visible {
      outline: 2px solid var(--tf-accent);
      outline-offset: 2px;
    }

    &.active {
      background: var(--tf-accent-soft);
      color: var(--tf-text);
      font-weight: 500;
    }

    &.disabled {
      color: var(--tf-warning);
      opacity: 0.8;
      cursor: not-allowed;
    }
  }

  .emptyState {
    padding: 18px 10px;
    color: var(--tf-text-3);
    font-size: 12px;
    text-align: center;
  }
}

:global(.el-popper.modelPickerPopper) {
  padding: 8px !important;
  border: 1px solid var(--tf-line) !important;
  border-radius: var(--tf-r-card) !important;
  background: var(--tf-glass-elevated) !important;
  backdrop-filter: var(--tf-blur-popover);
  -webkit-backdrop-filter: var(--tf-blur-popover);
  box-shadow: inset 0 1px 0 var(--tf-specular-top), var(--tf-shadow-float) !important;
}

@keyframes modelPickerSpin {
  to {
    transform: rotate(360deg);
  }
}
</style>
