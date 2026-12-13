<template>
  <el-button :icon="IconHistory" :disabled="disabled" text title="历史记录" aria-label="历史记录" @click.stop="visible = true">历史记录</el-button>
  <el-dialog v-model="visible" :title="`${mediaType === 'image' ? '图片' : mediaType === 'audio' ? '音频' : '视频'}历史记录`" width="min(760px, calc(100vw - 32px))" appendToBody destroyOnClose>
    <div class="mediaHistory nodrag nopan nowheel" @pointerdown.stop @mousedown.stop @dblclick.stop @keydown.stop>
      <el-empty v-if="!items.length" description="暂无历史记录" />
      <template v-else>
        <div class="historyContent">
          <div class="historyList" aria-label="历史资产">
            <button
              v-for="item in pageItems"
              :key="identity(item)"
              type="button"
              class="historyItem"
              :class="{ selected: selected && identity(selected) === identity(item) }"
              :aria-pressed="selected?.assetId === identity(item)"
              :title="itemLabel(item)"
              @click="selected = item">
              <span class="fileName">{{ itemLabel(item) }}</span>
              <span v-if="current && identity(item) === identity(current)" class="currentLabel">当前结果</span>
            </button>
          </div>
          <div class="historyPreview" v-loading="!!selected && !previewReady && !previewError && (assetStatus === 'checking' || assetStatus === 'available')">
            <deletedAsset v-if="selected?.assetId && assetStatus === 'deleted'" />
            <el-alert v-else-if="selected?.assetId && assetStatus === 'unavailable'" title="无法读取此资产" type="error" :closable="false" />
            <el-alert v-else-if="previewError" :title="previewError" type="error" :closable="false" />
            <img v-else-if="previewUrl && mediaType === 'image'" :src="previewUrl" alt="历史图片预览" @load="previewReady = true" @error="previewError = '无法预览该图片'" />
            <audio v-else-if="previewUrl && mediaType === 'audio'" :src="previewUrl" controls preload="auto" aria-label="历史音频预览" @loadeddata="previewReady = true" @error="previewError = '无法预览该音频'" />
            <video v-else-if="previewUrl" :src="previewUrl" controls playsinline preload="auto" aria-label="历史视频预览" @loadeddata="previewReady = true" @error="previewError = '无法预览该视频'" />
          </div>
        </div>
        <el-pagination v-model:currentPage="page" :pageSize="pageSize" :total="items.length" layout="prev, pager, next" hideOnSinglePage />
      </template>
    </div>
    <template #footer>
      <el-button @click="visible = false">关闭</el-button>
      <el-button type="primary" :disabled="disabled || !selected || !previewUrl || !previewReady || !!previewError" @click="selectOutput">设为当前结果</el-button>
    </template>
  </el-dialog>
</template>

<script setup lang="ts">
import { computed, ref, watch } from "vue";
import { ElAlert, ElButton, ElDialog, ElEmpty, ElLoading, ElPagination } from "element-plus";
import { IconHistory } from "@tabler/icons-vue";
import deletedAsset from "./deletedAsset.vue";
import { useNodeMedia } from "@/nodes/nodeCore/nodeMedia";
import type { NodeMediaValue } from "@/nodes/nodeCore/values";

const props = defineProps<{ mediaType: "image" | "video" | "audio"; current?: NodeMediaValue; assets?: NodeMediaValue[]; disabled?: boolean }>();
const vLoading = ElLoading.directive;
const emit = defineEmits<{ select: [value: NodeMediaValue] }>();
const { useAssetUrl } = useNodeMedia();
const visible = ref(false);
const previewError = ref("");
const previewReady = ref(false);
const items = ref<NodeMediaValue[]>([]);
const selected = ref<NodeMediaValue>();
const page = ref(1);
const pageSize = 20;
const pageItems = computed(() => items.value.slice((page.value - 1) * pageSize, page.value * pageSize));
const previewFile = computed(() => visible.value ? selected.value : undefined);
watch(previewFile, () => { previewError.value = ""; }, { flush: "sync" });
const previewUrl = useAssetUrl(previewFile);
const assetStatus = previewUrl.assetStatus;
watch([previewFile, previewUrl], () => { previewReady.value = false; }, { flush: "sync" });

watch(() => props.disabled, disabled => { if (disabled) visible.value = false; });
watch(visible, open => {
  if (!open) return;
  const current = props.current;
  const history = [...(props.assets ?? []), ...(current ? [current] : [])];
  items.value = [...new Map(history.filter(item => item.assetId).map(item => [item.assetId, item])).values()];
  selected.value = current ?? items.value[0];
  page.value = Math.floor(Math.max(0, items.value.findIndex(item => item.assetId === selected.value?.assetId)) / pageSize) + 1;
});

function identity(item: NodeMediaValue) { return item.assetId; }
function itemLabel(item: NodeMediaValue) {
  return "生成结果 " + (items.value.findIndex(result => result.assetId === item.assetId) + 1);
}
function selectOutput() {
  if (props.disabled || !selected.value || !previewUrl.value || !previewReady.value || previewError.value) return;
  emit("select", { ...selected.value });
  visible.value = false;
}
</script>

<style scoped lang="scss">
.mediaHistory {
  min-height: 300px;

  .historyContent {
    display: grid;
    grid-template-columns: minmax(140px, 1fr) minmax(0, 2fr);
    gap: 16px;

    .historyList {
      height: 360px;
      overflow: auto;

      .historyItem {
        display: block;
        width: 100%;
        padding: 10px;
        border: 1px solid transparent;
        border-radius: var(--el-border-radius-base);
        background: transparent;
        color: var(--el-text-color-primary);
        font: inherit;
        text-align: left;
        cursor: pointer;

        &:hover { background: var(--el-fill-color-light); }
        &.selected { border-color: var(--el-color-primary); background: var(--el-color-primary-light-9); }
        &:focus-visible { outline: 2px solid var(--el-color-primary); outline-offset: -2px; }
        .fileName { display: block; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
        .currentLabel { color: var(--el-color-primary); font-size: 12px; }
      }
    }

    .historyPreview {
      display: grid;
      place-items: center;
      height: 360px;
      min-width: 0;
      background: var(--el-fill-color-light);
      border-radius: var(--el-border-radius-base);

      img, video { width: 100%; max-height: 360px; object-fit: contain; }
    }
  }

  .el-pagination { justify-content: center; margin-top: 16px; }
}
</style>
