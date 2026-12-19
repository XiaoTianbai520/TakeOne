<template>
  <nodeSkeleton
    v-bind="nodeProps"
    v-model:bottomVisible="node.selected"
    :topVisible="node.selected"
    topWidth="max-content"
    :downloadUrl="previewUrl"
    :downloadName="outputFile?.url.split(/[\\/]/).at(-1)"
    @fullscreen="previewVisible = true"
    :bottomWidth="660"
    :style="{ width: previewUrl && imageWidth ? `${imageWidth + 18}px` : undefined }">
    <template #topActions>
      <mediaHistory mediaType="image" :current="outputFile" :disabled="generating || deleting || uploading" @select="outputs.image = { dataType: 'IMAGE', value: $event }" />
      <el-button :icon="IconTransfer" :loading="uploading" :disabled="generating || deleting" text title="替换图片" aria-label="替换图片" @click.stop="fileInput?.click()">替换图片</el-button>
      <input ref="fileInput" type="file" accept="image/*" hidden aria-label="选择替换图片" :disabled="generating || deleting || uploading" @change="replaceOutput" />
    </template>
    <div
      v-loading="generating || uploading"
      :element-loading-text="taskStatusText || undefined"
      class="imageContent nopan"
      :aria-busy="generating || uploading">
      <img v-if="previewUrl" :src="previewUrl" alt="生成图片" draggable="false" @load="resizeImage" @error="showNodeError('无法预览该图片', '图片预览失败')" />
      <div v-else class="imageEmpty" role="img" aria-label="暂无生成图片">
        <icon-photo-ai :size="48" stroke="1.25" aria-hidden="true" />
      </div>
    </div>
    <template #bottom>
      <el-card class="promptCard" shadow="never" :bodyStyle="{ padding: '14px 16px 12px' }">
        <referenceItem
          v-if="refList.length"
          v-model="refList"
          @preview="setReferencePreview"
          @remove="removeReference" />
        <promptInput v-model="data.promptModel" v-model:text="data.prompt" :references="referenceMentions" expandable />
        <div class="promptFooter">
          <el-select
            :modelValue="selectedModelKey"
            class="modelSelect"
            filterable
            :loading="modelsLoading"
            :disabled="generating || deleting"
            placeholder="选择模型"
            aria-label="生成模型"
            noDataText="请先在设置中添加图片模型"
            placement="top-start"
            @update:modelValue="(val: string) => (data.model = val)"
            @visibleChange="(visible: boolean) => visible && loadModels().catch((error) => showNodeError(error, '模型读取失败'))">
            <template #prefix><icon-sparkles :size="17" /></template>
            <el-option-group v-for="provider in modelGroups" :key="provider.id" :label="provider.label">
              <el-option
                v-for="item in provider.models"
                :key="item.modelId"
                :label="item.label"
                :value="JSON.stringify([item.providerId, item.modelId])" />
            </el-option-group>
            <el-option
              v-if="unavailableSavedModel"
              :label="`暂不可用：${unavailableSavedModel.modelId}`"
              :value="data.model"
              disabled />
          </el-select>
          <el-tooltip v-if="modelStatusNotice" :content="modelStatusNotice" placement="top">
            <el-tag size="small" type="warning" effect="light">状态异常</el-tag>
          </el-tooltip>
          <generationSettings
            v-model:size="data.size"
            v-model:ratio="data.ratio"
            v-model:negativePrompt="data.negativePrompt"
            v-model:other="data.other"
            :sizes="sizeOptions"
            :ratios="ratioOptions"
            :negativePromptEnabled="selectedModel?.negativePromptEnabled === true"
            :customParameters="selectedModel?.customParameters"
            :disabled="generating || deleting || !selectedModel" />
          <div class="generationActions">
            <mediaPrice v-if="priceInput" :input="{ ...priceInput, mediaType: 'image' }" :supported="selectedModel?.supportsPrice === true" />
            <el-button
              class="sendButton"
              :icon="generating ? IconPlayerStop : IconArrowUp"
              :disabled="deleting || uploading || (!generating && ((!generationPrompt && selectedModel?.promptRequired !== false) || !selectedModel))"
              :title="generating ? '停止生成' : '生成图片'"
              :aria-label="generating ? '停止生成' : '生成图片'"
              @click="generating ? void mediaTask.cancel() : startGeneration().catch((error) => showNodeError(error, '图片生成失败'))" />
          </div>
        </div>
      </el-card>
    </template>
  </nodeSkeleton>
  <el-image-viewer
    v-if="previewVisible && previewUrl"
    :urlList="[previewUrl]"
    teleported
    @close="previewVisible = false" />
</template>

<script setup lang="ts">
import { toolDefinitions } from "./toolDefinitions";
import { computed, nextTick, onMounted, onScopeDispose, ref, watch } from "vue";
import { ElButton, ElCard, ElSelect, ElOption, ElOptionGroup, ElLoading, ElImageViewer, ElMessage, ElTag, ElTooltip } from "element-plus";
import { IconPhotoAi, IconSparkles, IconArrowUp, IconPlayerStop, IconTransfer } from "@tabler/icons-vue";
import { nodeSkeleton, nodeTools, useNode, type NodeMediaModel, type NodeImageRequest, type NodeHandle } from "@/nodes/nodeCore/runtime";
import { groupNodeModels } from "@/nodes/nodeCore/groupNodeModels";
import { showNodeError } from "@/nodes/nodeCore/showNodeError";
import { useNodeGeneration } from "@/nodes/nodeCore/useNodeGeneration";
import { useMediaNodeTask } from "@/nodes/nodeCore/useMediaNodeTask";
import { useNodeReferences } from "@/nodes/nodeCore/useNodeReferences";
import {
  parseCanvasModelSelection,
  resolveCanvasCustomParamValues,
  validateModelReferencesForCanvas,
} from "@/components/settings/panels/mediaModel/comfyUiWorkflowApi";
import {
  findCanvasMediaModel,
  resolveCanvasModelSelectValue,
} from "@/components/settings/panels/mediaModel/comfyUiPresetMigrationApi";
import promptInput from "@/nodes/nodeCore/components/promptInput.vue";
import referenceItem from "@/nodes/nodeCore/components/referenceItem.vue";
import mediaHistory from "@/nodes/nodeCore/components/mediaHistory.vue";
import mediaPrice from "@/nodes/nodeCore/components/mediaPrice.vue";
import generationSettings from "./components/generationSettings.vue";

defineOptions({
  inheritAttrs: false,
  icon: IconPhotoAi,
  handles: [
    { id: "in", type: "target", dataType: ["IMAGE", "STRING"], label: "图片、文本输入" },
    { id: "image", type: "source", dataType: "IMAGE", label: "图片输出" },
  ] satisfies NodeHandle[],
});
const vLoading = ElLoading.directive;
const { id, node, nodeProps, nodeEvent, outputs, files, ai, updateNodeInternals } = useNode({
  label: "图片生成",
});
type PromptModel = NonNullable<InstanceType<typeof promptInput>["$props"]["modelValue"]>;
const data = computed(() => node.data as {
  prompt: string;
  promptModel: PromptModel;
  model: string;
  size: string;
  ratio: string;
  negativePrompt: string;
  other: Record<string, unknown>;
});
data.value.prompt ??= "";
data.value.promptModel ??= [];
data.value.model ??= "";
data.value.size ??= "";
data.value.ratio ??= "16:9";
data.value.negativePrompt ??= "";
data.value.other ??= {};
const { refList, referenceMentions, setReferencePreview, removeReference } = useNodeReferences();
const models = ref<NodeMediaModel[]>([]);
const modelsLoading = ref(false);
const uploading = ref(false);
const fileInput = ref<HTMLInputElement>();
let disposed = false;
const deleting = ref(false);
const previewVisible = ref(false);
const imageWidth = ref(0);
const mediaTask = useMediaNodeTask({
  mediaType: "image",
  nodeId: id,
  getWorkspaceDirectory: async () => (await files.getWorkspaceFiles().list()).directory,
  onResult: ([result]) => {
    if (!result) return;
    outputs.value.image = { dataType: "IMAGE", value: { url: result.path, mimeType: result.mimeType } };
  },
  onNotice: (message) => ElMessage.warning(message),
});
const { taskStatusText } = mediaTask;
const generationState = useNodeGeneration(outputs, () => {
  void mediaTask.cancel();
});
const { generating } = generationState;
let generation: Promise<void> | undefined;
let modelsRequest: Promise<void> | undefined;
const selectedModel = computed(() => findCanvasMediaModel(models.value, data.value.model));
const selectedModelKey = computed(() => resolveCanvasModelSelectValue(models.value, data.value.model));
const unavailableSavedModel = computed(() => {
  if (selectedModel.value || !data.value.model) return null;
  return parseCanvasModelSelection(data.value.model);
});
const modelStatusNotice = computed(() => {
  if (unavailableSavedModel.value) {
    return `模型「${unavailableSavedModel.value.modelId}」当前不可用（实例离线、已停用或工作流未启用），已保留原画布选择`;
  }
  const status = selectedModel.value?.instanceStatus;
  if (status && status !== "reachable") {
    return selectedModel.value?.instanceStatusMessage || `ComfyUI 实例当前状态异常（${status}），已保留所选模型`;
  }
  return "";
});
const sizeOptions = computed(() => (selectedModel.value?.imageSizes?.length ? selectedModel.value.imageSizes : ["2K"]));
const ratioOptions = computed(() => (selectedModel.value?.imageRatios?.length ? selectedModel.value.imageRatios : ["16:9"]));
watch(
  selectedModel,
  (choice) => {
    if (!choice) return;
    // ACT: 现有分辨率使用 K 单位；出现其他单位时再统一换算，未知名称排在数值选项之后。
    if (!sizeOptions.value.includes(data.value.size)) data.value.size = sizeOptions.value.toSorted((left, right) =>
      (Number.parseFloat(left) || Infinity) - (Number.parseFloat(right) || Infinity)
    )[0]!;
    if (!ratioOptions.value.includes(data.value.ratio)) data.value.ratio = ratioOptions.value.includes("16:9") ? "16:9" : ratioOptions.value[0]!;
    if (choice.customParameters?.length) {
      data.value.other = resolveCanvasCustomParamValues(choice.customParameters, data.value.other);
    }
  },
  { flush: "sync" }
);
const modelGroups = computed(() => groupNodeModels(models.value));
const generationPrompt = computed(() =>
  [
    data.value.prompt.trim(),
    ...refList.value.flatMap((item, index) => (item.dataType === "STRING" && item.value?.trim() ? [`参考 ${index + 1}：\n${item.value.trim()}`] : [])),
  ]
    .filter(Boolean)
    .join("\n\n")
);
const generationInput = computed<Omit<NodeImageRequest, "directory"> | undefined>(() => {
  const choice = selectedModel.value;
  if (!choice) return;
  const references = refList.value;
  const input: Omit<NodeImageRequest, "directory"> = {
    providerId: choice.providerId,
    modelId: choice.modelId,
    prompt: generationPrompt.value,
    size: data.value.size,
    ratio: data.value.ratio,
    outputDirectory: `assets/${id}`,
    images: references.flatMap(item => item.dataType === "IMAGE" && item.value ? [{ path: item.value.url, mimeType: item.value.mimeType }] : []),
  };
  if (choice.negativePromptEnabled && data.value.negativePrompt?.trim()) {
    input.negativePrompt = data.value.negativePrompt.trim();
  }
  if (choice.customParameters?.length && data.value.other && Object.keys(data.value.other).length > 0) {
    input.other = { ...data.value.other };
  }
  return input;
});
const priceInput = generationInput;
const outputFile = computed(() => outputs.value.image?.dataType === "IMAGE" ? outputs.value.image.value : undefined);
const previewUrl = files.useFileUrl(
  outputFile,
  (error) => showNodeError(error, "图片读取失败")
);

onMounted(() => {
  window.addEventListener("toonflow:plugin-installed", refreshProviderModels);
  window.addEventListener("toonflow:provider-config-changed", refreshProviderModels);
  void loadModels().catch(error => { if (!disposed) showNodeError(error, "模型读取失败"); });
  void mediaTask.reconnect((fn) => {
    generation = generationState.run(fn).catch((error) => showNodeError(error, "图片生成失败"));
    return generation;
  });
});
onScopeDispose(() => {
  disposed = true;
  window.removeEventListener("toonflow:plugin-installed", refreshProviderModels);
  window.removeEventListener("toonflow:provider-config-changed", refreshProviderModels);
  // 刷新或切换项目时仅停止本地轮询，不取消后端正在执行的任务
  mediaTask.detach();
});

async function refreshProviderModels(event: Event) {
  if (event.type === "toonflow:plugin-installed" && (event as CustomEvent<{ type?: string }>).detail?.type !== "provider") return;
  try {
    await generation;
    if (!disposed && !deleting.value) await loadModels();
  } catch (error) {
    if (!disposed) showNodeError(error, "模型读取失败");
  }
}

async function replaceOutput(event: Event) {
  const input = event.target as HTMLInputElement;
  const file = input.files?.[0];
  input.value = "";
  if (!file || generating.value || deleting.value || uploading.value || disposed) return;
  if (!file.type.startsWith("image/")) return void showNodeError("请选择图片文件", "图片替换失败");
  if (!file.size || file.size > 100 * 1024 * 1024) return void showNodeError("图片不能为空且不能超过 100 MB", "图片替换失败");
  uploading.value = true;
  try {
    const workspace = files.getWorkspaceFiles();
    const url = await files.uploadFile(file);
    if (disposed) {
      await workspace.remove(url);
      return;
    }
    // ACT: 保留历史输出文件，避免破坏撤销记录和复制节点的引用。
    outputs.value.image = { dataType: "IMAGE", value: { url, mimeType: file.type } };
  } catch (error) {
    showNodeError(error, "图片替换失败");
  } finally {
    uploading.value = false;
  }
}

function loadModels() {
  if (modelsRequest) return modelsRequest;
  modelsLoading.value = true;
  modelsRequest = ai.getMediaModels().then((items) => {
    if (disposed || generating.value || deleting.value) return;
    models.value = items.filter((item) => item.type === "image");
    // ACT: 只给空配置选默认模型，保留暂时不可用的旧选择及其参数。
    if (!data.value.model) {
      const first = models.value[0];
      data.value.model = first ? JSON.stringify([first.providerId, first.modelId]) : "";
    }
  }).finally(() => {
    modelsLoading.value = false;
    modelsRequest = undefined;
  });
  return modelsRequest;
}

async function startGeneration() {
  const input = generationInput.value;
  if (generating.value) throw new Error("图片正在生成，请等待完成");
  if (uploading.value) throw new Error("图片正在替换，请等待完成");
  if (deleting.value) throw new Error("节点正在删除");
  if (!generationPrompt.value && selectedModel.value?.promptRequired !== false) throw new Error("请输入生成提示词");
  const references = refList.value;
  if (references.some(item => item.value === undefined)) throw new Error("引用节点暂无内容，请先补充引用内容");
  if (!input) throw new Error("请先选择图片模型");
  const refError = validateModelReferencesForCanvas(selectedModel.value?.referenceInputs, {
    images: input.images?.length ?? 0,
  });
  if (refError) throw new Error(refError);
  const workspace = files.getWorkspaceFiles();
  // ACT: 通过统一异步任务端点提交，支持排队进度、显式取消与刷新/切项目重连恢复。
  generation = generationState.run(async () => {
    const { directory } = await workspace.list();
    await mediaTask.execute(input, directory);
  }).catch((error) => showNodeError(error, "图片生成失败"));
  return { status: "generating" };
}

nodeEvent.on("save", (reason) => {
  if (reason === "reload" && (generating.value || uploading.value || deleting.value)) throw new Error("图片处理中，请完成后再刷新节点");
});
nodeEvent.on("delete", async () => {
  if (uploading.value) throw new Error("图片处理中，请稍后删除节点");
  deleting.value = true;
  await mediaTask.cancel();
  try {
    await generation;
    await files.removeNodeFiles();
  } finally {
    deleting.value = false;
  }
});

async function resizeImage(event: Event) {
  const image = event.currentTarget as HTMLImageElement;
  if (!image.naturalWidth || !image.naturalHeight) return;
  imageWidth.value = (240 * image.naturalWidth) / image.naturalHeight;
  await nextTick();
  updateNodeInternals();
}

function getConfig() {
  return {
    config: {
      providerId: selectedModel.value?.providerId ?? "",
      modelId: selectedModel.value?.modelId ?? "",
      size: data.value.size,
      ratio: data.value.ratio,
      negativePrompt: data.value.negativePrompt,
      other: data.value.other,
    },
    models: models.value,
  };
}

nodeTools.register({
    ...toolDefinitions.getConfig,
  async execute(_args, { signal }) {
    signal?.throwIfAborted();
    await loadModels();
    signal?.throwIfAborted();
    return getConfig();
  },
});

nodeTools.register({
    ...toolDefinitions.setConfig,
  async execute(args, { signal }) {
    signal?.throwIfAborted();
    if (generating.value || deleting.value) throw new Error("节点正在生成或删除，请稍后修改配置");
    await loadModels();
    signal?.throwIfAborted();
    if (generating.value || deleting.value) throw new Error("节点正在生成或删除，请稍后修改配置");
    const choice = args.modelId === undefined ? selectedModel.value
      : findCanvasMediaModel(models.value, JSON.stringify([args.providerId, args.modelId]));
    if (!choice) throw new Error("请选择 getConfig 返回的有效图片模型");
    const sizes = choice.imageSizes?.length ? choice.imageSizes : ["2K"];
    const ratios = choice.imageRatios?.length ? choice.imageRatios : ["16:9"];
    if (args.size !== undefined && !sizes.includes(args.size)) throw new Error(`当前模型不支持分辨率 ${args.size}，可选：${sizes.join("、")}`);
    if (args.ratio !== undefined && !ratios.includes(args.ratio)) throw new Error(`当前模型不支持比例 ${args.ratio}，可选：${ratios.join("、")}`);
    data.value.model = JSON.stringify([choice.providerId, choice.modelId]);
    if (args.size !== undefined) data.value.size = args.size;
    if (args.ratio !== undefined) data.value.ratio = args.ratio;
    if (args.negativePrompt !== undefined) data.value.negativePrompt = args.negativePrompt;
    if (args.other !== undefined) data.value.other = { ...data.value.other, ...args.other };
    return getConfig();
  },
});

nodeTools.register({
    ...toolDefinitions.setPrompt,
  execute({ prompt: value }) {
    if (deleting.value) throw new Error("节点正在删除，请稍后修改");
    data.value.prompt = value;
    data.value.promptModel = value.split("\n").map((text) => [{ type: "Write", text }]);
    return { prompt: value };
  },
});

nodeTools.register({
    ...toolDefinitions.generateImage,
  execute(_args, { signal }) {
    signal?.throwIfAborted();
    return startGeneration();
  },
});
</script>

<style scoped lang="scss">
.imageContent {
  position: relative;
  display: grid;
  place-items: center;
  min-height: 144px;
  overflow: hidden;
  border-radius: var(--el-border-radius-base);

  img { display: block; width: 100%; }

  .imageEmpty {
    display: grid;
    place-items: center;
    min-height: 144px;
    color: var(--el-text-color-placeholder);
  }

  :deep(.el-loading-mask) {
    pointer-events: none;
  }

}

.promptCard {
  .promptFooter {
    display: flex;
    align-items: center;
    justify-content: flex-start;
    gap: 12px;

    .modelSelect {
      width: 190px;
      min-width: 0;

      &:deep(.el-select__wrapper) {
        gap: 6px;
        padding: 0;
        box-shadow: none;
        background: transparent;
      }
    }


    .generationActions {
      display: flex;
      align-items: center;
      gap: 8px;
      margin-left: auto;

      .sendButton {
        width: 32px;
        height: 32px;
        margin-left: 0;
        padding: 0;
        --el-button-bg-color: var(--el-text-color-primary);
        --el-button-border-color: transparent;
        --el-button-text-color: var(--el-bg-color);
        --el-button-hover-bg-color: var(--el-text-color-regular);
        --el-button-hover-border-color: transparent;
        --el-button-hover-text-color: var(--el-bg-color);
      }
    }
  }
}
</style>
