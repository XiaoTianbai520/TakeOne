<template>
  <section class="documentEditor">
    <header>
      <h2>{{ title }}</h2>
      <span role="status">{{ saving ? "正在保存…" : failed ? "保存失败" : dirty ? "未保存" : ready ? "已保存" : "" }}</span>
      <el-button :disabled="!ready" @click="exportDocument">导出</el-button>
      <el-button type="primary" :disabled="!dirty || !!conflict || saving" @click="save">保存</el-button>
    </header>
    <saveConflictBanner v-if="conflict" :label="title" :reloading="reloading" @reload="reload" @dismiss="conflict = 'dismissed'"
      v-show="conflict !== 'dismissed'" />
    <el-button v-if="conflict === 'dismissed'" text @click="conflict = 'stale'">查看版本冲突</el-button>
    <el-alert v-if="error" :title="error" type="error" :closable="false" />
    <el-button v-if="loadFailed" @click="load">重新载入</el-button>
    <markdownEditor v-if="ready && docType === 'markdown'" v-model="draft" :readonly="reloading" ariaLabel="编辑文档" />
    <textarea v-else-if="ready" v-model="draft" aria-label="编辑文档" :readonly="reloading" />
  </section>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from "vue";
import axios from "axios";
import { ElMessage, ElMessageBox } from "element-plus";
import { documentApi, type DocumentDetail } from "@/lib/documentApi";
import saveFile from "@/lib/saveFile";
import saveConflictBanner from "@/components/saveConflictBanner.vue";
import markdownEditor from "@/nodes/textNode/markdownEditor.vue";

const props = defineProps<{ projectId: number; docId: string; title: string }>();
const api = documentApi(props.projectId);
const draft = ref("");
const saved = ref("");
const revision = ref("");
const docType = ref<DocumentDetail["docType"]>("markdown");
const ready = computed(() => !!revision.value);
const dirty = computed(() => ready.value && draft.value !== saved.value);
const saving = ref(false);
const reloading = ref(false);
const conflict = ref<"" | "stale" | "dismissed">("");
const error = ref("");
const failed = ref(false);
const loadFailed = ref(false);
let pending: Promise<void> | undefined;
let timer: ReturnType<typeof setTimeout>;
let disposed = false;

watch(draft, () => {
  clearTimeout(timer);
  if (dirty.value && !conflict.value) timer = setTimeout(save, 550);
});
onMounted(load);
onBeforeUnmount(() => { disposed = true; clearTimeout(timer); });

async function load() {
  reloading.value = true;
  error.value = "";
  loadFailed.value = false;
  try {
    const item = await api.get(props.docId);
    if (disposed) return;
    saved.value = draft.value = item.content;
    revision.value = item.revision;
    docType.value = item.docType;
    conflict.value = "";
    failed.value = false;
  } catch { error.value = "文档加载失败"; loadFailed.value = true; }
  finally { reloading.value = false; }
}

async function reload() {
  if (dirty.value && !await ElMessageBox.confirm("载入最新版本将放弃当前未保存的修改。", "载入最新版本", {
    confirmButtonText: "载入", cancelButtonText: "取消", type: "warning",
  }).catch(() => false)) return;
  await load();
}

async function flush() {
  clearTimeout(timer);
  if (pending) await pending;
  while (dirty.value && !disposed) {
    if (conflict.value) {
      conflict.value = "stale";
      throw new Error("请先处理文档版本冲突");
    }
    const text = draft.value;
    saving.value = true;
    pending = api.save(props.docId, text, revision.value).then(result => {
      revision.value = result.revision;
      saved.value = text;
      failed.value = false;
      error.value = "";
    }).catch((failure: unknown) => {
      if (axios.isAxiosError(failure) && failure.response?.status === 409 && failure.response.data?.data?.code === "ESTALE") {
        conflict.value = "stale";
        throw new Error("请先处理文档版本冲突");
      }
      failed.value = true;
      error.value = "无法保存文档，请重试";
      throw new Error(error.value);
    }).finally(() => { saving.value = false; pending = undefined; });
    await pending;
  }
}

function save() { void flush().catch(() => undefined); }
async function exportDocument() {
  try { await saveFile(new Blob([draft.value], { type: "text/plain;charset=utf-8" }), props.title + (docType.value === "markdown" ? ".md" : ".txt")); }
  catch { ElMessage.error("文档导出失败"); }
}

async function refreshAfterAgentEdit() {
  if (!ready.value || reloading.value || disposed) return;
  if (dirty.value || pending) {
    clearTimeout(timer);
    conflict.value = "stale";
    return;
  }
  const previous = revision.value;
  try {
    const item = await api.get(props.docId);
    if (disposed || revision.value !== previous || item.revision === previous) return;
    if (dirty.value || pending) { clearTimeout(timer); conflict.value = "stale"; }
    else {
      saved.value = draft.value = item.content;
      revision.value = item.revision;
      error.value = "";
      failed.value = false;
    }
  } catch { if (!disposed) ElMessage.warning("无法刷新文档，请重新打开"); }
}

defineExpose({ flush, dirty, refreshAfterAgentEdit });
</script>

<style scoped lang="scss">
.documentEditor {
  flex: 1; min-width: 0; min-height: 0; display: flex; flex-direction: column; background: var(--tf-panel);
  header {
    display: flex; align-items: center; gap: 10px; padding: 12px 20px; border-bottom: 1px solid var(--tf-line);
    h2 { flex: 1; margin: 0; font-size: 17px; font-weight: 600; }
    span { color: var(--tf-text-2); }
  }
  textarea {
    flex: 1; min-height: 0; resize: none; padding: 20px 24px; font: inherit; line-height: 1.8;
    color: var(--tf-text); background: var(--tf-panel); border: 0;
  }
  :deep(.nodeMarkdownEditor) { flex: 1; min-height: 0; }
}
</style>
