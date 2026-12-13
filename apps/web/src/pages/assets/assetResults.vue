<template>
  <div ref="results" class="assetResults" :class="{ listView: compact }" @keydown="navigate">
    <div v-if="compact" class="columnNames">
      <span>资产名称</span><span>标签</span><span>文件夹</span><span>分辨率 / 时长</span><span>大小</span><span>创建时间</span><span>操作</span>
    </div>
    <article v-for="item in state.items" :key="item.id" class="assetCard" :class="{ selected: selected.includes(item.id) }"
      :draggable="!state.trash" @dragstart="startDrag($event, item.id)" @dragend="emit('drag', '')">
      <button class="open" :aria-label="(batch ? '选择 ' : '预览 ') + displayName(item.name)" :aria-pressed="batch ? selected.includes(item.id) : undefined"
        @click="batch ? emit('toggle', item.id) : emit('preview', item)">
        <assetPreview :item="item" :compact="compact" />
        <span class="caption" :title="displayName(item.name)">
          <span>{{ displayName(item.name) }}</span>
          <small v-if="compact">{{ mediaNames[item.mediaType] }}</small>
        </span>
        <span v-if="batch" class="check"><icon-check v-if="selected.includes(item.id)" :size="14" /></span>
        <template v-if="state.trash">
          <span class="days" :class="{ expiring: item.remainingDays !== null && item.remainingDays <= 3 }">
            {{ item.remainingDays === null ? "—" : item.remainingDays === 0 ? "今日到期" : "剩余 " + item.remainingDays + " 天" }}
          </span>
          <span class="deleted">{{ item.deletedByName || "—" }} · {{ dateText(item.deletedAt) }} 删除</span>
        </template>
        <template v-else>
          <span class="label" :title="item.tags.map(tag => tag.name).join('、')">
            <template v-if="item.tags[0]">
              <span class="tagDot" :style="{ backgroundColor: tagColor(item.tags[0]) }" />
              <span>{{ item.tags[0].name }}</span><small v-if="item.tags.length > 1">+{{ item.tags.length - 1 }}</small>
            </template>
            <template v-else>{{ mediaNames[item.mediaType] }}</template>
          </span>
          <template v-if="compact">
            <span class="folder" :title="folderTrail(folders, item.folderId)">{{ folders.find(folder => folder.id === item.folderId)?.name || "根目录" }}</span>
            <span>{{ item.mediaType === "audio" ? duration(item.durationMs) : resolution(item) + (item.mediaType === "video" ? " · " + duration(item.durationMs) : "") }}</span>
            <span>{{ fileSize(item.byteSize) }}</span>
            <span>{{ dateText(item.createdAt) }}</span>
          </template>
          <span v-else class="size">{{ resolution(item) }} · {{ fileSize(item.byteSize) }}</span>
        </template>
      </button>
      <div v-if="state.trash && !batch" class="trashActions">
        <button @click="emit('restore', [item.id])"><icon-restore :size="16" />还原</button>
        <button @click="emit('purge', [item.id])"><icon-trash :size="16" />彻底删除</button>
      </div>
      <div v-else-if="!state.trash && !batch" class="more">
        <el-dropdown trigger="click">
          <button class="iconAction" :aria-label="'管理 ' + displayName(item.name)"><icon-dots :size="18" /></button>
          <template #dropdown>
            <el-dropdown-menu>
              <el-dropdown-item @click="emit('preview', item)">查看详情</el-dropdown-item>
              <el-dropdown-item v-if="item.scope === 'personal'" @click="emit('chooseProject', item.id)">添加到项目</el-dropdown-item>
              <el-dropdown-item @click="emit('organize', 'move', [item.id])">移动到…</el-dropdown-item>
              <el-dropdown-item @click="emit('organize', 'tags', [item.id])">管理标签</el-dropdown-item>
              <el-dropdown-item divided @click="emit('remove', [item.id])">移入回收站</el-dropdown-item>
            </el-dropdown-menu>
          </template>
        </el-dropdown>
      </div>
    </article>
  </div>
</template>

<script setup lang="ts">
import { computed, ref } from "vue";
import { IconCheck, IconDots, IconRestore, IconTrash } from "@tabler/icons-vue";
import type { AssetItemVO, AssetFolder } from "@/lib/assetsApi";
import type { LibraryState } from "@/stores/assetLibrary";
import { dateText, displayName, duration, fileSize, folderTrail, mediaNames, resolution, tagColor } from "./assetDisplay";
import assetPreview from "./assetPreview.vue";

const props = defineProps<{ state: LibraryState; folders: AssetFolder[]; batch: boolean; selected: string[] }>();
const emit = defineEmits<{
  chooseProject: [id: string]; toggle: [id: string]; preview: [item: AssetItemVO]; drag: [id: string];
  organize: [action: "move" | "tags", ids: string[]]; remove: [ids: string[]]; restore: [ids: string[]]; purge: [ids: string[]];
}>();
const compact = computed(() => !props.state.trash && props.state.view === "list");
const results = ref<HTMLElement>();

function startDrag(event: DragEvent, id: string) {
  if (!event.dataTransfer || props.state.trash) return;
  event.dataTransfer.effectAllowed = "move";
  event.dataTransfer.setData("application/x-takeone-asset", id);
  emit("drag", id);
}

function navigate(event: KeyboardEvent) {
  if (!results.value || !(event.target instanceof HTMLButtonElement) || !event.target.classList.contains("open")) return;
  const buttons = Array.from(results.value.querySelectorAll<HTMLButtonElement>(".open"));
  const columns = compact.value ? 1 : getComputedStyle(results.value).gridTemplateColumns.split(" ").length;
  const offsets: Record<string, number> = { ArrowLeft: -1, ArrowRight: 1, ArrowUp: -columns, ArrowDown: columns };
  if (!offsets[event.key]) return;
  event.preventDefault();
  buttons[buttons.indexOf(event.target) + offsets[event.key]]?.focus();
}
</script>

<style scoped lang="scss">
.assetResults {
  display: grid;
  gap: 10px;
  grid-template-columns: repeat(var(--columns), minmax(0, 1fr));
  .assetCard {
    position: relative;
    min-width: 0;
    overflow: hidden;
    border: 1px solid var(--tf-line);
    border-radius: 10px;
    background: var(--tf-panel);
    &:hover { border-color: var(--tf-text-3); }
    &.selected, &:focus-within { border-color: var(--tf-accent); box-shadow: 0 0 0 3px var(--tf-accent-soft); }
    .open {
      display: grid;
      grid-template-columns: 1fr auto;
      gap: 6px 8px;
      width: 100%;
      padding: 0 0 12px;
      color: var(--tf-text-2);
      font-size: 12px;
      text-align: left;
      align-items: center;
      .assetPreview { grid-column: 1 / -1; margin-bottom: 4px; border-radius: 8px; }
      .caption, .deleted, .folder, .caption > span, .label > span:last-of-type {
        min-width: 0;
        overflow: hidden;
        white-space: nowrap;
        text-overflow: ellipsis;
      }
      .caption {
        padding-left: 12px;
        grid-column: 1 / -1;
        padding-right: 42px;
        font-weight: 500;
        font-size: 13.5px;
        color: var(--tf-text);
        line-height: 20px;
        &:has(~ .days) { grid-column: 1; padding-right: 0; }
      }
      .days { grid-column: 2; padding-right: 12px; text-align: right; &.expiring { color: var(--tf-warning); } }
      .deleted { grid-column: 1 / -1; padding: 0 12px; }
      .label { display: flex; align-items: center; min-width: 0; gap: 6px; padding-left: 12px; }
      .size { font-size: 11.5px; padding-right: 12px; }
      .check { position: absolute; top: 12px; left: 12px; display: grid; place-items: center; width: 18px; height: 18px; border: 1px solid white; background: var(--tf-scrim); border-radius: 5px; }
    }
    &.selected .check { background: var(--tf-accent); border-color: var(--tf-accent); color: var(--tf-cta-text); }
    .more { position: absolute; bottom: 31px; right: 7px; display: flex; }
    .trashActions {
      display: flex;
      justify-content: space-between;
      border-top: 1px solid var(--tf-line);
      margin: 0 12px;
      padding: 8px 0;
      button { display: flex; align-items: center; gap: 6px; padding: 6px; &:first-child { color: var(--tf-accent); } &:last-child svg { color: var(--tf-danger); } }
    }
  }
  &.listView {
    display: block;
    --listColumns: 28% 12% 14% 16% 9% 16% 5%;
    .columnNames, .assetCard .open {
      display: grid;
      grid-template-columns: var(--listColumns);
      align-items: center;
      gap: 0;
      padding: 0 12px;
    }
    .columnNames {
      height: 40px;
      background: var(--tf-panel-2);
      border-radius: 8px;
      color: var(--tf-text-2);
      font-size: 12px;
    }
    .assetCard {
      border-radius: 0;
      border-color: transparent;
      border-bottom-color: var(--tf-line);
      background: var(--tf-bg);
      &.selected, &:focus-within { background: var(--tf-accent-soft); }
      .open {
        height: 52px;
        .assetPreview { width: 64px; grid-row: 1; grid-column: 1; margin: 0; border-radius: 6px; }
        .caption { grid-row: 1; grid-column: 1; display: grid; padding: 0 10px 0 76px; small { color: var(--tf-text-2); font-weight: 400; } }
        .label, .folder { padding: 0 12px 0 0; }
        .check { top: 16px; left: 18px; }
      }
      .more { bottom: 10px; right: 3%; }
    }
  }
}
</style>
