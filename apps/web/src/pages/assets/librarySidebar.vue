<template>
  <aside class="librarySidebar" :class="{ collapsed }">
    <div class="scopeTitle">
      <template v-if="!collapsed">个人资产库 <icon-lock :size="15" /></template>
      <button class="iconAction" :aria-label="collapsed ? '展开分类' : '收起分类'" :aria-expanded="!collapsed" @click="collapsed = !collapsed">
        <icon-layout-sidebar :size="18" />
      </button>
    </div>
    <template v-if="!collapsed">
      <button class="navItem" :class="{ active: !state.trash && !state.filters.folderId }" @click="selectFolder()">
        <icon-library-photo :size="19" />全部资产
      </button>
      <div class="catalog">
        <button v-if="state.catalogFailed" class="secondary" @click="store.loadCatalog(state)">分类加载失败，重试</button>
        <section>
          <div class="sectionTitle">文件夹<button class="iconAction" aria-label="新建文件夹" @click="editFolder()"><icon-folder-plus :size="18" /></button></div>
          <div v-for="folder in visibleFolders" :key="folder.id" class="folderRow" :class="{ active: !state.trash && state.filters.folderId === folder.id, dropTarget: hoverId === folder.id }"
            :style="{ paddingLeft: (folder.depth - 1) * 16 + 'px' }" @dragover="dragOver($event, folder.id)" @dragleave="hoverId = ''" @drop="dropAssets($event, folder.id)">
            <button v-if="folder.children.length" class="toggle" :aria-label="(closed.has(folder.id) ? '展开' : '收起') + folder.name" :aria-expanded="!closed.has(folder.id)"
              @click="closed.has(folder.id) ? closed.delete(folder.id) : closed.add(folder.id)">
              <icon-chevron-right v-if="closed.has(folder.id)" :size="14" /><icon-chevron-down v-else :size="14" />
            </button>
            <span v-else class="toggle" />
            <button class="folderName" :title="folder.name" @click="selectFolder(folder.id)">
              <icon-folder-open v-if="folder.children.length && !closed.has(folder.id)" :size="18" /><icon-folder v-else :size="18" />
              <span>{{ folder.name }}</span>
            </button>
            <span class="count">{{ folder.assetCount }}</span>
            <el-dropdown trigger="click">
              <button class="iconAction menuButton" :aria-label="'管理文件夹 ' + folder.name"><icon-dots :size="16" /></button>
              <template #dropdown>
                <el-dropdown-menu>
                  <el-dropdown-item :disabled="folder.depth >= 5" @click="editFolder(undefined, folder)">新建子文件夹</el-dropdown-item>
                  <el-dropdown-item @click="editFolder(folder)">重命名</el-dropdown-item>
                  <el-dropdown-item @click="startMove(folder)">移动到…</el-dropdown-item>
                  <el-dropdown-item divided @click="startDelete(folder)">删除文件夹</el-dropdown-item>
                </el-dropdown-menu>
              </template>
            </el-dropdown>
          </div>
        </section>
        <section>
          <div class="sectionTitle">标签<button class="iconAction" aria-label="新建标签" @click="editTag()"><icon-plus :size="18" /></button></div>
          <div v-for="tag in state.tags" :key="tag.id" class="tagRow" :class="{ custom: tag.scope !== 'preset', active: !state.trash && state.filters.tagIds.includes(tag.id) }">
            <button :title="tag.name" :aria-pressed="!state.trash && state.filters.tagIds.includes(tag.id)" @click="toggleTag(tag.id)">
              <span v-if="tag.scope === 'preset'" class="tagDot" :style="{ backgroundColor: tagColor(tag) }" />
              <icon-tag v-else :size="15" :color="tagColor(tag)" />
              <span class="tagName">{{ tag.name }}</span>
              <icon-check v-if="!state.trash && state.filters.tagIds.includes(tag.id)" :size="16" />
            </button>
            <el-dropdown v-if="tag.scope !== 'preset'" trigger="click">
              <button class="iconAction" :aria-label="'管理标签 ' + tag.name"><icon-dots :size="16" /></button>
              <template #dropdown>
                <el-dropdown-menu>
                  <el-dropdown-item @click="editTag(tag)">重命名</el-dropdown-item>
                  <el-dropdown-item @click="deleteTag(tag)">删除标签</el-dropdown-item>
                </el-dropdown-menu>
              </template>
            </el-dropdown>
          </div>
        </section>
      </div>
      <div class="trashEntry">
        <button class="navItem" :class="{ active: state.trash }" @click="state.trash = true"><icon-trash :size="18" />回收站</button>
      </div>
    </template>
    <el-dialog v-model="dialogOpen" :title="moving ? '移动文件夹' : '删除文件夹'" width="496px" alignCenter :closeOnClickModal="false">
      <template v-if="target">
        <p v-if="moving">将「{{ target.name }}」移至以下位置，最多嵌套 5 层。</p>
        <p v-else>将删除「{{ target.name }}」及所有子文件夹。以下选择适用于各层文件夹中的全部活跃资产。</p>
        <el-select v-if="moving" v-model="parentId" aria-label="选择上级文件夹">
          <el-option label="根目录" value="" />
          <el-option v-for="folder in destinations" :key="folder.id" :label="folderTrail(folders, folder.id)" :value="folder.id" />
        </el-select>
        <el-radio-group v-else v-model="mode">
          <el-radio value="dissolve">仅解散文件夹，所有资产移到「{{ folders.find(folder => folder.id === target?.parentId)?.name ?? "根目录" }}」</el-radio>
          <el-radio value="trash">资产一并移入回收站，保留 30 天</el-radio>
        </el-radio-group>
      </template>
      <template #footer>
        <el-button @click="dialogOpen = false">取消</el-button>
        <el-button :type="moving ? 'primary' : 'danger'" :loading="busy" :disabled="moving && parentId === (target?.parentId ?? '')" @click="submitFolder">
          {{ moving ? "移动" : mode === "trash" ? "移入回收站" : "解散文件夹" }}
        </el-button>
      </template>
    </el-dialog>
  </aside>
</template>

<script setup lang="ts">
import { computed, ref } from "vue";
import { ElMessage, ElMessageBox } from "element-plus";
import { IconCheck, IconChevronDown, IconChevronRight, IconDots, IconFolder, IconFolderOpen, IconFolderPlus, IconLayoutSidebar, IconLibraryPhoto, IconLock, IconPlus, IconTag, IconTrash } from "@tabler/icons-vue";
import { assetsApi, type AssetFolder, type AssetTag } from "@/lib/assetsApi";
import { useAssetLibraryStore, type LibraryState } from "@/stores/assetLibrary";
import { assetError, flattenFolders, folderTrail, tagColor } from "./assetDisplay";

const { state, folders } = defineProps<{ state: LibraryState; folders: AssetFolder[] }>();
const emit = defineEmits<{ refresh: []; dropAssets: [folderId: string] }>();
const store = useAssetLibraryStore();
const collapsed = ref(false);
const closed = ref(new Set<string>());
const hoverId = ref("");
const target = ref<AssetFolder>();
const parentId = ref("");
const mode = ref<"dissolve" | "trash">("dissolve");
const dialogOpen = ref(false);
const moving = ref(false);
const busy = ref(false);

const visibleFolders = computed(() => {
  const hidden = new Set<string>();
  return folders.filter(folder => {
    if (folder.parentId && (hidden.has(folder.parentId) || closed.value.has(folder.parentId))) {
      hidden.add(folder.id);
      return false;
    }
    return true;
  });
});

const subtree = computed(() => target.value ? flattenFolders([target.value]) : []);
const destinations = computed(() => {
  if (!target.value) return [];
  const height = Math.max(...subtree.value.map(folder => folder.depth)) - target.value.depth + 1;
  const ids = new Set(subtree.value.map(folder => folder.id));
  return folders.filter(folder => !ids.has(folder.id) && folder.depth + height <= 5);
});

function selectFolder(id?: string) {
  state.trash = false;
  state.filters.folderId = id;
}

function toggleTag(id: string) {
  state.trash = false;
  const ids = state.filters.tagIds;
  state.filters.tagIds = ids.includes(id) ? ids.filter(value => value !== id) : [...ids, id];
}

function dragOver(event: DragEvent, id: string) {
  if (!event.dataTransfer?.types.includes("application/x-takeone-asset")) return;
  event.preventDefault();
  hoverId.value = id;
}

function dropAssets(event: DragEvent, id: string) {
  hoverId.value = "";
  if (!event.dataTransfer?.types.includes("application/x-takeone-asset")) return;
  event.preventDefault();
  emit("dropAssets", id);
}

async function askName(kind: string, max: number, original?: string) {
  const answer = await ElMessageBox.prompt("", (original ? "重命名" : "新建") + kind, {
    inputValue: original, inputPlaceholder: "请输入" + kind + "名称", confirmButtonText: "确定", cancelButtonText: "取消",
    inputValidator: value => !!value?.trim() && value.trim().length <= max || `名称需要 1 到 ${max} 个字符`,
  }).catch(() => null);
  return answer?.value.trim();
}

async function editFolder(folder?: AssetFolder, parent?: AssetFolder) {
  if (parent && parent.depth >= 5) return;
  const name = await askName("文件夹", 80, folder?.name);
  if (!name || name === folder?.name) return;
  try {
    if (folder) await assetsApi.updateFolder(folder.id, { name });
    else await assetsApi.createFolder(state.library, name, parent?.id);
    if (parent) closed.value.delete(parent.id);
    ElMessage.success(folder ? "文件夹已重命名" : "文件夹已创建");
    emit("refresh");
  } catch (error) { ElMessage.error(assetError(error)); }
}

function startMove(folder: AssetFolder) {
  target.value = folder;
  moving.value = true;
  parentId.value = folder.parentId ?? "";
  dialogOpen.value = true;
}

function startDelete(folder: AssetFolder) {
  target.value = folder;
  moving.value = false;
  mode.value = "dissolve";
  dialogOpen.value = true;
}

async function submitFolder() {
  const folder = target.value;
  if (!folder || busy.value) return;
  busy.value = true;
  try {
    if (moving.value) {
      await assetsApi.updateFolder(folder.id, { parentId: parentId.value || null });
      closed.value.delete(parentId.value);
    } else {
      await assetsApi.deleteFolder(folder.id, mode.value);
      if (subtree.value.some(item => item.id === state.filters.folderId)) selectFolder(folder.parentId ?? undefined);
    }
    dialogOpen.value = false;
    ElMessage.success(moving.value ? "文件夹已移动" : "文件夹已删除");
    emit("refresh");
  } catch (error) { ElMessage.error(assetError(error)); }
  finally { busy.value = false; }
}

async function editTag(tag?: AssetTag) {
  const name = await askName("标签", 40, tag?.name);
  if (!name || name === tag?.name) return;
  try {
    if (tag) await assetsApi.updateTag(tag.id, name);
    else await assetsApi.createTag(state.library, name);
    ElMessage.success(tag ? "标签已重命名" : "标签已创建");
    emit("refresh");
  } catch (error) { ElMessage.error(assetError(error)); }
}

async function deleteTag(tag: AssetTag) {
  const confirmed = await ElMessageBox.confirm(`删除「${tag.name}」会解除所有关联，资产仍将保留。`, "删除标签", {
    type: "warning", confirmButtonText: "删除", cancelButtonText: "取消",
  }).catch(() => false);
  if (!confirmed) return;
  try {
    await assetsApi.deleteTag(tag.id);
    state.filters.tagIds = state.filters.tagIds.filter(id => id !== tag.id);
    ElMessage.success("标签已删除");
    emit("refresh");
  } catch (error) { ElMessage.error(assetError(error)); }
}
</script>

<style scoped lang="scss">
.librarySidebar {
  display: flex;
  flex-direction: column;
  flex: none;
  width: 250px;
  height: 100%;
  padding: 24px 16px 20px;
  border-right: 1px solid var(--tf-line-soft);
  background: var(--tf-chrome);
  &.collapsed { width: 64px; padding-inline: 6px; }
  .scopeTitle, .sectionTitle, .folderRow, .tagRow, button { display: flex; align-items: center; }
  .scopeTitle {
    height: 48px;
    padding: 0 4px 0 12px;
    gap: 8px;
    margin-bottom: 10px;
    font-size: 17px;
    font-weight: 600;
    svg { color: var(--tf-text-2); }
  }
  .iconAction { margin-left: auto; }
  .navItem {
    width: 100%;
    height: 38px;
    padding: 0 12px;
    gap: 10px;
    font-size: 14px;
    flex: none;
  }
  .catalog {
    flex: 1;
    min-height: 0;
    overflow: auto;
    margin-block: 20px;
    scrollbar-width: thin;
    section {
      padding: 10px 0 16px;
      border-top: 1px solid var(--tf-line);
      .sectionTitle { height: 36px; padding: 0 4px 0 12px; font-size: 12px; color: var(--tf-text-2); }
      .folderRow, .tagRow {
        height: 36px;
        padding-right: 4px;
        border-radius: 8px;
        color: var(--tf-message-text);
        &:hover { background: var(--tf-panel-3); }
        button { height: 100%; color: inherit; &:hover { background: transparent; } }
        :deep(svg) { flex: none; }
        .toggle { justify-content: center; width: 24px; flex: none; padding: 0; }
        .folderName, > button:not(.toggle) {
          min-width: 0;
          flex: 1;
          gap: 10px;
          padding: 0;
          span:not(.tagDot) { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
        }
        .count { color: var(--tf-text-2); font-size: 12px; margin-right: 8px; }
        &:not(:hover):not(:focus-within) .menuButton { width: 0; overflow: hidden; padding: 0; }
        &:hover .count, &:focus-within .count { display: none; }
        &.dropTarget { outline: 1px solid var(--tf-accent); outline-offset: -1px; }
      }
      .tagRow {
        padding-left: 14px;
        height: 33px;
        .tagName { margin-right: auto; }
        .tagDot { margin: 0 4px; }
        &.custom:not(.custom + .custom) { margin-top: 10px; border-top: 1px solid var(--tf-line); }
      }
    }
  }
  .trashEntry { border-top: 1px solid var(--tf-line); padding-top: 16px; }
  .navItem.active, .catalog section .active { background: var(--tf-accent-soft); color: var(--tf-accent); }
}
</style>
