<template>
  <el-dialog v-model="open" title="从项目资产库选择" width="620px" alignCenter appendToBody @closed="emit('close')">
    <div class="pickerTools">
      <el-select v-if="types.length > 1" v-model="mediaType" aria-label="媒介类型">
        <el-option v-for="type in types" :key="type" :label="mediaNames[type]" :value="type" />
      </el-select>
      <el-select v-model="tagIds" multiple collapseTags clearable placeholder="全部标签" aria-label="按标签筛选">
        <el-option v-for="tag in state.tags" :key="tag.id" :value="tag.id" :label="tag.name" />
      </el-select>
    </div>
    <div class="pickerGrid" :aria-busy="loading">
      <p v-if="failed">加载失败。<el-button text @click="load">重试</el-button></p>
      <p v-else-if="!loading && !items.length">暂无符合条件的资产</p>
      <button v-for="item in items" :key="item.id" @click="emit('select', item); open = false">
        <assetPreview :item="item" />
        <span>{{ displayName(item.name) }}</span>
      </button>
    </div>
    <el-pagination v-model:currentPage="page" :pageSize="pageSize" :total="total" layout="prev, pager, next" hideOnSinglePage />
  </el-dialog>
</template>

<script setup lang="ts">
import { onScopeDispose, ref, watch } from "vue";
import { assetsApi, type AssetItemVO } from "@/lib/assetsApi";
import { useAssetLibraryStore } from "@/stores/assetLibrary";
import { displayName, mediaNames } from "@/pages/assets/assetDisplay";
import assetPreview from "@/pages/assets/assetPreview.vue";

const props = defineProps<{ projectId: number; types: AssetItemVO["mediaType"][] }>();
const emit = defineEmits<{ select: [asset: AssetItemVO]; close: [] }>();
const store = useAssetLibraryStore();
const library = { scope: "project" as const, projectId: props.projectId };
const state = store.libraryFor(library);
const open = ref(true);
const mediaType = ref(props.types[0]!);
const tagIds = ref<string[]>([]);
const page = ref(1);
const pageSize = 12;
const total = ref(0);
const items = ref<AssetItemVO[]>([]);
const failed = ref(false);
const loading = ref(false);
let pending: AbortController | undefined;

watch([mediaType, tagIds], () => { page.value = 1; }, { flush: "sync" });
watch([mediaType, tagIds, page], load, { immediate: true });
void store.loadCatalog(state);
onScopeDispose(() => pending?.abort());

async function load() {
  pending?.abort();
  const controller = pending = new AbortController();
  loading.value = true;
  failed.value = false;
  items.value = [];
  try {
    const result = await assetsApi.list(library, { mediaType: mediaType.value, tagIds: tagIds.value }, page.value, pageSize, controller.signal);
    if (!controller.signal.aborted) {
      items.value = result.items;
      total.value = result.total;
    }
  } catch { if (!controller.signal.aborted) failed.value = true; }
  finally { if (!controller.signal.aborted) loading.value = false; }
}
</script>

<style scoped lang="scss">
.pickerTools { display: flex; gap: 8px; margin-bottom: 12px; }
.pickerGrid {
  display: grid; grid-template-columns: repeat(3, minmax(0, 1fr)); gap: 10px; max-height: 54vh; overflow: auto; padding: 3px;
  button {
    padding: 0; border: 1px solid var(--tf-line); border-radius: 10px; overflow: hidden; background: var(--tf-panel); color: var(--tf-text); cursor: pointer; text-align: left;
    &:hover { border-color: var(--tf-accent); }
    &:focus-visible { outline: 2px solid var(--tf-accent); }
    > span:last-child { display: block; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; padding: 6px 8px; }
  }
}
</style>
