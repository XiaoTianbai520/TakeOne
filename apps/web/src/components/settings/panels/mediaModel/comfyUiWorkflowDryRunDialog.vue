<template>
  <el-dialog
    v-model="visible"
    :title="dialogTitle"
    width="min(660px, calc(100vw - 32px))"
    alignCenter
    appendToBody
    destroyOnClose>
    <div v-if="workflow" class="dryRunBody">
      <div class="dryRunMeta">
        <el-tag size="small" type="info" effect="plain">模型 ID：{{ workflow.modelId }}</el-tag>
        <el-tag size="small" :type="useDraft ? 'warning' : 'success'" effect="plain">
          {{ useDraft ? "试运行当前草稿" : `试运行发布版本 v${workflow.publishedVersionNumber}` }}
        </el-tag>
        <el-tag size="small" type="info" effect="plain">本地算力</el-tag>
      </div>

      <el-alert
        class="costNotice"
        :type="workflow.mediaType === 'video' ? 'warning' : 'info'"
        :title="costNoticeTitle"
        :closable="false"
        showIcon />

      <el-form labelPosition="top" class="dryRunForm" @submit.prevent="runDry">
        <el-form-item label="提示词">
          <el-input
            v-model="prompt"
            type="textarea"
            :rows="3"
            placeholder="输入测试提示词，例如：赛博朋克雨夜街道，电影级光影"
            aria-label="试运行提示词" />
        </el-form-item>

        <el-form-item v-if="negativePromptEnabled" label="反向提示词">
          <el-input
            v-model="negativePrompt"
            placeholder="可选，不希望出现的元素"
            aria-label="试运行反向提示词" />
        </el-form-item>

        <div v-if="workflow.mediaType === 'image'" class="inlineFields">
          <el-form-item label="分辨率档位">
            <el-select v-model="size" class="fullWidth" aria-label="试运行分辨率">
              <el-option v-for="item in imageSizes" :key="item" :label="item" :value="item" />
            </el-select>
          </el-form-item>
          <el-form-item label="画幅比例">
            <el-select v-model="ratio" class="fullWidth" aria-label="试运行比例">
              <el-option v-for="item in imageRatios" :key="item" :label="item" :value="item" />
            </el-select>
          </el-form-item>
        </div>

        <div v-else-if="workflow.mediaType === 'video'" class="inlineFields">
          <el-form-item label="分辨率">
            <el-select v-model="resolution" class="fullWidth" aria-label="试运行视频分辨率">
              <el-option v-for="item in videoResolutions" :key="item" :label="item" :value="item" />
            </el-select>
          </el-form-item>
          <el-form-item label="时长（秒）">
            <el-select v-model="duration" class="fullWidth" aria-label="试运行视频时长">
              <el-option v-for="item in videoDurations" :key="item" :label="`${item} 秒`" :value="item" />
            </el-select>
          </el-form-item>
          <el-form-item label="画幅比例">
            <el-select v-model="ratio" class="fullWidth" aria-label="试运行视频比例">
              <el-option v-for="item in imageRatios" :key="item" :label="item" :value="item" />
            </el-select>
          </el-form-item>
        </div>

        <div v-else-if="workflow.mediaType === 'audio'" class="inlineFields">
          <el-form-item v-if="audioVoiceVisible" label="音色 / 表演指令（可选）">
            <el-select
              v-if="audioVoiceOptions.length > 0"
              v-model="voice"
              class="fullWidth"
              filterable
              clearable
              :allowCreate="allowCustomVoice"
              placeholder="选择预设音色或输入表演指令"
              aria-label="试运行音色">
              <el-option
                v-for="item in audioVoiceOptions"
                :key="item.title"
                :label="item.title"
                :value="item.voice" />
            </el-select>
            <el-input v-else v-model="voice" placeholder="可选音色或表演指令" aria-label="试运行音色" />
          </el-form-item>
          <el-form-item label="音频格式">
            <el-select v-model="audioFormat" class="fullWidth" aria-label="试运行音频格式">
              <el-option v-for="item in audioFormats" :key="item" :label="item" :value="item" />
            </el-select>
          </el-form-item>
        </div>

        <template v-if="enabledReferenceSlots.length > 0">
          <el-divider contentPosition="left">参考素材</el-divider>
          <div class="refUploadSection">
            <el-text v-if="referenceSummaryHint" size="small" type="info">{{ referenceSummaryHint }}</el-text>
            <div v-for="slot in enabledReferenceSlots" :key="slot.key" class="refSlotCard" :data-ref-slot="slot.key">
              <div class="refSlotHeader">
                <div class="refSlotTitle">
                  <span class="refSlotLabel">{{ slot.label }}</span>
                  <el-tag v-if="slot.required" size="small" type="danger" effect="plain">必填</el-tag>
                  <el-text size="small" type="info">{{ slot.hint }}</el-text>
                </div>
                <label class="refUploadTrigger">
                  <input
                    class="refFileInput"
                    type="file"
                    :accept="slot.accept"
                    :multiple="!slot.single"
                    :aria-label="`上传${slot.label}`"
                    @change="(event) => onReferenceFilesSelected(slot.key, event)" />
                  <span class="refUploadButton">
                    <IconFileUpload :size="14" aria-hidden="true" />
                    <span>{{ slot.single && referenceFiles[slot.key].length > 0 ? "替换文件" : "选择文件" }}</span>
                  </span>
                </label>
              </div>

              <div v-if="referenceFiles[slot.key].length > 0" class="refFileList">
                <div v-for="(item, idx) in referenceFiles[slot.key]" :key="item.id" class="refFileItem">
                  <div class="refFileRow">
                    <span class="refFileName" :title="item.name">{{ item.name }}</span>
                    <el-text size="small" type="info" class="numericMeta">{{ formatFileSize(item.size) }}</el-text>
                    <el-button
                      text
                      size="small"
                      type="danger"
                      :icon="IconTrash"
                      :aria-label="`移除${slot.label} ${item.name}`"
                      @click="removeReferenceFile(slot.key, idx)" />
                  </div>
                  <el-input
                    v-if="slot.key === 'audios' && slot.acceptsTranscript"
                    v-model="item.transcript"
                    size="small"
                    placeholder="可选：参考音频转写文本（填写可跳过自动语音识别）"
                    :aria-label="`${item.name} 转写文本`" />
                </div>
              </div>
            </div>
          </div>
        </template>

        <template v-if="customParameters.length > 0">
          <el-divider contentPosition="left">自定义参数</el-divider>
          <div class="customGrid">
            <el-form-item
              v-for="param in customParameters"
              :key="param.name"
              :label="param.label || param.name">
              <el-input-number
                v-if="param.type === 'integer' || param.type === 'number'"
                :modelValue="typeof customValues[param.name] === 'number' ? (customValues[param.name] as number) : undefined"
                :step="param.step ?? (param.type === 'integer' ? 1 : 0.5)"
                :precision="param.type === 'integer' ? 0 : undefined"
                :min="param.min"
                :max="param.max"
                class="fullWidth"
                @update:modelValue="(val: number | undefined) => { customValues[param.name] = val; }" />
              <el-switch
                v-else-if="param.type === 'boolean'"
                :modelValue="Boolean(customValues[param.name])"
                @update:modelValue="(val: string | number | boolean) => { customValues[param.name] = Boolean(val); }" />
              <el-select
                v-else-if="param.type === 'select'"
                :modelValue="customValues[param.name] as string"
                class="fullWidth"
                @update:modelValue="(val: string) => { customValues[param.name] = val; }">
                <el-option v-for="opt in param.options || []" :key="opt" :label="opt" :value="opt" />
              </el-select>
              <el-input
                v-else
                :modelValue="String(customValues[param.name] ?? '')"
                @update:modelValue="(val: string) => { customValues[param.name] = val; }" />
            </el-form-item>
          </div>
        </template>
      </el-form>

      <div v-if="activeTask && running" class="dryRunTaskStatus">
        <div class="statusHeader">
          <el-tag size="small" :type="getComfyUiTaskStatusMeta(activeTask.status).type" effect="light">
            {{ getComfyUiTaskStatusMeta(activeTask.status).label }}
          </el-tag>
          <el-text size="small" type="info" class="numericMeta">{{ activeTask.progress || 0 }}%</el-text>
        </div>
        <el-progress :percentage="Math.max(0, Math.min(100, activeTask.progress || 0))" :strokeWidth="6" :showText="false" />
      </div>

      <el-alert v-if="cancelNotice" class="dryRunAlert" :title="cancelNotice" type="warning" :closable="false" showIcon />
      <el-alert v-if="errorMessage" class="dryRunAlert" :title="errorMessage" type="error" :closable="false" showIcon />

      <div v-if="result" class="dryRunPreview">
        <div class="previewHeader">
          <el-text type="success" size="small">试运行成功（任务 {{ result.promptId || "-" }}）</el-text>
          <el-text type="info" size="small">{{ result.fileName || "" }}</el-text>
        </div>
        <img
          v-if="result.dataUrl && result.mediaType === 'image'"
          class="previewImage"
          :src="result.dataUrl"
          alt="试运行生成预览" />
        <video
          v-else-if="result.dataUrl && result.mediaType === 'video'"
          class="previewImage"
          :src="result.dataUrl"
          controls />
        <audio
          v-else-if="result.dataUrl && result.mediaType === 'audio'"
          class="fullWidth"
          :src="result.dataUrl"
          controls />
        <el-alert
          v-else
          :title="`已生成 ${result.mediaType} 产物（${result.byteSize ?? 0} 字节）`"
          type="success"
          :closable="false" />
      </div>
    </div>

    <template #footer>
      <el-button @click="visible = false">关闭</el-button>
      <el-button v-if="running && activeTask" type="danger" plain :loading="cancelling" @click="cancelDryRun">
        取消试运行
      </el-button>
      <el-button type="primary" :loading="running" @click="runDry">开始试运行</el-button>
    </template>
  </el-dialog>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from "vue";
import { IconFileUpload, IconTrash } from "@tabler/icons-vue";
import { extractApiError } from "./comfyUiApi";
import {
  dryRunComfyUiWorkflow,
  resolveCanvasCustomParamValues,
  validateModelReferencesForCanvas,
  type ComfyUiCustomParameter,
  type ComfyUiDryRunResult,
  type ComfyUiReferenceSlotConfig,
  type ComfyUiReferenceSlotKey,
  type ComfyUiWorkflow,
} from "./comfyUiWorkflowApi";
import {
  cancelComfyUiTask,
  getComfyUiTask,
  getComfyUiTaskStatusMeta,
  isComfyUiTaskActive,
  summarizeCancelFeedback,
  type ComfyUiTaskItem,
} from "./comfyUiTaskApi";

type DryRunReferenceFile = {
  id: string;
  name: string;
  size: number;
  mimeType: string;
  dataUrl: string;
  transcript: string;
};

type ReferenceSlotMeta = {
  key: ComfyUiReferenceSlotKey;
  label: string;
  single: boolean;
  required: boolean;
  accept: string;
  maxBytes: number;
  maxCount: number;
  acceptsTranscript: boolean;
  acceptMimeTypes: string[];
  hint: string;
};

const MAX_IMAGE_BYTES = 20 * 1024 * 1024;
const MAX_MEDIA_BYTES = 100 * 1024 * 1024;

const SLOT_LABELS: Record<ComfyUiReferenceSlotKey, string> = {
  firstFrame: "首帧图片",
  lastFrame: "尾帧图片",
  images: "参考图片",
  videos: "参考视频",
  audios: "参考音频",
};

const SLOT_ORDER: ComfyUiReferenceSlotKey[] = ["firstFrame", "lastFrame", "images", "videos", "audios"];

function createEmptyReferenceFiles(): Record<ComfyUiReferenceSlotKey, DryRunReferenceFile[]> {
  return {
    firstFrame: [],
    lastFrame: [],
    images: [],
    videos: [],
    audios: [],
  };
}

const visible = defineModel<boolean>({ required: true });
const props = defineProps<{
  workflow?: ComfyUiWorkflow;
  useDraft?: boolean;
}>();

const prompt = ref("一只水墨风格的橘猫坐在窗台看雨");
const negativePrompt = ref("");
const size = ref("1K");
const ratio = ref("1:1");
const resolution = ref("480p");
const duration = ref(5);
const voice = ref("");
const audioFormat = ref("wav");
const customValues = ref<Record<string, unknown>>({});
const referenceFiles = ref<Record<ComfyUiReferenceSlotKey, DryRunReferenceFile[]>>(createEmptyReferenceFiles());
const running = ref(false);
const cancelling = ref(false);
const errorMessage = ref("");
const cancelNotice = ref("");
const result = ref<ComfyUiDryRunResult | null>(null);
const activeTask = ref<ComfyUiTaskItem | null>(null);
let pollController: AbortController | null = null;
let fileSeq = 0;

const activeDefinition = computed(() => {
  if (!props.workflow) return null;
  if (props.useDraft && props.workflow.canEdit && props.workflow.draftDefinition) {
    return props.workflow.draftDefinition;
  }
  return props.workflow.publishedDefinition ?? props.workflow.draftDefinition;
});

const dialogTitle = computed(() => (props.workflow ? `试运行工作流：${props.workflow.name}` : "试运行工作流"));
const costNoticeTitle = computed(() =>
  props.workflow?.mediaType === "video"
    ? "高算力消耗提示：试运行将实际提交至 ComfyUI 串行队列并占用实例显存与较长推理时间（本地算力，无平台额外费用；产物仅内存预览，不写入项目）。"
    : "算力与预览说明：试运行将实际提交至 ComfyUI 实例串行队列执行（本地算力，无平台额外费用；产物仅内存预览，不写入项目）。");

const negativePromptEnabled = computed(() => Boolean(activeDefinition.value?.inputs?.negativePrompt?.enabled));
const imageSizes = computed(() =>
  activeDefinition.value?.inputs?.imageSizes?.length
    ? activeDefinition.value.inputs.imageSizes
    : (activeDefinition.value?.inputs?.supportedSizes?.length ? activeDefinition.value.inputs.supportedSizes : ["1K", "2K"]));
const imageRatios = computed(() =>
  activeDefinition.value?.inputs?.supportedRatios?.length
    ? activeDefinition.value.inputs.supportedRatios
    : (activeDefinition.value?.inputs?.imageRatios?.length ? activeDefinition.value.inputs.imageRatios : ["1:1", "16:9"]));
const videoResolutions = computed(() =>
  activeDefinition.value?.inputs?.supportedResolutions?.length ? activeDefinition.value.inputs.supportedResolutions : ["352p", "480p"]);
const videoDurations = computed(() =>
  activeDefinition.value?.inputs?.supportedDurations?.length ? activeDefinition.value.inputs.supportedDurations : [5, 8]);
const audioFormats = computed(() =>
  activeDefinition.value?.inputs?.supportedFormats?.length ? activeDefinition.value.inputs.supportedFormats : ["wav", "mp3", "ogg_opus"]);
const audioVoiceOptions = computed(() => activeDefinition.value?.inputs?.voices ?? []);
const allowCustomVoice = computed(() => activeDefinition.value?.inputs?.allowCustomVoice !== false);
const audioVoiceVisible = computed(() => audioVoiceOptions.value.length > 0 || allowCustomVoice.value);
const customParameters = computed<ComfyUiCustomParameter[]>(() =>
  activeDefinition.value?.inputs?.customParameters ?? []);

const enabledReferenceSlots = computed<ReferenceSlotMeta[]>(() => {
  const refInputs = activeDefinition.value?.inputs?.referenceInputs;
  if (!refInputs) return [];
  const slots: ReferenceSlotMeta[] = [];
  for (const key of SLOT_ORDER) {
    const cfg = refInputs[key] as ComfyUiReferenceSlotConfig | undefined;
    if (!cfg?.enabled) continue;
    const single = key === "firstFrame" || key === "lastFrame";
    const isImage = key === "firstFrame" || key === "lastFrame" || key === "images";
    const acceptMimeTypes = Array.isArray(cfg.acceptMimeTypes)
      ? cfg.acceptMimeTypes.map((m) => m.trim().toLowerCase()).filter(Boolean)
      : [];
    const defaultAccept = isImage ? "image/*" : (key === "videos" ? "video/*" : "audio/*");
    const maxCount = single ? 1 : (typeof cfg.maxCount === "number" && cfg.maxCount > 0 ? cfg.maxCount : 9);
    const minCount = single ? (cfg.required ? 1 : 0) : (typeof cfg.minCount === "number" ? cfg.minCount : (cfg.required ? 1 : 0));
    const parts: string[] = [];
    if (single) {
      parts.push("单文件");
    } else {
      parts.push(minCount > 0 ? `${minCount}–${maxCount} 个` : `最多 ${maxCount} 个`);
    }
    if (typeof cfg.minDurationSec === "number" || typeof cfg.maxDurationSec === "number") {
      const minText = typeof cfg.minDurationSec === "number" ? `${cfg.minDurationSec}s` : "0s";
      const maxText = typeof cfg.maxDurationSec === "number" ? `${cfg.maxDurationSec}s` : "不限";
      parts.push(`时长 ${minText}–${maxText}`);
    }
    if (acceptMimeTypes.length > 0) {
      parts.push(acceptMimeTypes.join(", "));
    }
    slots.push({
      key,
      label: SLOT_LABELS[key],
      single,
      required: Boolean(cfg.required || minCount > 0),
      accept: acceptMimeTypes.length > 0 ? acceptMimeTypes.join(",") : defaultAccept,
      maxBytes: isImage ? MAX_IMAGE_BYTES : MAX_MEDIA_BYTES,
      maxCount,
      acceptsTranscript: Boolean(cfg.acceptsTranscript),
      acceptMimeTypes,
      hint: parts.join(" · "),
    });
  }
  return slots;
});

const referenceSummaryHint = computed(() => {
  const refInputs = activeDefinition.value?.inputs?.referenceInputs;
  if (!refInputs) return "";
  const hints: string[] = [];
  if (refInputs.requireAtLeastOneOf?.length) {
    const names = refInputs.requireAtLeastOneOf.map((k) => SLOT_LABELS[k] ?? k).join(" / ");
    hints.push(`至少提供以下之一：${names}`);
  }
  if (typeof refInputs.maxTotalCount === "number" && refInputs.maxTotalCount > 0) {
    hints.push(`全部参考素材总计不超过 ${refInputs.maxTotalCount} 个`);
  }
  return hints.join("；");
});

function stopDryPoll() {
  pollController?.abort();
  pollController = null;
}

onBeforeUnmount(() => {
  stopDryPoll();
});

watch(
  [visible, () => props.workflow?.id, () => props.useDraft],
  ([open]) => {
    if (!open) {
      stopDryPoll();
      running.value = false;
      return;
    }
    if (!props.workflow) return;
    errorMessage.value = "";
    cancelNotice.value = "";
    result.value = null;
    activeTask.value = null;
    referenceFiles.value = createEmptyReferenceFiles();
    negativePrompt.value = activeDefinition.value?.inputs?.negativePrompt?.default ?? "";
    size.value = imageSizes.value[0] ?? "1K";
    ratio.value = imageRatios.value[0] ?? "1:1";
    resolution.value = videoResolutions.value[0] ?? "480p";
    duration.value = videoDurations.value[0] ?? 5;
    voice.value = "";
    audioFormat.value = audioFormats.value[0] ?? "wav";
    customValues.value = resolveCanvasCustomParamValues(customParameters.value, {});
  },
  { immediate: true },
);

function readFileAsDataUrl(file: File): Promise<string> {
  return new Promise((resolve, reject) => {
    const reader = new FileReader();
    reader.onload = () => {
      if (typeof reader.result === "string") {
        resolve(reader.result);
      } else {
        reject(new Error("读取参考素材失败"));
      }
    };
    reader.onerror = () => reject(new Error("读取参考素材失败"));
    reader.readAsDataURL(file);
  });
}

function isMimeAccepted(fileMime: string, slot: ReferenceSlotMeta): boolean {
  if (!slot.acceptMimeTypes.length) return true;
  const normalized = fileMime.trim().toLowerCase();
  if (!normalized) return true;
  if (slot.acceptMimeTypes.includes(normalized)) return true;
  if (normalized === "audio/x-wav" && slot.acceptMimeTypes.includes("audio/wav")) return true;
  if (normalized === "audio/wav" && slot.acceptMimeTypes.includes("audio/x-wav")) return true;
  return false;
}

async function onReferenceFilesSelected(slotKey: ComfyUiReferenceSlotKey, event: Event) {
  const input = event.target as HTMLInputElement;
  const selected = Array.from(input.files ?? []);
  input.value = "";
  if (selected.length === 0) return;

  const slot = enabledReferenceSlots.value.find((item) => item.key === slotKey);
  if (!slot) return;
  errorMessage.value = "";

  const current = slot.single ? [] : [...referenceFiles.value[slotKey]];
  for (const file of selected) {
    if (file.size <= 0) {
      errorMessage.value = `${slot.label}「${file.name}」文件内容为空`;
      return;
    }
    if (file.size > slot.maxBytes) {
      const limitMb = Math.round(slot.maxBytes / (1024 * 1024));
      errorMessage.value = `${slot.label}「${file.name}」超过体积上限（最大 ${limitMb} MB）`;
      return;
    }
    if (!isMimeAccepted(file.type, slot)) {
      errorMessage.value = `${slot.label}「${file.name}」格式（${file.type}）不受当前工作流允许`;
      return;
    }
    if (current.length >= slot.maxCount) {
      errorMessage.value = `${slot.label}最多支持 ${slot.maxCount} 个文件`;
      return;
    }
    try {
      const dataUrl = await readFileAsDataUrl(file);
      current.push({
        id: `ref-${++fileSeq}`,
        name: file.name,
        size: file.size,
        mimeType: file.type || "",
        dataUrl,
        transcript: "",
      });
    } catch {
      errorMessage.value = `读取${slot.label}「${file.name}」失败`;
      return;
    }
  }
  referenceFiles.value = {
    ...referenceFiles.value,
    [slotKey]: current,
  };
}

function removeReferenceFile(slotKey: ComfyUiReferenceSlotKey, index: number) {
  const next = [...referenceFiles.value[slotKey]];
  next.splice(index, 1);
  referenceFiles.value = {
    ...referenceFiles.value,
    [slotKey]: next,
  };
}

function formatFileSize(bytes: number): string {
  if (bytes < 1024) return `${bytes} B`;
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`;
  return `${(bytes / (1024 * 1024)).toFixed(1)} MB`;
}

function sleepWithAbort(ms: number, signal: AbortSignal): Promise<void> {
  return new Promise<void>((resolve) => {
    if (signal.aborted) {
      resolve();
      return;
    }
    const onAbort = () => {
      clearTimeout(timer);
      resolve();
    };
    const timer = setTimeout(() => {
      signal.removeEventListener("abort", onAbort);
      resolve();
    }, ms);
    signal.addEventListener("abort", onAbort, { once: true });
  });
}

async function runDry() {
  if (!props.workflow || running.value) return;
  errorMessage.value = "";
  cancelNotice.value = "";

  const refInputs = activeDefinition.value?.inputs?.referenceInputs;
  if (refInputs) {
    const validationErr = validateModelReferencesForCanvas(refInputs, {
      firstFrame: referenceFiles.value.firstFrame.length,
      lastFrame: referenceFiles.value.lastFrame.length,
      images: referenceFiles.value.images.length,
      videos: referenceFiles.value.videos.length,
      audios: referenceFiles.value.audios.length,
    });
    if (validationErr) {
      errorMessage.value = validationErr;
      return;
    }
  }

  stopDryPoll();
  running.value = true;
  result.value = null;
  activeTask.value = null;
  const controller = new AbortController();
  pollController = controller;
  try {
    const payload: Record<string, unknown> = {
      prompt: prompt.value,
      useDraft: Boolean(props.useDraft && props.workflow.canEdit),
      async: true,
      other: { ...customValues.value },
    };
    if (negativePromptEnabled.value && negativePrompt.value.trim()) {
      payload.negativePrompt = negativePrompt.value;
    }
    if (props.workflow.mediaType === "image") {
      payload.size = size.value;
      payload.ratio = ratio.value;
    } else if (props.workflow.mediaType === "video") {
      payload.resolution = resolution.value;
      payload.duration = duration.value;
      payload.ratio = ratio.value;
    } else if (props.workflow.mediaType === "audio") {
      payload.format = audioFormat.value;
      if (audioVoiceVisible.value && voice.value.trim()) {
        payload.voice = voice.value.trim();
      }
    }

    if (referenceFiles.value.firstFrame[0]) {
      payload.firstFrame = {
        dataUrl: referenceFiles.value.firstFrame[0].dataUrl,
        ...(referenceFiles.value.firstFrame[0].mimeType ? { mimeType: referenceFiles.value.firstFrame[0].mimeType } : {}),
      };
    }
    if (referenceFiles.value.lastFrame[0]) {
      payload.lastFrame = {
        dataUrl: referenceFiles.value.lastFrame[0].dataUrl,
        ...(referenceFiles.value.lastFrame[0].mimeType ? { mimeType: referenceFiles.value.lastFrame[0].mimeType } : {}),
      };
    }
    if (referenceFiles.value.images.length > 0) {
      payload.images = referenceFiles.value.images.map((item) => ({
        dataUrl: item.dataUrl,
        ...(item.mimeType ? { mimeType: item.mimeType } : {}),
      }));
    }
    if (referenceFiles.value.videos.length > 0) {
      payload.videos = referenceFiles.value.videos.map((item) => ({
        dataUrl: item.dataUrl,
        ...(item.mimeType ? { mimeType: item.mimeType } : {}),
      }));
    }
    if (referenceFiles.value.audios.length > 0) {
      payload.audios = referenceFiles.value.audios.map((item) => ({
        dataUrl: item.dataUrl,
        ...(item.mimeType ? { mimeType: item.mimeType } : {}),
        ...(item.transcript.trim() ? { text: item.transcript.trim() } : {}),
      }));
    }

    const submitted = await dryRunComfyUiWorkflow(props.workflow.id, payload) as ComfyUiDryRunResult & {
      taskId?: string;
      task?: ComfyUiTaskItem;
    };
    if (!submitted.taskId) {
      result.value = submitted;
      return;
    }
    activeTask.value = submitted.task ?? null;
    while (!controller.signal.aborted) {
      const task = await getComfyUiTask(submitted.taskId);
      activeTask.value = task;
      if (task.cancelState === "uncertain" && task.cancelMessage) {
        cancelNotice.value = task.cancelMessage;
      }
      if (!isComfyUiTaskActive(task.status)) {
        if (task.status === "completed") {
          const preview = task.previewResult;
          result.value = {
            workflowId: task.workflowId || props.workflow.id,
            instanceId: task.comfyuiInstanceId || props.workflow.instanceId,
            modelId: task.modelId,
            mediaType: task.mediaType,
            usedDraft: Boolean(props.useDraft && props.workflow.canEdit),
            versionNumber: task.workflowVersionNumber ?? 0,
            promptId: preview?.promptId || task.externalTaskId || undefined,
            mimeType: preview?.mimeType,
            fileName: preview?.fileName,
            dataUrl: preview?.dataUrl,
            byteSize: preview?.byteSize,
          };
        } else if (task.status === "cancelled") {
          cancelNotice.value = task.cancelMessage || "试运行任务已取消";
        } else {
          errorMessage.value = task.errorMessage || "试运行失败";
        }
        return;
      }
      await sleepWithAbort(350, controller.signal);
    }
  } catch (error) {
    if (!controller.signal.aborted) {
      errorMessage.value = extractApiError(error, "试运行失败");
    }
  } finally {
    if (pollController === controller) {
      pollController = null;
    }
    running.value = false;
  }
}

async function cancelDryRun() {
  if (!activeTask.value || cancelling.value) return;
  cancelling.value = true;
  try {
    const updated = await cancelComfyUiTask(activeTask.value.id);
    activeTask.value = updated;
    const feedback = summarizeCancelFeedback(updated);
    if (updated.status === "cancelled") {
      cancelNotice.value = feedback.message;
      stopDryPoll();
      running.value = false;
    } else {
      cancelNotice.value = feedback.message;
    }
  } catch (error) {
    errorMessage.value = extractApiError(error, "取消试运行失败");
  } finally {
    cancelling.value = false;
  }
}
</script>

<style scoped lang="scss">
.dryRunBody {
  display: flex;
  flex-direction: column;
  gap: 12px;
  max-height: 70vh;
  overflow-y: auto;
  padding-right: 4px;

  .dryRunMeta {
    display: flex;
    flex-wrap: wrap;
    gap: 8px;
  }

  .costNotice {
    flex-shrink: 0;
  }

  .inlineFields,
  .customGrid {
    display: grid;
    grid-template-columns: repeat(2, minmax(0, 1fr));
    gap: 12px;
  }

  .fullWidth {
    width: 100%;
  }

  .refUploadSection {
    display: flex;
    flex-direction: column;
    gap: 10px;
    margin-bottom: 12px;

    .refSlotCard {
      display: flex;
      flex-direction: column;
      gap: 8px;
      padding: 10px 12px;
      border: 1px solid var(--el-border-color-lighter);
      border-radius: var(--el-border-radius-base);
      background: var(--el-fill-color-blank);

      .refSlotHeader {
        display: flex;
        align-items: center;
        justify-content: space-between;
        gap: 10px;
        flex-wrap: wrap;

        .refSlotTitle {
          display: flex;
          align-items: center;
          flex-wrap: wrap;
          gap: 6px;

          .refSlotLabel {
            font-size: 13px;
            font-weight: 500;
            color: var(--el-text-color-primary);
          }
        }

        .refUploadTrigger {
          position: relative;
          display: inline-flex;
          cursor: pointer;

          .refFileInput {
            position: absolute;
            width: 1px;
            height: 1px;
            opacity: 0;
            pointer-events: none;
          }

          .refUploadButton {
            display: inline-flex;
            align-items: center;
            gap: 4px;
            padding: 4px 10px;
            font-size: 12px;
            color: var(--el-text-color-regular);
            border: 1px solid var(--el-border-color);
            border-radius: var(--el-border-radius-small);
            background: var(--el-fill-color-light);

            &:hover {
              color: var(--el-color-primary);
              border-color: var(--el-color-primary-light-5);
            }
          }
        }
      }

      .refFileList {
        display: flex;
        flex-direction: column;
        gap: 6px;

        .refFileItem {
          display: flex;
          flex-direction: column;
          gap: 6px;
          padding: 6px 8px;
          border-radius: var(--el-border-radius-small);
          background: var(--el-fill-color-lighter);

          .refFileRow {
            display: flex;
            align-items: center;
            gap: 8px;

            .refFileName {
              flex: 1;
              min-width: 0;
              overflow: hidden;
              text-overflow: ellipsis;
              white-space: nowrap;
              font-size: 12px;
              color: var(--el-text-color-primary);
            }
          }
        }
      }
    }
  }

  .dryRunTaskStatus {
    display: flex;
    flex-direction: column;
    gap: 8px;
    padding: 10px 12px;
    border: 1px solid var(--el-border-color-lighter);
    border-radius: var(--el-border-radius-base);

    .statusHeader {
      display: flex;
      align-items: center;
      justify-content: space-between;
      gap: 8px;
    }
  }

  .numericMeta {
    font-variant-numeric: tabular-nums;
  }

  .dryRunPreview {
    display: flex;
    flex-direction: column;
    gap: 8px;
    padding: 12px;
    border: 1px solid var(--el-border-color-lighter);
    border-radius: var(--el-border-radius-base);
    background: var(--el-fill-color-blank);

    .previewHeader {
      display: flex;
      align-items: center;
      justify-content: space-between;
      gap: 8px;
    }

    .previewImage {
      max-width: 100%;
      max-height: 280px;
      object-fit: contain;
      border-radius: var(--el-border-radius-small);
    }
  }
}
</style>
