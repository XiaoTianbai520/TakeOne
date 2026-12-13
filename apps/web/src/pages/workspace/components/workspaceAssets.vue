<template>
  <section class="workspaceAssets" :aria-label="personal ? '个人资产' : '项目资产'">
    <div class="tools">
      <el-button size="small" text :type="state.trash ? 'default' : 'primary'" @click="showTrash(false)">资产</el-button>
      <el-button size="small" text :type="state.trash ? 'primary' : 'default'" @click="showTrash(true)">回收站</el-button>
      <el-button v-if="!state.trash" size="small" text @click="uploader?.choose()">上传</el-button>
      <el-button v-if="state.trash && allowPurge && state.total" size="small" text type="danger" @click="purge()">清空</el-button>
    </div>
    <template v-if="!state.trash">
      <div class="mediaTabs" role="group" aria-label="媒介类型">
        <el-button v-for="(name, type) in mediaNames" :key="type" :type="type === state.filters.mediaType ? 'primary' : 'default'"
          size="small" text :aria-pressed="type === state.filters.mediaType" @click="state.filters.mediaType = type">{{ name }}</el-button>
      </div>
      <el-input v-model="query" placeholder="搜索名称或提示词" aria-label="搜索资产" size="small" clearable />
      <el-select :modelValue="state.filters.folderId ?? 'all'" aria-label="文件夹" size="small" @change="selectFolder">
        <el-option label="全部文件夹" value="all" />
        <el-option label="根目录" value="root" />
        <el-option v-for="folder in folders" :key="folder.id" :label="folderTrail(folders, folder.id)" :value="folder.id" />
      </el-select>
      <el-select v-model="state.filters.tagIds" placeholder="筛选标签" aria-label="筛选标签" size="small" multiple collapseTags clearable>
        <el-option v-for="tag in state.tags" :key="tag.id" :label="tag.name" :value="tag.id" />
      </el-select>
    </template>
    <div class="tools">
      <el-button size="small" text :aria-pressed="batch" @click="batch = !batch; selected = []">{{ batch ? "退出批量" : "批量管理" }}</el-button>
      <template v-if="batch && selected.length">
        <el-button v-if="state.trash" size="small" text @click="restore(selected)">还原</el-button>
        <el-button v-else size="small" text type="danger" @click="requestRemove(selected)">移入回收站</el-button>
        <el-button v-if="canCompose" size="small" text :loading="!!composeRequest" @click="compose">合成成片</el-button>
        <el-button v-if="state.trash && allowPurge" size="small" text type="danger" @click="purge(selected)">彻底删除</el-button>
      </template>
    </div>
    <div v-if="composeRequest" class="tools" role="status">
      <span>正在合成 {{ composeProgress }}%</span><el-button size="small" text @click="composeRequest.abort()">停止</el-button>
    </div>
    <div class="assetScroll" :aria-busy="state.loading">
      <el-button v-if="state.failed || state.catalogFailed" text @click="refresh">加载失败，重试</el-button>
      <div v-if="!state.loading && !state.items.length && !state.failed" class="empty">
        {{ state.trash ? "回收站为空" : "没有符合条件的资产" }}
        <el-button v-if="!state.trash" size="small" text @click="reset">重置筛选</el-button>
      </div>
      <div class="assetGrid">
        <article v-for="item in state.items" :key="item.id" :class="{ chosen: selected.includes(item.id) }">
          <button class="assetCard" :draggable="!state.trash && !batch" :aria-pressed="batch ? selected.includes(item.id) : undefined"
            @dragstart="startDrag($event, item)" @click="batch ? toggle(item.id) : preview = item">
            <assetPreview :item="item" />
            <span :title="displayName(item.name)">{{ displayName(item.name) }}</span>
          </button>
          <small v-if="state.trash">{{ item.deletedByName || "—" }} · 剩余 {{ item.remainingDays ?? "—" }} 天</small>
          <small v-if="state.trash">{{ dateText(item.deletedAt) }} 删除</small>
          <div v-if="!batch" class="cardActions">
            <template v-if="state.trash">
              <el-button text size="small" @click="restore([item.id])">还原</el-button>
              <el-button v-if="allowPurge" text size="small" type="danger" @click="purge([item.id])">彻底删除</el-button>
            </template>
            <template v-else>
              <el-button text size="small" aria-label="快捷预览" @click="preview = item"><icon-eye :size="15" /></el-button>
              <el-button text size="small" :title="personal ? '引用到当前项目' : '收藏到个人库'" :aria-label="personal ? '引用到当前项目' : '收藏到个人库'" @click="transfer(item)"><icon-copy :size="15" /></el-button>
              <el-button text size="small" type="danger" aria-label="移入回收站" @click="requestRemove([item.id])"><icon-trash :size="15" /></el-button>
            </template>
          </div>
        </article>
      </div>
    </div>
    <el-pagination v-if="state.total > state.pageSize" v-model:currentPage="state.page" :pageSize="state.pageSize" :total="state.total" small layout="prev, next" />
    <assetUpload ref="uploader" :library="state.library" :folderId="uploadFolder" @uploaded="refresh" />
    <assetDetail v-if="preview" :key="preview.id" :asset="preview" :folders="folders" :tags="state.tags" :targetProjectId="projectId"
      @close="preview = undefined" @updated="refresh" @remove="requestRemove([$event.id])" @transferred="refreshTarget"
      @locate="locate" />
    <el-dialog v-model="confirmVisible" title="移入回收站" width="500px" alignCenter appendToBody :closeOnClickModal="false">
      <p>将 {{ pendingIds.length }} 项资产移入回收站？资产可在 30 天内还原。</p>
      <template v-if="affected.length">
        <p role="alert">共有 {{ refCount }} 处引用，影响 {{ affected.length }} 张画布。删除后相关节点将暂时无法加载资源。</p>
        <ul><li v-for="item in affected" :key="item.canvasId">{{ item.canvasName }}（{{ item.nodeCount }} 个节点）</li></ul>
      </template>
      <template #footer>
        <el-button :disabled="busy" @click="confirmVisible = false">取消</el-button>
        <el-button type="danger" :loading="busy" @click="remove">移入回收站</el-button>
      </template>
    </el-dialog>
  </section>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from "vue";
import { ElMessage, ElMessageBox } from "element-plus";
import { IconCopy, IconEye, IconTrash } from "@tabler/icons-vue";
import { assetsApi, type AssetItemVO } from "@/lib/assetsApi";
import { defaultFilters, useAssetLibraryStore } from "@/stores/assetLibrary";
import { assetError, dateText, displayName, flattenFolders, folderTrail, mediaNames } from "@/pages/assets/assetDisplay";
import assetUpload from "@/pages/assets/assetUpload.vue";
import assetDetail from "@/pages/assets/assetDetail.vue";
import assetPreview from "@/pages/assets/assetPreview.vue";
import { concatenateVideos } from "@/lib/ffmpegAssets";
import { assetDragType } from "@/lib/canvasMedia";

const props = defineProps<{ projectId: number; personal: boolean; allowPurge: boolean; flush: () => Promise<void> }>();
const emit = defineEmits<{ locate: [canvasId: string, nodeId: string] }>();
const store = useAssetLibraryStore();
const state = store.libraryFor(props.personal ? { scope: "personal" } : { scope: "project", projectId: props.projectId });
const folders = computed(() => flattenFolders(state.folders));
const uploadFolder = computed(() => state.filters.folderId === "root" ? undefined : state.filters.folderId);
const query = ref(state.filters.query);
const preview = ref<AssetItemVO>();
const uploader = ref<InstanceType<typeof assetUpload>>();
const batch = ref(false);
const selected = ref<string[]>([]);
const pendingIds = ref<string[]>([]);
const affected = ref<{ canvasId: string; canvasName: string; nodeCount: number }[]>([]);
const refCount = ref(0);
const confirmVisible = ref(false);
const busy = ref(false);
const composeRequest = ref<AbortController>();
const composeProgress = ref(0);
const canCompose = computed(() => !props.personal && !state.trash && selected.value.length > 1
  && selected.value.every(id => state.items.some(item => item.id === id && item.mediaType === "video")));
onBeforeUnmount(() => composeRequest.value?.abort());

async function compose() {
  if (!canCompose.value || composeRequest.value) return;
  const ids = [...selected.value];
  const names = ids.map(id => displayName(state.items.find(item => item.id === id)!.name));
  if (!await ElMessageBox.confirm(`将按所选顺序拼接：${names.join(" → ")}`, "合成成片", {
    confirmButtonText: "合成", cancelButtonText: "取消", closeOnClickModal: false,
  }).catch(() => false)) return;
  const controller = composeRequest.value = new AbortController();
  composeProgress.value = 0;
  try {
    await concatenateVideos(props.projectId, ids, controller.signal, value => { composeProgress.value = value; });
    store.invalidate({ scope: "project", projectId: props.projectId });
    ElMessage.success("成片已加入项目资产库");
  } catch (error) {
    if (!controller.signal.aborted) ElMessage.error(error instanceof Error ? error.message : "合成失败");
  } finally { composeRequest.value = undefined; }
}

watch(query, (value, _old, cleanup) => {
  const timer = setTimeout(() => { state.filters.query = value.trim(); }, 220);
  cleanup(() => clearTimeout(timer));
});
watch([() => state.filters, () => state.trash], () => { state.page = 1; }, { deep: true, flush: "sync" });
watch([() => state.filters, () => state.page, () => state.trash], () => {
  selected.value = [];
  state.items = [];
  void store.loadPage(state);
}, { deep: true });
onMounted(refresh);
defineExpose({ openDetail: (item: AssetItemVO) => { preview.value = item; } });

function refresh() {
  void store.loadCatalog(state);
  void store.loadPage(state);
}
function showTrash(value: boolean) {
  state.trash = value;
  batch.value = false;
}
function selectFolder(value: string) { state.filters.folderId = value === "all" ? undefined : value; }
function reset() { state.filters = defaultFilters(); query.value = ""; }
function toggle(id: string) { selected.value = selected.value.includes(id) ? selected.value.filter(item => item !== id) : [...selected.value, id]; }

function startDrag(event: DragEvent, item: AssetItemVO) {
  if (!event.dataTransfer) return;
  event.dataTransfer.effectAllowed = "copy";
  event.dataTransfer.setData(assetDragType, JSON.stringify({ id: item.id, scope: item.scope, projectId: item.projectId, mediaType: item.mediaType, mimeType: item.mimeType, name: item.name }));
}

function locate(canvasId: string, nodeId: string) {
  preview.value = undefined;
  emit("locate", canvasId, nodeId);
}

function refreshTarget(item: AssetItemVO) {
  store.invalidate(item.scope === "project" && item.projectId ? { scope: "project", projectId: item.projectId } : { scope: "personal" });
}

async function transfer(item: AssetItemVO) {
  try {
    const copy = await assetsApi.transfer(item.id, props.personal ? { targetScope: "project", targetProjectId: props.projectId } : { targetScope: "personal" });
    refreshTarget(copy);
    ElMessage.success(props.personal ? "已添加到项目资产库" : "已收藏到个人资产库");
  } catch (error) { ElMessage.error(assetError(error)); }
}

async function requestRemove(ids: string[]) {
  if (!ids.length || busy.value || confirmVisible.value) return;
  busy.value = true;
  try {
    affected.value = [];
    refCount.value = 0;
    if (!props.personal) {
      await props.flush();
      const { refs } = await assetsApi.checkRefs(props.projectId, ids);
      const canvases = new Map<string, { canvasName: string; nodes: Set<string> }>();
      for (const ref of refs) {
        refCount.value += ref.refCount;
        for (const canvas of ref.canvases) {
          const entry = canvases.get(canvas.canvasId) ?? { canvasName: canvas.canvasName, nodes: new Set<string>() };
          canvas.nodeIds.forEach(id => entry.nodes.add(id));
          canvases.set(canvas.canvasId, entry);
        }
      }
      affected.value = [...canvases].map(([canvasId, entry]) => ({ canvasId, canvasName: entry.canvasName, nodeCount: entry.nodes.size }));
    }
    pendingIds.value = [...ids];
    confirmVisible.value = true;
  } catch (error) { ElMessage.error(error instanceof Error && error.message.includes("版本冲突") ? error.message : "无法确认资产引用，请重试"); }
  finally { busy.value = false; }
}

async function run(operation: () => Promise<unknown>, message: string, affected: string[] | "all") {
  if (busy.value) return;
  busy.value = true;
  try {
    await operation();
    confirmVisible.value = false;
    preview.value = undefined;
    selected.value = [];
    store.invalidate(state.library, affected);
    ElMessage.success(message);
  } catch (error) { ElMessage.error(assetError(error)); }
  finally { busy.value = false; }
}

function remove() {
  const ids = pendingIds.value;
  void run(() => ids.length === 1 ? assetsApi.remove(ids[0]!) : assetsApi.batch(ids, { action: "delete" }), "已移入回收站", ids);
}
async function restore(ids: string[]) {
  let rootCount = 0;
  await run(async () => { rootCount = (await assetsApi.restore(ids)).fallbackToRootIds.length; }, "资产已还原", ids);
  if (rootCount) ElMessage.info(`${rootCount} 项资产的原文件夹已删除，已还原到根目录`);
}
async function purge(ids?: string[]) {
  if (!props.allowPurge || !await ElMessageBox.confirm(ids ? "彻底删除选中的资产？删除后无法还原。" : "清空此库的整个回收站？删除后无法还原。", "永久删除", {
    type: "warning", confirmButtonText: "彻底删除", cancelButtonText: "取消",
  }).catch(() => false)) return;
  await run(() => assetsApi.purge(state.library, ids ? { assetIds: ids } : { emptyAll: true }), "已彻底删除", ids ?? "all");
}
</script>

<style scoped lang="scss">
.workspaceAssets {
  display: flex; flex-direction: column; min-height: 0; gap: 8px; padding: 10px; flex: 1; position: relative;
  .tools, .mediaTabs { display: flex; flex-wrap: wrap; gap: 4px; :deep(.el-button) { margin-left: 0; } }
  .assetScroll { flex: 1; min-height: 0; overflow-y: auto; }
  .empty { padding: 16px 0; color: var(--tf-text-2); }
  .assetGrid {
    display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); align-content: start; gap: 8px;
    article {
      position: relative; min-width: 0; overflow: hidden; border: 1px solid var(--tf-line); border-radius: 10px; background: var(--tf-panel);
      &, & .assetCard { color: var(--tf-text); }
      &.chosen { border-color: var(--tf-accent); background: var(--tf-accent-soft); }
      small { display: block; padding: 0 5px; color: var(--tf-text-2); }
      .assetCard {
        display: block; width: 100%; padding: 0; border: 0; background: transparent; text-align: left; cursor: pointer;
        > span:last-child { display: block; padding: 5px; font-size: 12px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
        &:focus-visible { outline: 2px solid var(--tf-accent); outline-offset: -2px; }
      }
      .cardActions { display: flex; flex-wrap: wrap; justify-content: center; gap: 0; :deep(.el-button) { margin: 0; padding-inline: 4px; } }
      .assetCard[draggable="true"] + .cardActions { opacity: 0; }
      &:hover .assetCard + .cardActions, &:focus-within .assetCard + .cardActions { opacity: 1; }
    }
  }
  :deep(.uploadPanel), :deep(.minimized) { position: fixed; z-index: 15; }
}
</style>
