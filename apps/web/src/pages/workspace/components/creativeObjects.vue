<template>
  <section class="creativeObjects" aria-label="创作对象">
    <details open>
      <summary>画布 <el-button size="small" text @click.stop.prevent="change('createCanvas')">新建画布</el-button></summary>
      <div v-for="item in objects.canvases" :key="item.id" class="objectRow">
        <button class="entry" :aria-current="item.id === canvasId ? 'true' : undefined" @click="emit('canvas', item.id)">
          <icon-vector :size="16" /><span>{{ item.name }}</span><small>{{ dateText(item.updatedAt) }}</small>
        </button>
        <el-dropdown trigger="click">
          <button class="entryMenu" :aria-label="'管理画布 ' + item.name">···</button>
          <template #dropdown>
            <el-dropdown-menu>
              <el-dropdown-item @click="change('renameCanvas', item.id, item.name)">重命名</el-dropdown-item>
              <el-dropdown-item @click="change('duplicateCanvas', item.id)">复制</el-dropdown-item>
              <el-dropdown-item :disabled="objects.canvases.length === 1" @click="change('removeCanvas', item.id, item.name)">删除</el-dropdown-item>
            </el-dropdown-menu>
          </template>
        </el-dropdown>
      </div>
      <small v-if="objects.canvases.length === 1" class="help">项目至少保留一张画布</small>
    </details>
    <details open>
      <summary>剧本与文档 <el-button size="small" text @click.stop.prevent="change('createDoc')">新建文档</el-button></summary>
      <input v-model="query" type="search" placeholder="搜索标题和正文" aria-label="搜索剧本与文档" />
      <div v-for="item in objects.documents" :key="item.id" class="objectRow">
        <button class="entry" :aria-current="item.id === docId ? 'true' : undefined" @click="emit('document', item.id)">
          <icon-file-text :size="16" /><span>{{ item.title }}<small v-if="item.excerpt">{{ item.excerpt }}</small></span>
        </button>
        <el-dropdown trigger="click">
          <button class="entryMenu" :aria-label="'管理文档 ' + item.title">···</button>
          <template #dropdown>
            <el-dropdown-menu>
              <el-dropdown-item @click="change('renameDoc', item.id, item.title)">重命名</el-dropdown-item>
              <el-dropdown-item @click="change('removeDoc', item.id, item.title)">删除</el-dropdown-item>
            </el-dropdown-menu>
          </template>
        </el-dropdown>
      </div>
      <small v-if="query && !objects.documents.length" class="help">没有匹配的文档</small>
    </details>
  </section>
</template>

<script setup lang="ts">
import { ref, watch } from "vue";
import { ElMessage, ElMessageBox } from "element-plus";
import { IconFileText, IconVector } from "@tabler/icons-vue";
import { canvasApi } from "@/lib/canvasApi";
import { documentApi } from "@/lib/documentApi";
import { useCreativeObjectsStore } from "@/stores/creativeObjects";
import { assetError, dateText } from "@/pages/assets/assetDisplay";

const props = defineProps<{ projectId: number; canvasId: string; docId: string; flush: () => Promise<void> }>();
const emit = defineEmits<{ canvas: [id: string]; document: [id: string]; removed: [kind: "canvas" | "document", id: string] }>();
const store = useCreativeObjectsStore();
const objects = store.projectFor(props.projectId);
const canvas = canvasApi(props.projectId);
const docs = documentApi(props.projectId);
const query = ref(objects.query);
let busy = false;
type Action = "createCanvas" | "renameCanvas" | "duplicateCanvas" | "removeCanvas" | "createDoc" | "renameDoc" | "removeDoc";
watch(query, (value, _old, cleanup) => {
  const timer = window.setTimeout(() => void loadDocuments(value), 230);
  cleanup(() => clearTimeout(timer));
});

async function loadDocuments(value = query.value) {
  try { await store.loadDocuments(props.projectId, value.trim()); }
  catch (error) { ElMessage.error(assetError(error)); }
}

async function change(action: Action, id = "", title = "") {
  if (busy) return;
  busy = true;
  const isCanvas = action.endsWith("Canvas");
  const type = isCanvas ? "画布" : "文档";
  try {
    if (action.startsWith("remove")) {
      if (isCanvas && objects.canvases.length <= 1) return;
      if (!await ElMessageBox.confirm(`删除「${title}」？`, `删除${type}`, { type: "warning", confirmButtonText: "删除", cancelButtonText: "取消" }).catch(() => false)) return;
      await props.flush();
      await (isCanvas ? canvas.remove(id) : docs.remove(id));
      if (isCanvas) await store.loadCanvases(props.projectId);
      else await loadDocuments();
      emit("removed", isCanvas ? "canvas" : "document", id);
      return;
    }
    if (action === "duplicateCanvas") {
      await props.flush();
      const copy = await canvas.duplicate(id);
      await store.loadCanvases(props.projectId);
      emit("canvas", copy.id);
      return;
    }
    const answer = await ElMessageBox.prompt("", (title ? "重命名" : "新建") + type, {
      inputValue: title, inputPlaceholder: type + "名称",
      inputValidator: value => !!value?.trim() && value.trim().length <= (isCanvas ? 120 : 160) || "请输入有效的名称",
      confirmButtonText: "确定", cancelButtonText: "取消",
    }).catch(() => null);
    if (!answer) return;
    const name = answer.value.trim();
    if (action === "createCanvas") {
      const item = await canvas.create(name);
      await store.loadCanvases(props.projectId);
      emit("canvas", item.id);
    } else if (action === "createDoc") {
      const item = await docs.create(name);
      query.value = "";
      await loadDocuments();
      emit("document", item.id);
    } else if (isCanvas) {
      await canvas.update(id, { name });
      await store.loadCanvases(props.projectId);
    } else {
      await docs.rename(id, name);
      await loadDocuments();
    }
  } catch (error) { ElMessage.error(assetError(error)); }
  finally { busy = false; }
}

void loadDocuments();
</script>

<style scoped lang="scss">
.creativeObjects {
  overflow: auto;
  padding: 12px;
  details {
    margin-bottom: 12px;
    summary { color: var(--tf-text); cursor: pointer; padding-left: 4px; }
    input { width: 100%; padding: 8px; border: 1px solid var(--tf-line); border-radius: 8px; color: var(--tf-text); background: var(--tf-inset); }
    .help { color: var(--tf-text-2); display: block; margin: 6px; }
    .objectRow {
      display: flex; align-items: center; gap: 2px; margin-top: 4px;
      button {
        cursor: pointer; color: var(--tf-text); background: transparent; border: 0; border-radius: 8px;
        &:hover { background: var(--tf-panel-3); }
        &[aria-current="true"] { color: var(--tf-accent); background: var(--tf-accent-soft); }
      }
      .entry {
        display: flex; flex-wrap: wrap; align-items: center; text-align: left; flex: 1; min-width: 0; gap: 5px; padding: 6px;
        span { min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
        small { display: block; color: var(--tf-text-2); width: 100%; font-size: 11px; }
      }
      .entryMenu { min-width: 26px; height: 28px; }
    }
  }
}
</style>
