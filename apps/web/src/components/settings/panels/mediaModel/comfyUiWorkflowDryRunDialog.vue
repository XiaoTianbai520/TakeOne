<template>
  <el-dialog
    v-model="visible"
    :title="dialogTitle"
    width="min(620px, calc(100vw - 32px))"
    alignCenter
    appendToBody
    destroyOnClose>
    <div v-if="workflow" class="dryRunBody">
      <div class="dryRunMeta">
        <el-tag size="small" type="info" effect="plain">模型 ID：{{ workflow.modelId }}</el-tag>
        <el-tag size="small" :type="useDraft ? 'warning' : 'success'" effect="plain">
          {{ useDraft ? "试运行当前草稿" : `试运行发布版本 v${workflow.publishedVersionNumber}` }}
        </el-tag>
      </div>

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
          <el-form-item label="音色 / 表演指令（可选）">
            <el-input v-model="voice" placeholder="可选音色或表演指令" aria-label="试运行音色" />
          </el-form-item>
          <el-form-item label="音频格式">
            <el-select v-model="audioFormat" class="fullWidth" aria-label="试运行音频格式">
              <el-option v-for="item in audioFormats" :key="item" :label="item" :value="item" />
            </el-select>
          </el-form-item>
        </div>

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
                :step="param.type === 'integer' ? 1 : 0.5"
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
import { extractApiError } from "./comfyUiApi";
import {
  dryRunComfyUiWorkflow,
  resolveCanvasCustomParamValues,
  type ComfyUiCustomParameter,
  type ComfyUiDryRunResult,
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
const running = ref(false);
const cancelling = ref(false);
const errorMessage = ref("");
const cancelNotice = ref("");
const result = ref<ComfyUiDryRunResult | null>(null);
const activeTask = ref<ComfyUiTaskItem | null>(null);
let pollController: AbortController | null = null;

const activeDefinition = computed(() => {
  if (!props.workflow) return null;
  if (props.useDraft && props.workflow.canEdit && props.workflow.draftDefinition) {
    return props.workflow.draftDefinition;
  }
  return props.workflow.publishedDefinition ?? props.workflow.draftDefinition;
});

const dialogTitle = computed(() => (props.workflow ? `试运行工作流：${props.workflow.name}` : "试运行工作流"));
const negativePromptEnabled = computed(() => Boolean(activeDefinition.value?.inputs?.negativePrompt?.enabled));
const imageSizes = computed(() =>
  activeDefinition.value?.inputs?.imageSizes?.length ? activeDefinition.value.inputs.imageSizes : ["1K", "2K"]);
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
const customParameters = computed<ComfyUiCustomParameter[]>(() =>
  activeDefinition.value?.inputs?.customParameters ?? []);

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

async function runDry() {
  if (!props.workflow || running.value) return;
  stopDryPoll();
  running.value = true;
  errorMessage.value = "";
  cancelNotice.value = "";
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
      if (voice.value.trim()) {
        payload.voice = voice.value.trim();
      }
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
      await new Promise<void>((resolve) => {
        const timer = setTimeout(resolve, 350);
        controller.signal.addEventListener("abort", () => {
          clearTimeout(timer);
          resolve();
        }, { once: true });
      });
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

  .dryRunMeta {
    display: flex;
    flex-wrap: wrap;
    gap: 8px;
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

    .numericMeta {
      font-variant-numeric: tabular-nums;
    }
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
