<template>
  <el-popover v-model:visible="settingsVisible" trigger="click" placement="top-start" width="min(380px, calc(100vw - 24px))" :disabled="disabled" :showArrow="false" :popperStyle="{ padding: '16px' }">
    <template #reference>
      <el-button class="settingsButton" text size="small" :disabled="disabled" :aria-expanded="settingsVisible" aria-label="音频生成设置">
        <icon-adjustments-horizontal :size="15" aria-hidden="true" />
        <span>{{ languageLabel }} · {{ sampleRate / 1000 }}k · {{ format }}</span>
        <component :is="settingsVisible ? IconChevronDown : IconChevronUp" :size="14" aria-hidden="true" />
      </el-button>
    </template>
    <div class="generationSettings nodrag nopan nowheel" @pointerdown.stop @mousedown.stop @dblclick.stop @keydown.stop @wheel.stop>
      <div class="settingsHeader">
        <icon-adjustments-horizontal :size="17" aria-hidden="true" />
        <span>音频参数</span>
      </div>
      <div class="settingsFields">
        <div v-if="voices.length || allowCustomVoice" class="settingField">
          <span class="fieldLabel">音色/指令</span>
          <el-select
            v-if="voices.length"
            v-model="voice"
            clearable
            filterable
            :allowCreate="allowCustomVoice"
            :teleported="false"
            :disabled="disabled"
            placeholder="选择预设或输入表演指令"
            aria-label="合成音色">
            <el-option v-for="item in voices" :key="item.voice" :value="item.voice" :label="item.title" />
          </el-select>
          <el-input
            v-else
            v-model="voice"
            size="small"
            clearable
            :disabled="disabled"
            placeholder="可选音色描述或表演指令"
            aria-label="合成音色" />
        </div>
        <div v-if="acceptsAudioTranscript" class="settingField">
          <span class="fieldLabel">参考转写</span>
          <el-input
            v-model="referenceAudioTranscript"
            size="small"
            clearable
            :disabled="disabled"
            placeholder="可选，留空时由模型自动识别参考音频文本"
            aria-label="参考音频转写文本" />
        </div>
        <div class="settingField">
          <span class="fieldLabel">语种</span>
          <el-segmented v-model="language" :options="activeLanguages" :disabled="disabled" block aria-label="音频语种" />
        </div>
        <div class="settingField">
          <span class="fieldLabel">采样率</span>
          <el-segmented v-model="sampleRate" :options="activeSampleRates" :disabled="disabled" block aria-label="音频采样率" />
        </div>
        <div class="settingField">
          <span class="fieldLabel">输出格式</span>
          <el-segmented v-model="format" :options="activeFormats" :disabled="disabled" block aria-label="音频输出格式" />
        </div>

        <template v-if="customParameters && customParameters.length > 0">
          <div class="customSectionTitle">工作流参数</div>
          <div v-for="param in customParameters" :key="param.name" class="settingField">
            <span class="fieldLabel">{{ param.label || param.name }}</span>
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
              :disabled="disabled"
              :teleported="false"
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
        </template>
      </div>
      <div class="settingsSummary">{{ languageLabel }} · {{ sampleRate / 1000 }} kHz · {{ formatLabels[format] ?? format }}</div>
    </div>
  </el-popover>
</template>

<script setup lang="ts">
import { computed, ref } from "vue";
import { ElButton, ElInput, ElInputNumber, ElPopover, ElSegmented, ElSelect, ElOption, ElSwitch } from "element-plus";
import { IconAdjustmentsHorizontal, IconChevronDown, IconChevronUp } from "@tabler/icons-vue";
import type { MediaCustomParameter } from "@/nodes/nodeCore/types";
import { languageOptions, sampleRateOptions, formatOptions } from "../audioSettings";

const props = defineProps<{
  disabled?: boolean;
  voices: { title: string; voice: string }[];
  allowCustomVoice?: boolean;
  acceptsAudioTranscript?: boolean;
  supportedFormats?: string[];
  supportedSampleRates?: number[];
  supportedLanguages?: string[];
  customParameters?: MediaCustomParameter[];
}>();
const voice = defineModel<string>("voice", { required: true });
const settingsVisible = ref(false);
const language = defineModel<string>("language", { required: true });
const sampleRate = defineModel<number>("sampleRate", { required: true });
const format = defineModel<string>("format", { required: true });
const referenceAudioTranscript = defineModel<string>("referenceAudioTranscript", { default: "" });
const other = defineModel<Record<string, unknown>>("other", { default: () => ({}) });

const formatLabels: Record<string, string> = { wav: "WAV", mp3: "MP3", pcm: "PCM", ogg_opus: "Ogg Opus", flac: "FLAC" };
const activeLanguages = computed(() => {
  if (!props.supportedLanguages?.length) return languageOptions;
  return props.supportedLanguages.map((value) => languageOptions.find((o) => o.value === value) ?? { label: value, value });
});
const activeSampleRates = computed(() =>
  (props.supportedSampleRates?.length ? props.supportedSampleRates : sampleRateOptions).map(value => ({ label: `${value / 1000}k`, value })));
const activeFormats = computed(() =>
  (props.supportedFormats?.length ? props.supportedFormats : formatOptions).map(value => ({ label: value === "ogg_opus" ? "Opus" : (formatLabels[value] ?? value), value })));
const languageLabel = computed(() => activeLanguages.value.find(item => item.value === language.value)?.label ?? language.value);

function updateCustomParam(name: string, value: unknown) {
  other.value = { ...other.value, [name]: value };
}
</script>

<style scoped lang="scss">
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

  .settingsHeader {
    display: flex;
    align-items: center;
    gap: 8px;
    padding-bottom: 12px;
    margin-bottom: 14px;
    border-bottom: 1px solid var(--el-border-color-lighter);
    color: var(--el-text-color-primary);
    font-size: 13px;
    font-weight: 600;
  }

  .settingsFields {
    display: flex;
    flex-direction: column;
    gap: 12px;

    .customSectionTitle {
      margin-top: 4px;
      padding-top: 8px;
      border-top: 1px solid var(--el-border-color-lighter);
      color: var(--el-text-color-secondary);
      font-size: 12px;
      font-weight: 500;
    }

    .settingField {
      display: flex;
      align-items: center;
      gap: 12px;

      .fieldLabel {
        flex: 0 0 68px;
        color: var(--el-text-color-secondary);
        font-size: 12px;
        overflow: hidden;
        text-overflow: ellipsis;
        white-space: nowrap;
      }

      .el-segmented {
        flex: 1;
        min-width: 0;
        --el-border-radius-base: 8px;
        --el-segmented-item-selected-bg-color: var(--el-fill-color-darker);
        --el-segmented-item-selected-color: var(--el-text-color-primary);

        :deep(.el-segmented__item) { min-width: 0; padding: 0 6px; }
        :deep(.el-segmented__item-label) { font-size: 12px; }
      }
    }
  }

  .settingsSummary {
    margin-top: 14px;
    color: var(--el-text-color-placeholder);
    font-size: 11px;
    line-height: 18px;
    text-align: right;
  }
}
</style>
