<template>
  <div class="assetPage">
    <projectHeader />
    <div class="layout">
      <librarySidebar :state="state" :folders="folders" @refresh="refresh" @dropAssets="dropAssets" />
      <main ref="main" :style="{ '--columns': columns }" @dragenter="dragEnter" @dragover="dragOver" @dragleave="dragLeave" @drop="dropFiles">
        <pointerGlow class="pageGlow" :gridSize="26" :radius="780" :dotRadius="480" :restX="50" :restY="0" />
        <div class="titleRow">
          <h1 :title="title">{{ title }}</h1>
          <span v-if="!state.failed && !state.loading">{{ state.total }} 项</span>
          <button class="secondary" :class="{ active: batch }" :aria-pressed="batch" @click="toggleBatch"><icon-square-check :size="17" />{{ batch ? "退出批量" : "批量管理" }}</button>
          <button v-if="state.trash" class="secondary" :disabled="!state.total || busy || state.loading" @click="purge()"><icon-trash :size="17" />清空回收站</button>
          <button v-else class="secondary primary" @click="uploader?.choose()"><icon-upload :size="17" />上传资产</button>
        </div>
        <div v-if="state.trash" class="notice">
          <icon-info-circle :size="18" />资产移入回收站后保留 30 天，到期后自动彻底删除。若原文件夹已删除，资产将还原到个人资产库根目录。
        </div>
        <template v-else>
          <div class="tools">
            <div class="tabs" role="tablist" aria-label="媒介类型" @keydown.left.prevent="stepTab(-1)" @keydown.right.prevent="stepTab(1)">
              <button v-for="(name, type) in mediaNames" :key="type" role="tab" :aria-selected="state.filters.mediaType === type"
                :tabindex="state.filters.mediaType === type ? 0 : -1" @click="state.filters.mediaType = type">{{ name }}</button>
            </div>
            <label class="search"><icon-search :size="17" /><input v-model="query" type="search" aria-label="搜索资产名称或提示词" placeholder="搜索资产名称或提示词" @keydown.enter="state.filters.query = query.trim()" /></label>
            <label class="sort">
              <icon-sort-descending :size="17" />
              <select v-model="state.filters.sort" aria-label="资产排序">
                <option value="newest">最新创建</option><option value="oldest">最早创建</option>
                <option value="name">按名称</option><option value="size">按大小</option>
              </select>
              <icon-chevron-down :size="14" />
            </label>
            <div class="views">
              <button class="iconAction" aria-label="网格视图" :aria-pressed="state.view === 'grid'" @click="state.view = 'grid'"><icon-layout-grid :size="18" /></button>
              <button class="iconAction" aria-label="列表视图" :aria-pressed="state.view === 'list'" @click="state.view = 'list'"><icon-list :size="18" /></button>
            </div>
          </div>
          <div v-if="state.filters.tagIds.length" class="filterRow">
            <button v-for="tag in selectedTags" :key="tag.id" @click="state.filters.tagIds = state.filters.tagIds.filter(id => id !== tag.id)">
              {{ tag.name }}<icon-x :size="13" />
            </button>
            <button @click="reset">重置筛选</button>
          </div>
        </template>
        <div ref="scrollArea" class="scrollArea" :aria-busy="state.loading">
          <div v-if="state.loading && !state.items.length" class="empty" role="status">正在加载资产…</div>
          <div v-else-if="state.failed" class="empty" role="alert">
            资产加载失败<button class="secondary" @click="refresh">重新加载</button>
          </div>
          <assetResults v-else-if="state.items.length" :state="state" :folders="folders" :batch="batch" :selected="selected"
            @chooseProject="importId = $event" @toggle="toggleItem" @preview="preview = $event" @drag="dragId = $event" @organize="organize" @remove="remove" @restore="restore" @purge="purge" />
          <div v-else class="empty" role="status">
            <icon-search :size="34" />
            <strong>{{ state.trash ? "回收站为空" : filtered ? "没有符合条件的资产" : "个人资产库为空" }}</strong>
            <template v-if="!state.trash && filtered">
              试试其他关键词，或减少筛选条件。
              <button class="secondary" @click="reset"><icon-refresh :size="16" />重置筛选</button>
            </template>
            <span v-else-if="!state.trash">拖拽图片、视频或音频到这里上传</span>
          </div>
        </div>
        <div v-if="batch && selected.length" class="batchBar">
          <strong>已选 {{ selected.length }} 项</strong>
          <template v-if="state.trash">
            <button :disabled="busy" @click="restore(selected)"><icon-restore :size="17" />还原</button>
            <button :disabled="busy" @click="purge(selected)"><icon-trash class="danger" :size="17" />彻底删除</button>
          </template>
          <template v-else>
            <button @click="organize('tags', selected)"><icon-tags :size="17" />打标签</button>
            <button @click="organize('move', selected)"><icon-folder-symlink :size="17" />移动到</button>
            <button :disabled="downloading" @click="downloadBatch"><icon-file-zip :size="17" />打包下载</button>
            <button :disabled="busy" @click="remove(selected)"><icon-trash class="danger" :size="17" />移入回收站</button>
          </template>
          <button aria-label="退出批量管理" @click="toggleBatch"><icon-x :size="18" /></button>
        </div>
        <footer v-else-if="state.total && !state.failed">
          <span>{{ (state.page - 1) * state.pageSize + 1 }} – {{ Math.min(state.page * state.pageSize, state.total) }} / {{ state.total }}</span>
          <el-pagination v-model:currentPage="state.page" :pageSize="state.pageSize" :total="state.total" :pagerCount="5" layout="prev, pager, next" />
        </footer>
        <assetUpload ref="uploader" :library="state.library" :folderId="state.filters.folderId" @uploaded="refresh" />
        <div v-if="dragDepth" class="dragHint" role="status"><icon-upload :size="28" />松开以上传至{{ currentFolder?.name || "个人资产库" }}</div>
      </main>
    </div>
    <assetDetail v-if="preview" :key="preview.id" :asset="preview" :folders="folders" :tags="state.tags"
      @chooseProject="importId = $event" @close="preview = undefined" @updated="store.loadPage(state)" @remove="remove([$event.id])" />
    <projectAssetPicker v-if="importId" :assetId="importId" @close="importId = ''" />
    <el-dialog v-model="organizing" :title="action === 'move' ? '移动资产' : '管理标签'" width="440px" alignCenter :closeOnClickModal="false">
      <el-select v-if="action === 'move'" v-model="destination" aria-label="选择文件夹">
        <el-option label="根目录" value="" />
        <el-option v-for="folder in folders" :key="folder.id" :value="folder.id" :label="folderTrail(folders, folder.id)" />
      </el-select>
      <template v-else>
        <el-radio-group v-model="tagAction">
          <el-radio value="addTags">添加标签</el-radio><el-radio value="removeTags">移除标签</el-radio>
        </el-radio-group>
        <el-select v-model="tagIds" multiple filterable placeholder="选择标签" aria-label="选择标签">
          <el-option v-for="tag in state.tags" :key="tag.id" :value="tag.id" :label="tag.name" />
        </el-select>
      </template>
      <template #footer>
        <el-button @click="organizing = false">取消</el-button>
        <el-button type="primary" :loading="busy" :disabled="action === 'tags' && !tagIds.length" @click="submit">
          确定
        </el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from "vue";
import { ElMessage, ElMessageBox } from "element-plus";
import { IconChevronDown, IconFileZip, IconFolderSymlink, IconInfoCircle, IconLayoutGrid, IconList, IconRefresh, IconRestore, IconSearch, IconSortDescending, IconSquareCheck, IconTags, IconTrash, IconUpload, IconX } from "@tabler/icons-vue";
import pointerGlow from "@/components/pointerGlow.vue";
import projectHeader from "@/pages/home/projectHeader.vue";
import { assetsApi, type AssetItemVO } from "@/lib/assetsApi";
import { defaultFilters, useAssetLibraryStore } from "@/stores/assetLibrary";
import { assetError, displayName, flattenFolders, folderTrail, mediaNames } from "./assetDisplay";
import librarySidebar from "./librarySidebar.vue";
import assetUpload from "./assetUpload.vue";
import assetResults from "./assetResults.vue";
import assetDetail from "./assetDetail.vue";
import projectAssetPicker from "./projectAssetPicker.vue";
import saveFile from "@/lib/saveFile";

const store = useAssetLibraryStore();
const state = store.libraryFor({ scope: "personal" });
const folders = computed(() => flattenFolders(state.folders));
const currentFolder = computed(() => folders.value.find(folder => folder.id === state.filters.folderId));
const title = computed(() => state.trash ? "回收站" : currentFolder.value?.name ?? "全部资产");
const selectedTags = computed(() => state.tags.filter(tag => state.filters.tagIds.includes(tag.id)));
const filtered = computed(() => state.filters.folderId || state.filters.tagIds.length || state.filters.query || state.filters.mediaType !== "all");
const query = ref(state.filters.query);
const batch = ref(false);
const selected = ref<string[]>([]);
const preview = ref<AssetItemVO>();
const main = ref<HTMLElement>();
const scrollArea = ref<HTMLElement>();
const uploader = ref<InstanceType<typeof assetUpload>>();
const columns = ref(4);
const dragDepth = ref(0);
const dragId = ref("");
const organizing = ref(false);
const action = ref<"move" | "tags">("move");
const destination = ref("");
const tagAction = ref<"addTags" | "removeTags">("addTags");
const tagIds = ref<string[]>([]);
const targetIds = ref<string[]>([]);
const busy = ref(false);
const importId = ref("");
const downloading = ref(false);

async function downloadBatch() {
  downloading.value = true;
  try { await saveFile(await assetsApi.batchDownload([...selected.value]), "TakeOne 资产.zip"); }
  catch (error) { ElMessage.error(assetError(error)); }
  finally { downloading.value = false; }
}
const resize = new ResizeObserver(([entry]) => {
  if (entry) columns.value = entry.contentRect.width >= 1350 ? 5 : 4;
});

watch(query, (text, _, cleanup) => {
  const timer = window.setTimeout(() => { state.filters.query = text.trim(); }, 220);
  cleanup(() => clearTimeout(timer));
});
watch(() => state.trash, () => {
  batch.value = false;
  dragDepth.value = 0;
});
watch([() => state.filters, () => state.trash, () => state.view, columns], () => {
  state.page = 1;
  state.pageSize = state.view === "list" && !state.trash ? 12 : columns.value * 3;
}, { deep: true, flush: "sync" });
watch([() => state.filters, () => state.page, () => state.pageSize, () => state.trash], () => {
  selected.value = [];
  state.items = [];
  scrollArea.value?.scrollTo(0, 0);
  void store.loadPage(state);
}, { deep: true, immediate: true });
watch(() => state.items, items => {
  selected.value = selected.value.filter(id => items.some(item => item.id === id));
});
onMounted(() => {
  if (main.value) resize.observe(main.value);
  void store.loadCatalog(state);
});
onBeforeUnmount(() => resize.disconnect());

function refresh() {
  void store.loadCatalog(state);
  void store.loadPage(state);
}

function reset() {
  state.filters = defaultFilters();
  query.value = "";
}

async function stepTab(offset: number) {
  const types = Object.keys(mediaNames) as (keyof typeof mediaNames)[];
  state.filters.mediaType = types[(types.indexOf(state.filters.mediaType) + offset + types.length) % types.length]!;
  await nextTick();
  main.value?.querySelector<HTMLElement>('[role="tab"][aria-selected="true"]')?.focus();
}

function toggleBatch() {
  batch.value = !batch.value;
  selected.value = [];
}

function toggleItem(id: string) {
  selected.value = selected.value.includes(id) ? selected.value.filter(item => item !== id) : [...selected.value, id];
}

function dragEnter(event: DragEvent) {
  if (state.trash || !event.dataTransfer?.types.includes("Files")) return;
  event.preventDefault();
  dragDepth.value++;
}

function dragOver(event: DragEvent) {
  if (event.dataTransfer?.types.includes("Files")) event.preventDefault();
}

function dragLeave(event: DragEvent) {
  if (event.dataTransfer?.types.includes("Files")) dragDepth.value = Math.max(0, dragDepth.value - 1);
}

function dropFiles(event: DragEvent) {
  dragDepth.value = 0;
  if (!event.dataTransfer?.files.length) return;
  event.preventDefault();
  if (!state.trash) uploader.value?.enqueue(Array.from(event.dataTransfer.files));
}

function organize(kind: "move" | "tags", ids: string[]) {
  action.value = kind;
  destination.value = state.filters.folderId ?? "";
  tagIds.value = [];
  tagAction.value = "addTags";
  targetIds.value = [...ids];
  organizing.value = true;
}

function submit() {
  const operation = action.value === "move"
    ? { action: "move" as const, folderId: destination.value || null }
    : { action: tagAction.value, tagIds: tagIds.value };
  void mutate(() => assetsApi.batch(targetIds.value, operation), action.value === "move" ? "资产已移动" : "标签已更新");
}

function dropAssets(folderId: string) {
  if (!dragId.value || state.trash) return;
  const ids = selected.value.includes(dragId.value) ? [...selected.value] : [dragId.value];
  dragId.value = "";
  void mutate(() => assetsApi.batch(ids, { action: "move", folderId }), "资产已移动");
}

async function mutate(operation: () => Promise<void | string>, success: string) {
  if (busy.value) return;
  busy.value = true;
  try {
    const message = await operation();
    ElMessage.success(typeof message === "string" ? message : success);
    selected.value = [];
    preview.value = undefined;
    organizing.value = false;
    refresh();
  } catch (error) { ElMessage.error(assetError(error)); }
  finally { busy.value = false; }
}

function subject(ids: string[]) {
  const item = ids.length === 1 && state.items.find(asset => asset.id === ids[0]);
  return item ? "「" + displayName(item.name) + "」" : ids.length + " 项资产";
}

async function confirmRemoval(message: string, label: string) {
  return ElMessageBox.confirm(message, label, {
    type: "warning", confirmButtonText: label, cancelButtonText: "取消", closeOnClickModal: false, confirmButtonClass: "el-button--danger",
  }).catch(() => false);
}

async function remove(ids: string[]) {
  if (!await confirmRemoval(`将${subject(ids)}移入个人回收站？可在 30 天内还原。`, "移入回收站")) return;
  await mutate(() => ids.length === 1 ? assetsApi.remove(ids[0]!) : assetsApi.batch(ids, { action: "delete" }), "已移入回收站");
}

function restore(ids: string[]) {
  void mutate(async () => {
    const { fallbackToRootIds } = await assetsApi.restore(ids);
    if (fallbackToRootIds.length) return `已还原，其中 ${fallbackToRootIds.length} 项因原文件夹不存在而移至根目录`;
  }, "资产已还原");
}

async function purge(ids?: string[]) {
  const message = ids ? `彻底删除${subject(ids)}？删除后无法还原。` : "彻底删除个人回收站中的全部资产？包括其他分页的资产，删除后无法还原。";
  if (!await confirmRemoval(message, ids ? "彻底删除" : "清空回收站")) return;
  await mutate(() => assetsApi.purge(state.library, ids ? { assetIds: ids } : { emptyAll: true }), "已彻底删除");
}
</script>

<style lang="scss">
:where(.assetPage) {
  display: flex;
  flex-direction: column;
  height: 100dvh;
  overflow: hidden;
  font-size: 13px;
  font-variant-numeric: tabular-nums;
  color: var(--tf-text);
  background: var(--tf-bg);
  :where(.layout) {
    display: flex;
    flex: 1;
    min-height: 0;
    :where(button:not(.el-button, .btn-prev, .btn-next, .el-dialog__headerbtn, .el-select__clear)) {
      cursor: pointer;
      border: 0;
      border-radius: 8px;
      font-size: inherit;
      color: inherit;
      background: transparent;
      &:hover:not(:disabled) { background-color: var(--tf-panel-3); }
      &:active:not(:disabled) { color: var(--tf-accent); }
      &:disabled { opacity: .5; cursor: not-allowed; }
      &:focus-visible { outline: 2px solid var(--tf-accent); outline-offset: -2px; }
    }
    .tagDot { width: 7px; height: 7px; border-radius: 50%; flex: none; }
    .danger { color: var(--tf-danger); }
    button.iconAction, button.secondary {
      display: inline-flex;
      align-items: center;
      justify-content: center;
      gap: 8px;
      color: var(--tf-text-2);
    }
    button.iconAction { width: 30px; height: 30px; padding: 0; }
    button.secondary {
      height: 36px;
      min-width: 108px;
      border: 1px solid var(--tf-line-strong);
      background: var(--tf-panel);
      color: var(--tf-message-text);
      padding: 0 14px;
      &.primary { color: var(--tf-cta-text); background: var(--tf-cta); font-weight: 500; &:hover { background: var(--tf-cta); opacity: .9; } }
      &.active { color: var(--tf-accent); border-color: var(--tf-accent); background: var(--tf-accent-soft); }
    }
    main {
      isolation: isolate;
      display: flex;
      flex-direction: column;
      flex: 1;
      min-width: 0;
      position: relative;
      padding: 30px 32px 0;
      overflow: hidden;
      &::before, .pageGlow { position: absolute; inset: 0; z-index: -1; }
      &::before {
        content: "";
        opacity: .55;
        background-image: radial-gradient(var(--tf-dot-color) 1px, transparent 1px);
        background-size: 26px 26px;
      }
      .titleRow, .tools, .notice, .batchBar, .filterRow, footer {
        display: flex;
        align-items: center;
        gap: 10px;
        flex: none;
      }
      .titleRow {
        height: 38px;
        margin-bottom: 20px;
        h1 { margin: 0 6px 0 0; font-size: 24px; font-weight: 600; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
        span { color: var(--tf-text-2); white-space: nowrap; }
        button { flex: none; &:first-of-type { margin-left: auto; } }
      }
      .notice { padding: 13px 16px; background: var(--tf-accent-soft); border-radius: 8px; svg { color: var(--tf-accent); } }
      .tools {
        border-bottom: 1px solid var(--tf-line-strong);
        padding-bottom: 10px;
        .tabs {
          display: flex;
          gap: 32px;
          margin-right: auto;
          button {
            padding: 0 2px;
            position: relative;
            height: 40px;
            color: var(--tf-text-2);
            font-size: 14px;
            &[aria-selected="true"] {
              font-weight: 600;
              color: var(--tf-text);
              &::after { content: ""; position: absolute; bottom: -11px; left: 0; width: 100%; height: 2px; background: var(--tf-accent); }
            }
          }
        }
        .search, .sort, .views {
          display: flex;
          align-items: center;
          height: 36px;
          border-radius: 8px;
          border: 1px solid var(--tf-line-strong);
          background: var(--tf-panel);
          color: var(--tf-text-2);
          &:focus-within { border-color: var(--tf-accent); box-shadow: 0 0 0 3px var(--tf-accent-soft); }
        }
        input, select { font: inherit; color: var(--tf-text); background: transparent; border: 0; outline: none; }
        .search {
          width: 254px;
          padding: 0 12px;
          gap: 8px;
          background: var(--tf-inset);
          input { flex: 1; min-width: 0; &::placeholder { color: var(--tf-text-2); } }
        }
        .sort {
          position: relative;
          select { appearance: none; cursor: pointer; padding: 0 30px 0 34px; height: 100%; option { background: var(--tf-panel); } }
          svg { position: absolute; pointer-events: none; &:first-child { left: 10px; } &:last-child { right: 8px; } }
        }
        .views {
          padding: 2px;
          button { width: 35px; &[aria-pressed="true"] { background: var(--tf-seg-active); color: var(--tf-text); } }
        }
      }
      .filterRow {
        padding-top: 14px;
        flex-wrap: wrap;
        max-height: 88px;
        overflow: auto;
        button {
          display: flex;
          align-items: center;
          gap: 8px;
          color: var(--tf-accent);
          padding: 5px 10px;
          &:not(:last-child) { background: var(--tf-accent-soft); }
        }
      }
      .scrollArea {
        min-height: 0;
        flex: 1;
        margin: 16px -8px 0;
        padding: 4px 8px 10px;
        overflow: auto;
        scrollbar-width: thin;
        .empty {
          display: flex;
          flex-direction: column;
          gap: 16px;
          align-items: center;
          justify-content: center;
          height: 100%;
          padding-bottom: 64px;
          color: var(--tf-text-2);
          strong { font-size: 16px; font-weight: 600; color: var(--tf-text); }
        }
      }
      footer {
        justify-content: space-between;
        min-height: 52px;
        border-top: 1px solid var(--tf-line-soft);
        font-size: 12px;
        color: var(--tf-text-2);
        .el-pagination { --el-pagination-bg-color: transparent; --el-pagination-button-disabled-bg-color: transparent; }
      }
      .batchBar {
        align-self: center;
        margin: 4px 0 22px;
        padding: 12px 20px;
        background: var(--tf-panel-3);
        border: 1px solid var(--tf-line-strong);
        border-radius: 10px;
        box-shadow: var(--tf-shadow-float);
        strong { padding-right: 18px; border-right: 1px solid var(--tf-line-strong); font-size: 14px; font-weight: 600; }
        button { display: flex; align-items: center; gap: 8px; height: 34px; padding: 0 12px; &:hover:not(:disabled) { background: var(--tf-inset); } }
      }
      .dragHint {
        display: grid;
        place-content: center;
        justify-items: center;
        gap: 12px;
        position: absolute;
        inset: 20px;
        z-index: 4;
        border: 2px dashed var(--tf-accent);
        border-radius: 14px;
        color: var(--tf-accent);
        background: color-mix(in srgb, var(--tf-panel) 94%, transparent);
        pointer-events: none;
        font-size: 16px;
      }
    }
  }
}
</style>
