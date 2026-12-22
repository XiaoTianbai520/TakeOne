<template>
  <section class="assetLibrary" aria-label="素材库">
    <!-- ==================== 页头 ==================== -->
    <header class="libraryHero">
      <div class="heroText">
        <span class="heroEyebrow">
          <span class="eyebrowDot" aria-hidden="true"></span>
          TakeOne 素材库
        </span>
        <h2 class="heroTitle">{{ isProjectScope ? "项目素材库" : "个人素材库" }}</h2>
        <p class="heroSubtitle">
          {{
            isProjectScope
              ? "项目内共享的图片、音视频与文本素材，按项目成员权限访问。"
              : "图片、音视频与文本原件集中保存在这里，随时预览与下载。"
          }}
        </p>
      </div>
      <liquidButton
        variant="primary"
        shape="pill"
        :disabled="!ready || !canUpload"
        :title="ready && !canUpload ? '当前项目角色仅可查看素材' : undefined"
        data-testid="asset-upload-trigger"
        @click="openUpload">
        <template #icon><IconCloudUpload :size="17" /></template>
        上传素材
      </liquidButton>
    </header>

    <div v-if="!ready" class="libraryState libraryStateCompact" role="status">
      <span class="emptyArt" aria-hidden="true"><IconFolder :size="32" stroke="1.3" /></span>
      <p class="stateTitle">尚未选择项目</p>
      <p class="stateDesc">请先进入一个项目，再查看项目素材库。</p>
    </div>

    <div v-else class="libraryWorkspace">
      <!-- ==================== 文件夹侧栏 ==================== -->
      <aside class="folderPanel" aria-label="文件夹">
        <div class="folderHead">
          <h3 class="folderTitle">文件夹</h3>
          <button
            type="button"
            class="folderAdd"
            aria-label="新建文件夹"
            title="新建文件夹"
            @click="promptCreateFolder(selectedFolderId)">
            <IconFolderPlus :size="16" />
          </button>
        </div>
        <nav class="folderNav" aria-label="文件夹树">
          <button
            type="button"
            class="folderItem"
            :class="{ active: folderFilter === 'all' }"
            :aria-current="folderFilter === 'all' ? 'true' : undefined"
            @click="selectFolder('all')">
            <IconStack2 :size="15" aria-hidden="true" />
            <span class="folderName">全部素材</span>
          </button>
          <button
            type="button"
            class="folderItem"
            :class="{ active: folderFilter === 'root' }"
            :aria-current="folderFilter === 'root' ? 'true' : undefined"
            @click="selectFolder('root')">
            <IconInbox :size="15" aria-hidden="true" />
            <span class="folderName">未分类</span>
          </button>

          <p v-if="foldersLoading && !flatFolders.length" class="folderHint">正在加载文件夹…</p>
          <p v-else-if="foldersError" class="folderHint folderHintError">{{ foldersError }}</p>

          <div
            v-for="entry in flatFolders"
            :key="entry.node.id"
            class="folderRow"
            :style="{ paddingLeft: `${entry.depth * 12}px` }">
            <button
              v-if="entry.hasChildren"
              type="button"
              class="folderCaret"
              :aria-label="entry.expanded ? `折叠 ${entry.node.name}` : `展开 ${entry.node.name}`"
              :aria-expanded="entry.expanded"
              @click="toggleFolder(entry.node.id)">
              <component :is="entry.expanded ? IconChevronDown : IconChevronRight" :size="13" />
            </button>
            <span v-else class="folderCaretSpacer" aria-hidden="true"></span>
            <button
              type="button"
              class="folderItem folderItemTree"
              :class="{ active: folderFilter === entry.node.id }"
              :aria-current="folderFilter === entry.node.id ? 'true' : undefined"
              :title="entry.node.name"
              @click="selectFolder(entry.node.id)">
              <component :is="entry.hasChildren && entry.expanded ? IconFolderOpen : IconFolder" :size="15" aria-hidden="true" />
              <span class="folderName">{{ entry.node.name }}</span>
              <span v-if="entry.node.assetCount" class="folderCount">{{ entry.node.assetCount }}</span>
            </button>
            <span class="folderActions">
              <button
                type="button"
                class="folderAction"
                :aria-label="`在 ${entry.node.name} 中新建子文件夹`"
                title="新建子文件夹"
                @click="promptCreateFolder(entry.node.id)">
                <IconFolderPlus :size="13" />
              </button>
              <button
                type="button"
                class="folderAction"
                :aria-label="`重命名文件夹 ${entry.node.name}`"
                title="重命名"
                @click="promptRenameFolder(entry.node)">
                <IconPencil :size="13" />
              </button>
              <button
                type="button"
                class="folderAction"
                :aria-label="`移动文件夹 ${entry.node.name}`"
                title="移动"
                data-testid="asset-folder-move"
                @click="promptMoveFolder(entry.node)">
                <IconFolderSymlink :size="13" />
              </button>
              <button
                type="button"
                class="folderAction folderActionDanger"
                :aria-label="`删除文件夹 ${entry.node.name}`"
                title="删除"
                @click="promptDeleteFolder(entry.node)">
                <IconTrash :size="13" />
              </button>
            </span>
          </div>
          <p v-if="!foldersLoading && !foldersError && !flatFolders.length" class="folderHint">
            还没有文件夹，点击右上角 + 新建。
          </p>
        </nav>
      </aside>

      <!-- ==================== 主内容 ==================== -->
      <div class="libraryMain">
        <div class="libraryToolbar">
          <div class="viewTabs" role="tablist" aria-label="素材视图">
            <button
              v-for="tab in viewTabs"
              :key="tab.value"
              type="button"
              role="tab"
              class="viewTab"
              :class="{ active: activeView === tab.value }"
              :aria-selected="activeView === tab.value"
              @click="activeView = tab.value">
              <component :is="tab.icon" :size="15" aria-hidden="true" />
              <span>{{ tab.label }}</span>
            </button>
          </div>
          <div class="toolbarRight">
            <div class="searchBox">
              <IconSearch class="searchIcon" :size="16" aria-hidden="true" />
              <input
                v-model="searchInput"
                class="searchInput"
                type="search"
                placeholder="搜索素材名称或标签"
                aria-label="搜索素材"
                autocomplete="off" />
              <button v-if="searchInput" type="button" class="searchClear" aria-label="清除搜索" @click="clearSearch">
                <IconX :size="13" />
              </button>
            </div>
            <select v-model="sort" class="sortSelect" aria-label="排序方式">
              <option v-for="opt in sortOptions" :key="opt.value" :value="opt.value">{{ opt.label }}</option>
            </select>
          </div>
        </div>

        <div class="filterRow">
          <div class="filterGroup" role="group" aria-label="按类型筛选">
            <button
              v-for="type in typeFilters"
              :key="type.value"
              type="button"
              class="filterChip"
              :class="{ active: selectedTypes.includes(type.value) }"
              :aria-pressed="selectedTypes.includes(type.value)"
              @click="toggleType(type.value)">
              <component :is="type.icon" :size="14" aria-hidden="true" />
              {{ type.label }}
            </button>
          </div>
          <div v-if="visibleTagCounts.length" class="filterGroup tagFilterGroup" role="group" aria-label="按标签筛选">
            <button
              v-for="tag in visibleTagCounts"
              :key="tag.name"
              type="button"
              class="filterChip tagChip"
              :class="{ active: selectedTags.includes(tag.name) }"
              :aria-pressed="selectedTags.includes(tag.name)"
              :title="`#${tag.name}`"
              @click="toggleTag(tag.name)">
              <span class="tagName">#{{ tag.name }}</span>
              <span v-if="tag.count > 0" class="tagCount">{{ tag.count }}</span>
            </button>
          </div>
        </div>

        <!-- 加载失败 -->
        <div v-if="loadError" class="libraryState libraryStateError" role="alert">
          <IconAlertCircle :size="30" aria-hidden="true" />
          <p class="stateTitle">素材加载失败</p>
          <p class="stateDesc">{{ loadError }}</p>
          <liquidButton variant="glass" shape="pill" @click="fetchAssets(false)">
            <template #icon><IconRefresh :size="15" /></template>
            重试
          </liquidButton>
        </div>

        <!-- 首次加载骨架 -->
        <div v-else-if="loading && items.length === 0" class="assetGrid" aria-busy="true" aria-label="正在加载素材">
          <div v-for="n in 8" :key="n" class="assetSkeleton">
            <div class="skeletonMedia"></div>
            <div class="skeletonLine skeletonW70"></div>
            <div class="skeletonLine skeletonW45"></div>
          </div>
        </div>

        <!-- 空态 -->
        <div v-else-if="items.length === 0" class="libraryState">
          <span class="emptyArt" aria-hidden="true"><IconPhotoOff :size="34" stroke="1.3" /></span>
          <p class="stateTitle">{{ hasActiveFilters ? "没有找到匹配的素材" : "素材库还是空的" }}</p>
          <p class="stateDesc">
            {{
              hasActiveFilters
                ? "换个关键词或清除筛选条件试试。"
                : "上传第一张图片、一段音视频或文本文件，开始整理你的素材。"
            }}
          </p>
          <div class="stateActions">
            <liquidButton v-if="hasActiveFilters" variant="glass" shape="pill" @click="clearFilters">清除筛选</liquidButton>
            <liquidButton v-else variant="primary" shape="pill" @click="openUpload">
              <template #icon><IconCloudUpload :size="16" /></template>
              上传素材
            </liquidButton>
          </div>
        </div>

        <!-- 素材网格 -->
        <template v-else>
          <div class="assetGrid" :class="{ refreshing: loading }">
            <assetCard
              v-for="asset in items"
              :key="asset.id"
              :asset="asset"
              :busy="busyIds.has(asset.id)"
              @preview="openPreview(asset)"
              @download="downloadAsset(asset)"
              @favorite="toggleFavorite(asset)"
              @move="openAssetMove(asset)" />
          </div>
          <div class="libraryFoot">
            <span class="footCount">共 {{ total }} 个素材 · 已显示 {{ items.length }} 个</span>
            <liquidButton
              v-if="nextCursor"
              variant="glass"
              shape="pill"
              :loading="loadingMore"
              :disabled="loadingMore"
              @click="fetchAssets(true)">
              加载更多
            </liquidButton>
          </div>
        </template>
      </div>
    </div>

    <assetUploadDialog
      v-model="uploadOpen"
      :scope="scope"
      :project-id="projectId ?? null"
      :folder-id="uploadFolderId"
      :folder-label="uploadFolderLabel"
      :project-name="projectName ?? null"
      @uploaded="onUploaded" />

    <assetPreviewDialog
      v-model="previewOpen"
      :asset="previewAsset"
      :scope="scope"
      @updated="onAssetUpdated"
      @deleted="onAssetDeleted" />

    <assetMoveDialog
      v-model="moveOpen"
      :mode="moveMode"
      :target-name="moveTargetName"
      :options="moveOptions"
      :current-target-id="moveCurrentTargetId"
      :busy="moveBusy"
      :error="moveError"
      @confirm="confirmMove" />
  </section>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, watch, ref } from "vue";
import { ElMessage, ElMessageBox } from "element-plus";
import {
  IconAlertCircle,
  IconChevronDown,
  IconChevronRight,
  IconClock,
  IconCloudUpload,
  IconFileText,
  IconFolder,
  IconFolderOpen,
  IconFolderPlus,
  IconFolderSymlink,
  IconInbox,
  IconLayoutGrid,
  IconMusic,
  IconPencil,
  IconPhoto,
  IconPhotoOff,
  IconRefresh,
  IconSearch,
  IconSparkles,
  IconStack2,
  IconStar,
  IconTrash,
  IconVideo,
  IconX,
} from "@tabler/icons-vue";
import liquidButton from "@/components/ui/liquidButton.vue";
import assetCard from "./assetCard.vue";
import assetUploadDialog from "./assetUploadDialog.vue";
import assetPreviewDialog from "./assetPreviewDialog.vue";
import assetMoveDialog from "./assetMoveDialog.vue";
import {
  assetMoveTargets,
  folderMoveTargets,
  folderParentId,
  folderPathLabel,
  type FolderOption,
} from "./assetFolders";
import {
  createFolder,
  deleteFolder,
  getFolderTree,
  listAssets,
  listTags,
  updateAsset,
  updateFolder,
} from "./api";
import type {
  AssetLibraryView,
  AssetMediaType,
  AssetQuery,
  AssetScope,
  AssetSort,
  AssetView,
  FolderNode,
  FolderView,
  TagCount,
} from "./types";
import { describeAssetError, isAssetConflictError } from "./assetErrors";
import { triggerDownload } from "./playback";

const PAGE_SIZE = 24;
const MAX_FOLDER_NAME_LENGTH = 255;
const MAX_VISIBLE_TAG_CHIPS = 16;

const props = defineProps<{
  scope: AssetScope;
  /** 项目作用域必填；个人作用域忽略。 */
  projectId?: number | null;
  /** 当前用户在当前作用域是否有上传权限；未传入时由服务端最终裁决。 */
  canUpload?: boolean;
  /** 当前项目名称，仅用于导入确认区展示目标空间。 */
  projectName?: string | null;
}>();

interface FlatFolder {
  node: FolderNode;
  depth: number;
  hasChildren: boolean;
  expanded: boolean;
}

const items = ref<AssetView[]>([]);
const total = ref(0);
const nextCursor = ref<string | null>(null);
const loading = ref(false);
const loadingMore = ref(false);
const loadError = ref("");

const activeView = ref<AssetLibraryView>("library");
const folderFilter = ref<string>("all");
const selectedTypes = ref<AssetMediaType[]>([]);
const selectedTags = ref<string[]>([]);
const searchInput = ref("");
const appliedSearch = ref("");
const sort = ref<AssetSort>("updated_desc");

const folderTree = ref<FolderNode[]>([]);
const foldersLoading = ref(false);
const foldersError = ref("");
const collapsedFolderIds = ref<Set<string>>(new Set());

const tagCounts = ref<TagCount[]>([]);

const busyIds = ref<Set<string>>(new Set());
const uploadOpen = ref(false);
const uploadFolderId = ref<string | null>(null);
const previewOpen = ref(false);
const previewAsset = ref<AssetView | null>(null);
const moveOpen = ref(false);
const moveMode = ref<"folder" | "asset">("asset");
const moveTarget = ref<FolderView | AssetView | null>(null);
const moveOptions = ref<FolderOption[]>([]);
const moveCurrentTargetId = ref<string | null>(null);
const moveBusy = ref(false);
const moveError = ref("");

let listSeq = 0;
let listAbort: AbortController | null = null;
let foldersSeq = 0;
let tagsSeq = 0;
let searchTimer: ReturnType<typeof setTimeout> | null = null;
let refreshTimer: ReturnType<typeof setTimeout> | null = null;

const isProjectScope = computed(() => props.scope === "project");
const ready = computed(() => !isProjectScope.value || (props.projectId !== null && props.projectId !== undefined));
const canUpload = computed(() => {
  if (!isProjectScope.value) return true;
  return props.canUpload !== false;
});
const selectedFolderId = computed<string | null>(() =>
  folderFilter.value !== "all" && folderFilter.value !== "root" ? folderFilter.value : null,
);
const uploadFolderLabel = computed(() => {
  const id = uploadFolderId.value;
  if (!id) return "根目录（未分类）";
  return folderPathLabel(folderTree.value, id) || "所选文件夹";
});
const moveTargetName = computed(() => {
  const target = moveTarget.value;
  if (!target) return "";
  return moveMode.value === "folder" ? (target as FolderView).name : (target as AssetView).name;
});

const typeFilters: Array<{ value: AssetMediaType; label: string; icon: unknown }> = [
  { value: "image", label: "图片", icon: IconPhoto },
  { value: "video", label: "视频", icon: IconVideo },
  { value: "audio", label: "音频", icon: IconMusic },
  { value: "text", label: "文本", icon: IconFileText },
];

const sortOptions: Array<{ value: AssetSort; label: string }> = [
  { value: "updated_desc", label: "最近更新" },
  { value: "created_desc", label: "最近添加" },
  { value: "name_asc", label: "名称 A → Z" },
  { value: "size_desc", label: "大小从大到小" },
];

const viewTabs = computed<Array<{ value: AssetLibraryView; label: string; icon: unknown }>>(() => {
  const tabs: Array<{ value: AssetLibraryView; label: string; icon: unknown }> = [
    { value: "library", label: "全部素材", icon: IconLayoutGrid },
  ];
  if (isProjectScope.value) tabs.push({ value: "artifacts", label: "项目产物", icon: IconSparkles });
  tabs.push({ value: "favorites", label: "收藏", icon: IconStar });
  tabs.push({ value: "recent", label: "最近使用", icon: IconClock });
  return tabs;
});

const hasActiveFilters = computed(
  () =>
    selectedTypes.value.length > 0 ||
    selectedTags.value.length > 0 ||
    appliedSearch.value.length > 0 ||
    (!isProjectScope.value && folderFilter.value !== "all") ||
    (isProjectScope.value && folderFilter.value !== "all") ||
    activeView.value !== "library",
);

const flatFolders = computed<FlatFolder[]>(() => {
  const out: FlatFolder[] = [];
  const walk = (nodes: FolderNode[], depth: number): void => {
    for (const node of nodes) {
      const children = Array.isArray(node.children) ? node.children : [];
      const hasChildren = children.length > 0;
      const expanded = hasChildren && !collapsedFolderIds.value.has(node.id);
      out.push({ node, depth, hasChildren, expanded });
      if (expanded) walk(children, depth + 1);
    }
  };
  walk(folderTree.value, 0);
  return out;
});

const visibleTagCounts = computed<TagCount[]>(() => {
  const all = tagCounts.value;
  const selected = selectedTags.value.map(name => all.find(tag => tag.name === name) ?? { name, count: 0 });
  const rest = all.filter(tag => !selectedTags.value.includes(tag.name));
  return [...selected, ...rest].slice(0, MAX_VISIBLE_TAG_CHIPS);
});

const queryKey = computed(() =>
  JSON.stringify([
    props.scope,
    props.projectId ?? null,
    activeView.value,
    folderFilter.value,
    [...selectedTypes.value].sort(),
    [...selectedTags.value].sort(),
    appliedSearch.value,
    sort.value,
  ]),
);

function currentQuery(cursor: string | null): AssetQuery {
  return {
    scope: props.scope,
    projectId: props.projectId ?? null,
    folderId: folderFilter.value === "all" ? undefined : folderFilter.value,
    view: activeView.value,
    mediaTypes: selectedTypes.value.length ? [...selectedTypes.value] : undefined,
    tags: selectedTags.value.length ? [...selectedTags.value] : undefined,
    q: appliedSearch.value || undefined,
    sort: sort.value,
    cursor: cursor ?? undefined,
    size: PAGE_SIZE,
  };
}

function folderExists(nodes: FolderNode[], id: string): boolean {
  for (const node of nodes) {
    if (node.id === id) return true;
    if (folderExists(Array.isArray(node.children) ? node.children : [], id)) return true;
  }
  return false;
}

async function fetchAssets(append = false): Promise<void> {
  if (!ready.value) {
    listAbort?.abort();
    items.value = [];
    total.value = 0;
    nextCursor.value = null;
    loadError.value = "";
    loading.value = false;
    loadingMore.value = false;
    return;
  }
  const seq = ++listSeq;
  listAbort?.abort();
  const controller = new AbortController();
  listAbort = controller;
  if (append) loadingMore.value = true;
  else loading.value = true;
  loadError.value = "";
  try {
    const result = await listAssets(currentQuery(append ? nextCursor.value : null), controller.signal);
    if (seq !== listSeq || controller.signal.aborted) return;
    if (append) {
      const existing = new Set(items.value.map(item => item.id));
      items.value = [...items.value, ...result.items.filter(item => !existing.has(item.id))];
    } else {
      items.value = result.items;
    }
    total.value = result.total;
    nextCursor.value = result.nextCursor ?? null;
  } catch (error) {
    if (seq !== listSeq || controller.signal.aborted) return;
    loadError.value = describeAssetError(error, "加载素材失败，请重试");
    if (!append) {
      items.value = [];
      total.value = 0;
      nextCursor.value = null;
    }
  } finally {
    if (seq === listSeq) {
      loading.value = false;
      loadingMore.value = false;
    }
  }
}

async function reloadTags(): Promise<void> {
  if (!ready.value) {
    tagCounts.value = [];
    return;
  }
  const seq = ++tagsSeq;
  try {
    const result = await listTags(props.scope, props.projectId ?? null);
    if (seq !== tagsSeq) return;
    tagCounts.value = result.items;
    const known = new Set(result.items.map(tag => tag.name));
    const pruned = selectedTags.value.filter(tag => known.has(tag));
    if (pruned.length !== selectedTags.value.length) selectedTags.value = pruned;
  } catch {
    // 标签筛选是辅助能力：加载失败不清空已选标签，也不阻塞素材列表。
  }
}

async function reloadFolders(): Promise<void> {
  if (!ready.value) {
    folderTree.value = [];
    foldersError.value = "";
    foldersLoading.value = false;
    return;
  }
  const seq = ++foldersSeq;
  foldersLoading.value = true;
  foldersError.value = "";
  try {
    const tree = await getFolderTree(props.scope, props.projectId ?? null);
    if (seq !== foldersSeq) return;
    const nextTree = Array.isArray(tree.items) ? tree.items : [];
    folderTree.value = nextTree;
    if (selectedFolderId.value && !folderExists(nextTree, selectedFolderId.value)) {
      folderFilter.value = "all";
    }
  } catch (error) {
    if (seq !== foldersSeq) return;
    foldersError.value = describeAssetError(error, "加载文件夹失败");
  } finally {
    if (seq === foldersSeq) foldersLoading.value = false;
  }
}

function toggleFolder(id: string): void {
  const next = new Set(collapsedFolderIds.value);
  if (next.has(id)) next.delete(id);
  else next.add(id);
  collapsedFolderIds.value = next;
}

function selectFolder(filter: string): void {
  folderFilter.value = filter;
}

function toggleType(type: AssetMediaType): void {
  selectedTypes.value = selectedTypes.value.includes(type)
    ? selectedTypes.value.filter(item => item !== type)
    : [...selectedTypes.value, type];
}

function toggleTag(tag: string): void {
  selectedTags.value = selectedTags.value.includes(tag)
    ? selectedTags.value.filter(item => item !== tag)
    : [...selectedTags.value, tag];
}

function clearSearch(): void {
  if (searchTimer) {
    clearTimeout(searchTimer);
    searchTimer = null;
  }
  searchInput.value = "";
  appliedSearch.value = "";
}

function clearFilters(): void {
  clearSearch();
  selectedTypes.value = [];
  selectedTags.value = [];
  folderFilter.value = "all";
  activeView.value = "library";
  sort.value = "updated_desc";
}

function openUpload(): void {
  if (!ready.value || !canUpload.value) return;
  uploadFolderId.value = selectedFolderId.value;
  uploadOpen.value = true;
}

function openPreview(asset: AssetView): void {
  previewAsset.value = asset;
  previewOpen.value = true;
}

function downloadAsset(asset: AssetView): void {
  triggerDownload(asset);
}

function removeFromItems(id: string): void {
  const index = items.value.findIndex(item => item.id === id);
  if (index < 0) return;
  items.value = items.value.filter(item => item.id !== id);
  total.value = Math.max(0, total.value - 1);
}

function applyAssetUpdate(updated: AssetView): void {
  // 在收藏视图取消收藏后，该素材不再属于当前视图。
  if (activeView.value === "favorites" && !updated.favorite) {
    removeFromItems(updated.id);
    void reloadTags();
    return;
  }
  const index = items.value.findIndex(item => item.id === updated.id);
  if (index >= 0) {
    const next = [...items.value];
    next[index] = updated;
    items.value = next;
  }
  if (previewAsset.value?.id === updated.id) previewAsset.value = updated;
  void reloadTags();
}

async function toggleFavorite(asset: AssetView): Promise<void> {
  if (!asset.capabilities.canEdit || busyIds.value.has(asset.id)) return;
  busyIds.value = new Set(busyIds.value).add(asset.id);
  try {
    const updated = await updateAsset(asset.id, { expectedVersion: asset.version, favorite: !asset.favorite });
    applyAssetUpdate(updated);
    ElMessage.success(updated.favorite ? "已加入收藏" : "已取消收藏");
  } catch (error) {
    if (isAssetConflictError(error)) {
      ElMessage.warning("素材已被其他操作更新，已为你刷新列表");
      void fetchAssets(false);
    } else {
      ElMessage.error(describeAssetError(error, "更新收藏失败，请重试"));
    }
  } finally {
    const next = new Set(busyIds.value);
    next.delete(asset.id);
    busyIds.value = next;
  }
}

function onAssetUpdated(updated: AssetView): void {
  applyAssetUpdate(updated);
}

function onAssetDeleted(asset: AssetView): void {
  removeFromItems(asset.id);
  void reloadFolders();
  void reloadTags();
}

function onUploaded(): void {
  if (activeView.value !== "library") activeView.value = "library";
  if (refreshTimer) clearTimeout(refreshTimer);
  refreshTimer = setTimeout(() => {
    refreshTimer = null;
    void fetchAssets(false);
    void reloadFolders();
    void reloadTags();
  }, 120);
}

function validateFolderName(raw: string): string | true {
  const name = raw.trim();
  if (!name) return "文件夹名称不能为空";
  if (name.length > MAX_FOLDER_NAME_LENGTH) return `文件夹名称不能超过 ${MAX_FOLDER_NAME_LENGTH} 个字符`;
  if (/[\\/:*?"<>|\u0000-\u001f]/.test(name)) return "文件夹名称不能包含 \\ / : * ? \" < > | 等字符";
  return true;
}

async function promptCreateFolder(parentId: string | null): Promise<void> {
  let name = "";
  try {
    const result = await ElMessageBox.prompt(
      parentId ? "输入子文件夹名称" : "输入新文件夹名称",
      parentId ? "新建子文件夹" : "新建文件夹",
      {
        confirmButtonText: "创建",
        cancelButtonText: "取消",
        inputPlaceholder: "文件夹名称",
        inputValidator: validateFolderName,
      },
    );
    name = String(result.value ?? "").trim();
  } catch {
    return;
  }
  try {
    const created = await createFolder({
      scope: props.scope,
      projectId: props.projectId ?? undefined,
      parentId,
      name,
    });
    if (parentId) {
      const next = new Set(collapsedFolderIds.value);
      next.delete(parentId);
      collapsedFolderIds.value = next;
    }
    ElMessage.success("文件夹已创建");
    await reloadFolders();
    folderFilter.value = created.id;
  } catch (error) {
    ElMessage.error(describeAssetError(error, "创建文件夹失败，请重试"));
  }
}

async function promptRenameFolder(node: FolderView): Promise<void> {
  let name = "";
  try {
    const result = await ElMessageBox.prompt("输入新的文件夹名称", "重命名文件夹", {
      confirmButtonText: "保存",
      cancelButtonText: "取消",
      inputValue: node.name,
      inputValidator: validateFolderName,
    });
    name = String(result.value ?? "").trim();
  } catch {
    return;
  }
  if (name === node.name) return;
  try {
    await updateFolder(node.id, { name });
    ElMessage.success("文件夹已重命名");
    await reloadFolders();
  } catch (error) {
    ElMessage.error(describeAssetError(error, "重命名文件夹失败，请重试"));
  }
}

async function promptDeleteFolder(node: FolderView): Promise<void> {
  try {
    await ElMessageBox.confirm(
      `确定删除文件夹「${node.name}」？仅空文件夹可以删除，非空时请先移除其中的素材与子文件夹。`,
      "删除文件夹",
      { type: "warning", confirmButtonText: "删除", cancelButtonText: "取消" },
    );
  } catch {
    return;
  }
  try {
    await deleteFolder(node.id);
    ElMessage.success("文件夹已删除");
    if (folderFilter.value === node.id) folderFilter.value = "all";
    await reloadFolders();
    await reloadTags();
  } catch (error) {
    ElMessage.error(describeAssetError(error, "删除文件夹失败，请重试"));
  }
}

function promptMoveFolder(node: FolderView): void {
  moveMode.value = "folder";
  moveTarget.value = node;
  moveCurrentTargetId.value = folderParentId(folderTree.value, node.id);
  moveOptions.value = folderMoveTargets(folderTree.value, node.id);
  moveError.value = "";
  moveOpen.value = true;
}

function openAssetMove(asset: AssetView): void {
  if (!asset.capabilities.canEdit) return;
  moveMode.value = "asset";
  moveTarget.value = asset;
  moveCurrentTargetId.value = asset.folderId ?? null;
  moveOptions.value = assetMoveTargets(folderTree.value);
  moveError.value = "";
  moveOpen.value = true;
}

async function confirmMove(targetId: string | null): Promise<void> {
  const target = moveTarget.value;
  if (!target || moveBusy.value) return;
  const scopeEpoch = `${props.scope}:${props.projectId ?? ""}`;
  const stillCurrent = () => scopeEpoch === `${props.scope}:${props.projectId ?? ""}`;
  moveBusy.value = true;
  moveError.value = "";
  try {
    if (moveMode.value === "folder") {
      const node = target as FolderView;
      await updateFolder(node.id, { parentId: targetId });
      if (!stillCurrent()) return;
      ElMessage.success("文件夹已移动");
      moveOpen.value = false;
      await reloadFolders();
      return;
    }
    const asset = target as AssetView;
    const previousFolder = asset.folderId ?? null;
    const updated = await updateAsset(asset.id, {
      expectedVersion: asset.version,
      folderId: targetId,
    });
    if (!stillCurrent()) return;
    ElMessage.success("素材已移动");
    moveOpen.value = false;
    // 正按原文件夹（或根级）筛选时，移动后的素材不再属于当前列表。
    const inFilteredFolder =
      folderFilter.value !== "all" &&
      (folderFilter.value === "root" ? previousFolder === null : folderFilter.value === previousFolder);
    if (inFilteredFolder && targetId !== previousFolder) {
      removeFromItems(asset.id);
      if (previewAsset.value?.id === asset.id) {
        previewOpen.value = false;
        previewAsset.value = null;
      }
    } else {
      applyAssetUpdate(updated);
    }
    void reloadFolders();
  } catch (error) {
    if (!stillCurrent()) return;
    moveError.value = describeAssetError(
      error,
      moveMode.value === "folder" ? "移动文件夹失败，请重试" : "移动素材失败，请重试",
    );
    if (isAssetConflictError(error)) void reloadFolders();
  } finally {
    moveBusy.value = false;
  }
}

// ------------------------------------------------------------------ 响应式数据加载

/**
 * 作用域切换时同步清空全部属于旧空间的状态（列表、分页游标、筛选、文件夹、标签、选中、预览、
 * 待上传会话与在途请求），并递增各请求序号，使切换前发出的慢响应即使返回也会被丢弃。
 */
function resetScopeState(): void {
  listSeq += 1;
  foldersSeq += 1;
  tagsSeq += 1;
  listAbort?.abort();
  listAbort = null;
  if (refreshTimer) {
    clearTimeout(refreshTimer);
    refreshTimer = null;
  }
  if (searchTimer) {
    clearTimeout(searchTimer);
    searchTimer = null;
  }
  previewOpen.value = false;
  previewAsset.value = null;
  uploadOpen.value = false;
  uploadFolderId.value = null;
  moveOpen.value = false;
  moveTarget.value = null;
  moveOptions.value = [];
  moveCurrentTargetId.value = null;
  moveBusy.value = false;
  moveError.value = "";
  searchInput.value = "";
  appliedSearch.value = "";
  selectedTypes.value = [];
  selectedTags.value = [];
  activeView.value = "library";
  folderFilter.value = "all";
  sort.value = "updated_desc";
  collapsedFolderIds.value = new Set();
  items.value = [];
  total.value = 0;
  nextCursor.value = null;
  loadError.value = "";
  loading.value = false;
  loadingMore.value = false;
  busyIds.value = new Set();
  folderTree.value = [];
  foldersLoading.value = false;
  foldersError.value = "";
  tagCounts.value = [];
  // queryKey 包含作用域与项目 ID：其 watcher 会紧接着以新作用域发起首屏查询。
  void reloadFolders();
  void reloadTags();
}

watch(
  () => [props.scope, props.projectId ?? null] as const,
  () => {
    resetScopeState();
  },
);

watch(
  queryKey,
  () => {
    void fetchAssets(false);
  },
  { immediate: true },
);

watch(searchInput, value => {
  if (searchTimer) clearTimeout(searchTimer);
  searchTimer = setTimeout(() => {
    searchTimer = null;
    appliedSearch.value = value.trim();
  }, 280);
});

watch(previewOpen, open => {
  if (!open) previewAsset.value = null;
});

onBeforeUnmount(() => {
  if (searchTimer) clearTimeout(searchTimer);
  if (refreshTimer) clearTimeout(refreshTimer);
  listAbort?.abort();
});

void reloadFolders();
void reloadTags();

defineExpose({
  /** 供外层在工作台素材库重新显示或保存产物后强制刷新当前作用域。 */
  refresh(): void {
    if (activeView.value !== "library") activeView.value = "library";
    void fetchAssets(false);
    void reloadFolders();
    void reloadTags();
  },
});
</script>

<style scoped lang="scss">
.assetLibrary {
  width: 100%;
  display: flex;
  flex-direction: column;
  gap: 18px;
  color: var(--tf-text);
}

/* ==================== 页头 ==================== */

.libraryHero {
  display: flex;
  align-items: flex-end;
  justify-content: space-between;
  gap: 24px;
  padding: 4px 2px 2px;
}

.heroText {
  min-width: 0;
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.heroEyebrow {
  display: inline-flex;
  align-items: center;
  gap: 7px;
  font-size: 11.5px;
  font-weight: 600;
  letter-spacing: 0.08em;
  text-transform: uppercase;
  color: var(--tf-text-3);
}

.eyebrowDot {
  width: 6px;
  height: 6px;
  border-radius: 999px;
  background: var(--tf-accent);
  box-shadow: 0 0 0 3px color-mix(in srgb, var(--tf-accent) 18%, transparent);
}

.heroTitle {
  margin: 0;
  font-size: clamp(22px, 1.4vw + 12px, 30px);
  font-weight: 680;
  letter-spacing: -0.02em;
  line-height: 1.2;
  color: var(--tf-text);
}

.heroSubtitle {
  margin: 0;
  font-size: 13px;
  line-height: 1.55;
  color: var(--tf-text-2);
}

/* ==================== 布局 ==================== */

.libraryWorkspace {
  display: grid;
  grid-template-columns: 224px minmax(0, 1fr);
  gap: 18px;
  align-items: start;
}

/* ==================== 文件夹侧栏 ==================== */

.folderPanel {
  position: sticky;
  top: 0;
  display: flex;
  flex-direction: column;
  gap: 8px;
  padding: 14px 10px 12px;
  border-radius: var(--tf-r-card, 20px);
  border: 1px solid var(--tf-line);
  background: var(--tf-glass-card);
  box-shadow:
    inset 0 1px 0 var(--tf-specular-top),
    var(--tf-shadow-card);
  backdrop-filter: blur(20px) saturate(1.15);
  -webkit-backdrop-filter: blur(20px) saturate(1.15);
}

.folderHead {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 0 6px 2px 8px;
}

.folderTitle {
  margin: 0;
  font-size: 12px;
  font-weight: 600;
  letter-spacing: 0.04em;
  color: var(--tf-text-3);
}

.folderAdd {
  width: 26px;
  height: 26px;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  border-radius: 8px;
  border: 1px solid transparent;
  background: transparent;
  color: var(--tf-text-2);
  cursor: pointer;
  transition:
    color 140ms ease,
    background-color 140ms ease,
    border-color 140ms ease;
}

.folderAdd:hover {
  color: var(--tf-text);
  background: var(--tf-glass-inset);
  border-color: var(--tf-line);
}

.folderNav {
  display: flex;
  flex-direction: column;
  gap: 2px;
  max-height: min(58vh, 560px);
  overflow-y: auto;
  padding-right: 2px;
}

.folderItem {
  display: flex;
  align-items: center;
  gap: 8px;
  width: 100%;
  min-height: 32px;
  padding: 0 9px;
  border-radius: 10px;
  border: 1px solid transparent;
  background: transparent;
  color: var(--tf-text-2);
  font-size: 13px;
  text-align: left;
  cursor: pointer;
  transition:
    color 140ms ease,
    background-color 140ms ease;
}

.folderItem:hover {
  color: var(--tf-text);
  background: var(--tf-glass-inset);
}

.folderItem.active {
  color: var(--tf-accent);
  background: var(--tf-accent-soft);
}

.folderName {
  flex: 1;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.folderCount {
  flex: none;
  font-size: 11px;
  color: var(--tf-text-3);
  font-variant-numeric: tabular-nums;
}

.folderRow {
  display: flex;
  align-items: center;
  gap: 1px;
  min-width: 0;
  border-radius: 10px;
}

.folderRow:hover {
  background: var(--tf-glass-inset);
}

.folderRow .folderItemTree {
  flex: 1;
  min-width: 0;
  width: auto;
  padding-left: 3px;
}

.folderRow .folderItemTree:hover,
.folderRow .folderItemTree.active {
  background: transparent;
}

.folderRow .folderItemTree.active {
  color: var(--tf-accent);
}

.folderCaret,
.folderCaretSpacer {
  flex: none;
  width: 18px;
  height: 26px;
}

.folderCaret {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  border: none;
  border-radius: 6px;
  background: transparent;
  color: var(--tf-text-3);
  cursor: pointer;
}

.folderCaret:hover {
  color: var(--tf-text);
  background: var(--tf-glass-card);
}

.folderActions {
  flex: none;
  display: inline-flex;
  align-items: center;
  gap: 1px;
  padding-right: 3px;
  opacity: 0;
  transition: opacity 140ms ease;
}

.folderRow:hover .folderActions,
.folderRow:focus-within .folderActions {
  opacity: 1;
}

.folderAction {
  width: 22px;
  height: 22px;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  border: none;
  border-radius: 6px;
  background: transparent;
  color: var(--tf-text-3);
  cursor: pointer;
}

.folderAction:hover {
  color: var(--tf-text);
  background: var(--tf-glass-card);
}

.folderActionDanger:hover {
  color: #e5484d;
  background: color-mix(in srgb, #e5484d 10%, transparent);
}

.folderHint {
  margin: 6px 8px 2px;
  font-size: 12px;
  line-height: 1.5;
  color: var(--tf-text-3);
}

.folderHintError {
  color: #e5484d;
}

/* ==================== 主区域 ==================== */

.libraryMain {
  min-width: 0;
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.libraryToolbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
}

.viewTabs {
  display: inline-flex;
  align-items: center;
  gap: 2px;
  padding: 3px;
  border-radius: 999px;
  border: 1px solid var(--tf-line);
  background: var(--tf-glass-card);
  box-shadow: inset 0 1px 0 var(--tf-specular-top);
}

.viewTab {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  height: 30px;
  padding: 0 12px;
  border-radius: 999px;
  border: none;
  background: transparent;
  color: var(--tf-text-2);
  font-size: 12.5px;
  font-weight: 500;
  white-space: nowrap;
  cursor: pointer;
  transition:
    color 150ms ease,
    background-color 150ms ease,
    box-shadow 150ms ease;
}

.viewTab:hover {
  color: var(--tf-text);
}

.viewTab.active {
  color: var(--tf-text);
  background: var(--tf-accent-soft);
  box-shadow: inset 0 0 0 1px color-mix(in srgb, var(--tf-accent) 34%, transparent);
}

.viewTab.active :deep(svg),
.viewTab.active svg {
  color: var(--tf-accent);
}

.toolbarRight {
  display: flex;
  align-items: center;
  gap: 8px;
  flex: 1;
  justify-content: flex-end;
  min-width: 0;
}

.searchBox {
  position: relative;
  display: flex;
  align-items: center;
  flex: 0 1 280px;
  min-width: 170px;
}

.searchIcon {
  position: absolute;
  left: 11px;
  color: var(--tf-text-3);
  pointer-events: none;
}

.searchInput {
  width: 100%;
  height: 34px;
  padding: 0 30px 0 33px;
  border-radius: 999px;
  border: 1px solid var(--tf-line);
  background: var(--tf-glass-card);
  color: var(--tf-text);
  font-size: 12.5px;
  outline: none;
  transition: border-color 140ms ease;
  appearance: none;
}

.searchInput::-webkit-search-cancel-button {
  display: none;
}

.searchInput::placeholder {
  color: var(--tf-text-3);
}

.searchInput:focus {
  border-color: color-mix(in srgb, var(--tf-accent) 55%, transparent);
}

.searchClear {
  position: absolute;
  right: 6px;
  width: 22px;
  height: 22px;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  border: none;
  border-radius: 999px;
  background: transparent;
  color: var(--tf-text-3);
  cursor: pointer;
}

.searchClear:hover {
  color: var(--tf-text);
  background: var(--tf-glass-inset);
}

.sortSelect {
  height: 34px;
  padding: 0 26px 0 12px;
  border-radius: 999px;
  border: 1px solid var(--tf-line);
  background: var(--tf-glass-card);
  color: var(--tf-text-2);
  font-size: 12.5px;
  cursor: pointer;
  outline: none;
  appearance: none;
  background-image:
    linear-gradient(45deg, transparent 50%, var(--tf-text-3) 50%),
    linear-gradient(135deg, var(--tf-text-3) 50%, transparent 50%);
  background-position:
    calc(100% - 15px) 15px,
    calc(100% - 11px) 15px;
  background-size:
    4px 4px,
    4px 4px;
  background-repeat: no-repeat;
}

.sortSelect:hover,
.sortSelect:focus {
  border-color: color-mix(in srgb, var(--tf-accent) 45%, var(--tf-line));
  color: var(--tf-text);
}

.sortSelect option {
  background: var(--tf-bg-elevated, #1b1e27);
  color: var(--tf-text, #f3f5f9);
}

/* ==================== 筛选行 ==================== */

.filterRow {
  display: flex;
  align-items: center;
  gap: 10px 14px;
  flex-wrap: wrap;
}

.filterGroup {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}

.tagFilterGroup {
  flex: 1;
  min-width: 0;
  flex-wrap: nowrap;
  overflow-x: auto;
  padding-bottom: 2px;
  scrollbar-width: thin;
}

.filterChip {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  height: 28px;
  padding: 0 11px;
  border-radius: 999px;
  border: 1px solid var(--tf-line);
  background: var(--tf-glass-card);
  color: var(--tf-text-2);
  font-size: 12px;
  white-space: nowrap;
  cursor: pointer;
  transition:
    color 140ms ease,
    background-color 140ms ease,
    border-color 140ms ease;
}

.filterChip:hover {
  color: var(--tf-text);
  border-color: color-mix(in srgb, var(--tf-accent) 34%, var(--tf-line));
}

.filterChip.active {
  color: var(--tf-accent);
  border-color: color-mix(in srgb, var(--tf-accent) 50%, transparent);
  background: var(--tf-accent-soft);
}

.tagChip {
  max-width: 180px;
}

.tagName {
  overflow: hidden;
  text-overflow: ellipsis;
}

.tagCount {
  font-size: 10.5px;
  color: var(--tf-text-3);
  font-variant-numeric: tabular-nums;
}

.filterChip.active .tagCount {
  color: var(--tf-accent);
}

/* ==================== 状态 ==================== */

.libraryState {
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 8px;
  min-height: 320px;
  padding: 44px 24px;
  border-radius: var(--tf-r-card, 20px);
  border: 1px dashed var(--tf-line);
  background: color-mix(in srgb, var(--tf-glass-card) 70%, transparent);
  text-align: center;
}

.libraryStateCompact {
  min-height: 220px;
}

.stateTitle {
  margin: 6px 0 0;
  font-size: 15px;
  font-weight: 600;
  color: var(--tf-text);
}

.stateDesc {
  margin: 0;
  max-width: 420px;
  font-size: 12.5px;
  line-height: 1.6;
  color: var(--tf-text-2);
  word-break: break-word;
}

.stateActions {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-top: 10px;
}

.emptyArt {
  width: 72px;
  height: 72px;
  display: grid;
  place-items: center;
  border-radius: 24px;
  background: var(--tf-glass-inset);
  color: var(--tf-text-3);
  box-shadow: inset 0 1px 0 var(--tf-specular-top);
}

.libraryStateError {
  border-style: solid;
  color: #e5484d;
}

/* ==================== 网格 ==================== */

.assetGrid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(206px, 1fr));
  gap: 14px;
  transition: opacity 160ms ease;
}

.assetGrid.refreshing {
  opacity: 0.55;
}

.assetSkeleton {
  display: flex;
  flex-direction: column;
  gap: 8px;
  padding: 8px 8px 12px;
  border-radius: var(--tf-r-card, 20px);
  border: 1px solid var(--tf-line);
  background: var(--tf-glass-card);
}

.skeletonMedia {
  aspect-ratio: 4 / 3;
  border-radius: 14px;
  background: linear-gradient(
    100deg,
    var(--tf-glass-inset) 30%,
    color-mix(in srgb, var(--tf-glass-card) 86%, var(--tf-text) 8%) 50%,
    var(--tf-glass-inset) 70%
  );
  background-size: 220% 100%;
  animation: skeletonShimmer 1.4s ease-in-out infinite;
}

.skeletonLine {
  height: 10px;
  margin-left: 4px;
  border-radius: 999px;
  background: var(--tf-glass-inset);
}

.skeletonW70 {
  width: 70%;
}

.skeletonW45 {
  width: 45%;
}

@keyframes skeletonShimmer {
  0% {
    background-position: 100% 0;
  }
  100% {
    background-position: -100% 0;
  }
}

.libraryFoot {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 6px 2px 4px;
}

.footCount {
  font-size: 12px;
  color: var(--tf-text-3);
  font-variant-numeric: tabular-nums;
}

@media (prefers-reduced-motion: reduce) {
  .skeletonMedia {
    animation: none;
  }

  .folderAction,
  .filterChip,
  .viewTab,
  .folderItem {
    transition-duration: 0.01ms !important;
  }
}
</style>
