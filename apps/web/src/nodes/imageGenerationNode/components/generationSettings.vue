<template>
  <el-popover v-model:visible="settingsVisible" trigger="click" placement="top-start" width="min(360px, calc(100vw - 24px))" :disabled="disabled" :showArrow="false" :popperStyle="{ padding: '14px' }">
    <template #reference>
      <el-button class="settingsButton" text size="small" :disabled="disabled" :aria-expanded="settingsVisible" aria-label="图片生成设置">
        <span class="ratioShape" :style="ratioStyle(ratio)" aria-hidden="true" />
        <span>{{ ratio }} · {{ size }} · 1张</span>
        <component :is="settingsVisible ? IconChevronDown : IconChevronUp" :size="14" aria-hidden="true" />
      </el-button>
    </template>
    <div class="generationSettings nodrag nopan nowheel" @pointerdown.stop @mousedown.stop @dblclick.stop @keydown.stop @wheel.stop>
      <div class="sectionLabel">分辨率</div>
      <el-radio-group v-model="size" class="sizeOptions" :disabled="disabled" aria-label="图片分辨率">
        <el-radio-button v-for="item in sizes" :key="item" :value="item">{{ item }}</el-radio-button>
      </el-radio-group>
      <div class="sectionLabel">比例</div>
      <div class="ratioOptions" role="group" aria-label="图片比例">
        <el-button
          v-for="item in ratios"
          :key="item"
          class="ratioButton"
          :disabled="disabled"
          :aria-label="`比例 ${item}`"
          :aria-pressed="ratio === item"
          @click="ratio = item">
          <span class="ratioContent">
            <span class="ratioShape" :style="ratioStyle(item)" aria-hidden="true" />
            <span>{{ item }}</span>
          </span>
        </el-button>
      </div>

      <template v-if="negativePromptEnabled">
        <div class="sectionLabel extraLabel">反向提示词</div>
        <el-input
          v-model="negativePrompt"
          size="small"
          :disabled="disabled"
          placeholder="不希望出现的元素"
          aria-label="反向提示词" />
      </template>

      <template v-if="customParameters && customParameters.length > 0">
        <div class="sectionLabel extraLabel">工作流参数</div>
        <div class="customParamsList">
          <div v-for="param in customParameters" :key="param.name" class="customParamField">
            <span class="customParamLabel">{{ param.label || param.name }}</span>
            <el-input-number
              v-if="param.type === 'integer' || param.type === 'number'"
              size="small"
              :disabled="disabled"
              :modelValue="typeof other[param.name] === 'number' ? (other[param.name] as number) : undefined"
              :step="param.step ?? (param.type === 'integer' ? 1 : 0.5)"
              :precision="param.type === 'integer' ? 0 : undefined"
              :min="param.min"
              :max="param.max"
              :aria-label="param.label || param.name"
              @update:modelValue="(val: number | undefined) => updateCustomParam(param.name, val)" />
            <el-switch
              v-else-if="param.type === 'boolean'"
              size="small"
              :disabled="disabled"
              :modelValue="Boolean(other[param.name])"
              :aria-label="param.label || param.name"
              @update:modelValue="(val: string | number | boolean) => updateCustomParam(param.name, Boolean(val))" />
            <el-select
              v-else-if="param.type === 'select'"
              size="small"
              :teleported="false"
              :disabled="disabled"
              :modelValue="other[param.name] as string"
              :aria-label="param.label || param.name"
              @update:modelValue="(val: string) => updateCustomParam(param.name, val)">
              <el-option v-for="opt in param.options || []" :key="opt" :label="opt" :value="opt" />
            </el-select>
            <el-input
              v-else
              size="small"
              :disabled="disabled"
              :modelValue="String(other[param.name] ?? '')"
              :aria-label="param.label || param.name"
              @update:modelValue="(val: string) => updateCustomParam(param.name, val)" />
          </div>
        </div>
      </template>
    </div>
  </el-popover>
</template>

<script setup lang="ts">
import { ref } from "vue";
import { ElButton, ElInput, ElInputNumber, ElOption, ElPopover, ElRadioButton, ElRadioGroup, ElSelect, ElSwitch } from "element-plus";
import { IconChevronDown, IconChevronUp } from "@tabler/icons-vue";
import type { MediaCustomParameter } from "@/nodes/nodeCore/types";

defineProps<{
  sizes: string[];
  ratios: string[];
  disabled?: boolean;
  negativePromptEnabled?: boolean;
  customParameters?: MediaCustomParameter[];
}>();
const settingsVisible = ref(false);
const size = defineModel<string>("size", { required: true });
const ratio = defineModel<string>("ratio", { required: true });
const negativePrompt = defineModel<string>("negativePrompt", { default: "" });
const other = defineModel<Record<string, unknown>>("other", { default: () => ({}) });

function updateCustomParam(name: string, value: unknown) {
  other.value = { ...other.value, [name]: value };
}

function ratioStyle(value: string) {
  const [width = 1, height = 1] = value.split(":").map(Number);
  return { width: `${16 * Math.min(width / height, 1)}px`, height: `${16 * Math.min(height / width, 1)}px` };
}
</script>

<style scoped lang="scss">
.ratioShape {
  display: inline-block;
  flex-shrink: 0;
  border: 1px solid currentColor;
  border-radius: 2px;
  box-sizing: border-box;
}

.settingsButton {
  flex-shrink: 0;
  height: 32px;
  padding: 0 11px !important;
  border: 1px solid var(--tf-line) !important;
  border-radius: var(--tf-r-pill) !important;
  background: var(--tf-glass-pill-track) !important;
  box-shadow: inset 0 1px 0 var(--tf-specular-ring);
  color: var(--tf-text-2) !important;
  font-size: 12.5px;
  transition:
    background-color var(--tf-dur-fast) ease,
    border-color var(--tf-dur-fast) ease,
    color var(--tf-dur-fast) ease,
    box-shadow var(--tf-dur-fast) ease,
    transform var(--tf-dur-spring) var(--tf-ease-bouncy);

  :deep(> span) { gap: 6px; }

  &:hover:not(.is-disabled) {
    background: var(--tf-glass-pill-active) !important;
    border-color: var(--tf-line-strong) !important;
    color: var(--tf-text) !important;
    transform: translateY(-1px);
  }

  &[aria-expanded="true"] {
    background: var(--tf-glass-pill-active) !important;
    border-color: var(--tf-accent-ring) !important;
    color: var(--tf-text) !important;
    box-shadow: inset 0 1px 0 var(--tf-specular-ring), 0 0 0 3px var(--tf-accent-soft);
  }
}

.generationSettings {
  text-align: left;
  .sectionLabel {
    margin-bottom: 8px;
    color: var(--el-text-color-secondary);
    font-size: 12px;
    font-weight: 500;

    &.extraLabel {
      margin-top: 12px;
    }
  }

  .sizeOptions {
    display: flex;
    gap: 8px;
    margin-bottom: 14px;
    .el-radio-button {
      flex: 1;
      --el-radio-button-checked-bg-color: var(--el-fill-color);
      --el-radio-button-checked-text-color: var(--el-text-color-primary);
      --el-radio-button-checked-border-color: var(--el-text-color-regular);

      :deep(.el-radio-button__inner) {
        width: 100%;
        padding: 8px 12px;
        border: 1px solid var(--el-border-color);
        border-radius: var(--el-border-radius-base);
        box-shadow: none;

        &:hover { color: var(--el-text-color-primary); }
      }

      &.is-active :deep(.el-radio-button__inner) {
        border-color: var(--el-text-color-regular);
      }
    }
  }

  .ratioOptions {
    display: grid;
    grid-template-columns: repeat(5, minmax(0, 1fr));
    gap: 8px;

    .ratioButton {
      height: 60px;
      margin: 0;
      padding: 8px 4px;
      color: var(--el-text-color-secondary);
      --el-button-bg-color: var(--el-fill-color-light);
      --el-button-hover-bg-color: var(--el-fill-color);
      --el-button-hover-text-color: var(--el-text-color-primary);
      --el-button-hover-border-color: var(--el-border-color-darker);

      &[aria-pressed="true"] {
        color: var(--el-text-color-primary);
        border-color: var(--el-text-color-regular);
        background: var(--el-fill-color);
      }

      .ratioContent {
        display: flex;
        flex-direction: column;
        align-items: center;
        gap: 8px;
        font-size: 12px;
      }
    }
  }

  .customParamsList {
    display: flex;
    flex-direction: column;
    gap: 8px;

    .customParamField {
      display: grid;
      grid-template-columns: 96px minmax(0, 1fr);
      align-items: center;
      gap: 8px;

      .customParamLabel {
        font-size: 12px;
        color: var(--el-text-color-regular);
        overflow: hidden;
        text-overflow: ellipsis;
        white-space: nowrap;
      }
    }
  }
}
</style>
