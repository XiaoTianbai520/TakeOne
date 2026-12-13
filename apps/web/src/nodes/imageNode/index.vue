<template>
  <nodeSkeleton
    v-bind="nodeProps"
    :topVisible="node.selected"
    topWidth="max-content"
    :downloadUrl="previewUrl"

    @fullscreen="previewVisible = true"
    :style="{ width: previewUrl && imageWidth ? `${imageWidth + 18}px` : undefined }">
    <template #topActions>
      <el-button
        :icon="IconTransfer"
        :loading="uploading"
        text
        title="替换图片"
        aria-label="替换图片"
        @click.stop="fileInput?.click()">替换图片</el-button>
    </template>
    <div class="imageContent nopan">
      <deletedAsset v-if="outputFile?.assetId && assetStatus === 'deleted'" />
      <img v-else-if="previewUrl" :src="previewUrl" alt="节点图片" draggable="false" @load="resizeImage" @error="ElMessage.error('无法预览该图片')" />
      <input ref="fileInput" class="fileInput" type="file" accept="image/*" aria-label="选择图片" :disabled="uploading" @change="uploadImage" />
      <el-button
        v-if="!outputFile"
        class="uploadButton"
        text
        :loading="uploading"
        title="上传图片"
        aria-label="上传图片"
        @dblclick.stop
        @click="fileInput?.click()">
        <icon-upload v-if="!uploading" :size="48" stroke="1.5" />
      </el-button>
    </div>
  </nodeSkeleton>
  <el-image-viewer
    v-if="previewVisible && previewUrl"
    :urlList="[previewUrl]"
    teleported
    @close="previewVisible = false" />
</template>

<script setup lang="ts">
import deletedAsset from "@/nodes/nodeCore/components/deletedAsset.vue";
import { assetsApi } from "@/lib/assetsApi";
import { assetValue } from "@/lib/canvasMedia";
import { useProjectMedia } from "@/nodes/nodeCore/projectMedia";
import { toolDefinitions } from "./toolDefinitions";
import { computed, nextTick, ref } from "vue";
import { IconPhoto, IconUpload, IconTransfer } from "@tabler/icons-vue";
import { ElButton, ElImageViewer, ElMessage } from "element-plus";
import { nodeSkeleton, nodeTools, useNode, type NodeHandle } from "@/nodes/nodeCore/runtime";

defineOptions({
  inheritAttrs: false,
  icon: IconPhoto,
  handles: [
    { id: "in", type: "target", dataType: "IMAGE", label: "来源图片" },
    { id: "image", type: "source", dataType: "IMAGE", label: "图片输出" },
  ] satisfies NodeHandle[],
});
const { node, nodeProps, outputs, nodeEvent, media, updateNodeInternals } = useNode({
  label: "图片",
});
const projectMedia = useProjectMedia();
const fileInput = ref<HTMLInputElement>();
const uploading = ref(false);
const previewVisible = ref(false);
const imageWidth = ref(0);

const outputFile = computed(() => outputs.value.image?.dataType === "IMAGE" ? outputs.value.image.value : undefined);
const previewUrl = media.useAssetUrl(
  outputFile);

const assetStatus = previewUrl.assetStatus;

nodeEvent.on("save", () => {
  if (uploading.value) throw new Error("图片处理中，请完成后再切换或刷新节点");
});
nodeEvent.on("delete", () => {
  if (uploading.value) throw new Error("图片处理中，请稍后删除节点");
});

nodeTools.register({
  ...toolDefinitions.setImage,
  async execute({ assetId }, { signal }) {
    signal?.throwIfAborted();
    if (uploading.value) throw new Error("图片处理中，请稍后重试");
    uploading.value = true;
    try {
      const item = await assetsApi.get(assetId, signal);
      if (item.projectId !== media.binding.projectId || item.mediaType !== "image" || item.deletedAt) {
        throw new Error("请选择当前项目中的可用图片资产");
      }
      outputs.value.image = { dataType: "IMAGE", value: assetValue(item) };
      return outputs.value.image;
    } finally {
      uploading.value = false;
    }
  },
});

async function resizeImage(event: Event) {
  const image = event.currentTarget as HTMLImageElement;
  if (!image.naturalWidth || !image.naturalHeight) return;
  imageWidth.value = 240 * image.naturalWidth / image.naturalHeight;
  await nextTick();
  updateNodeInternals();
}

async function uploadImage(event: Event) {
  const input = event.target as HTMLInputElement;
  const file = input.files?.[0];
  input.value = "";
  if (!file || uploading.value) return;
  if (!file.type.startsWith("image/")) return void ElMessage.error("请选择图片文件");
  if (!file.size || file.size > 50 * 1024 * 1024) return void ElMessage.error("图片不能为空且不能超过 50 MB");
  uploading.value = true;
  try {
    const value = await projectMedia.upload(media.binding.projectId, file);
    // ACT: 复制节点可能仍引用旧图片，替换输出不删除共享文件。
    outputs.value.image = { dataType: "IMAGE", value };
  } catch (error) {
    showError(error, "图片替换失败");
  } finally {
    uploading.value = false;
  }
}

function showError(error: unknown, fallback: string) {
  const message = (error as { response?: { data?: { message?: string } } })?.response?.data?.message;
  ElMessage.error(message || (error instanceof Error ? error.message : fallback));
}
</script>

<style scoped lang="scss">
.imageContent {
  min-height: 144px;

  img { display: block; width: 100%; }

  .fileInput {
    display: none;
  }

  .uploadButton {
    width: 100%;
    height: 144px;
    padding: 0;
    color: var(--el-text-color-placeholder);

    &:hover {
      color: var(--el-color-primary);
    }
  }
}
</style>
