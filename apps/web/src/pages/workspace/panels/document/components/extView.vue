<template>
  <section class="extView" :aria-label="context.resource.label" @keydown.ctrl.s.capture.prevent="save" @keydown.meta.s.capture.prevent="save">
    <div v-if="context.error || runtimeError || session.conflict" class="extError" :class="{ conflictPanel: session.conflict && !context.error && !runtimeError }" role="alert">
      <span>{{ context.error || runtimeError || `「${context.resource.label}」已在其他位置被修改，本次保存已拒绝；你的修改仍保留在编辑器中。` }}</span>
      <span class="errorActions">
        <el-button v-if="session.conflict" type="warning" size="small" @click="reloadDisk">载入服务器版本</el-button>
        <el-button v-if="context.dirty && session.extension.text" text size="small" @click="saveCopy">另存副本</el-button>
        <el-button v-if="runtimeError || (!context.dirty && !session.conflict) || !session.component" text size="small" @click="retry">重试</el-button>
      </span>
    </div>
    <div v-loading="context.loading" class="extContent">
      <component v-if="session.component && !runtimeError" :is="session.component" :context="context" />
    </div>
  </section>
</template>

<script setup lang="ts">
import { computed, onErrorCaptured, onBeforeUnmount, ref } from "vue";
import { ElMessage, ElMessageBox } from "element-plus";
import type { IDockviewPanelProps } from "dockview-vue";
import type { EditorParams } from "../documentSession";
import { documentError } from "../documentSession";

const props = defineProps<{ params: IDockviewPanelProps<EditorParams> }>();
const session = computed(() => props.params.params.session);
const visible = ref(props.params.api.isVisible);
const visibility = props.params.api.onDidVisibilityChange(event => { visible.value = event.isVisible; });
onBeforeUnmount(() => visibility.dispose());
const context = computed(() => new Proxy(session.value.context, {
  get(target, key, receiver) {
    if (key === "location") return props.params.params.view.location;
    if (key === "active") return visible.value && target.active;
    return Reflect.get(target, key, receiver);
  },
}));
const runtimeError = ref("");
onErrorCaptured(error => { runtimeError.value = error instanceof Error ? error.message : String(error); return false; });
function save() { void context.value.flushSave().catch(() => {}); }
function retry() {
  if (runtimeError.value) { runtimeError.value = ""; return; }
  if (context.value.dirty) save();
  else {
    session.value.ready = session.value.load();
    void session.value.ready.catch(() => {});
  }
}
async function reloadDisk() {
  try {
    await ElMessageBox.confirm("将用服务器版本替换当前未保存修改。需要保留当前内容时，请先另存副本。", "载入服务器版本", { type: "warning", confirmButtonText: "载入", cancelButtonText: "取消" });
    await session.value.reloadDisk();
  } catch (error) { if (error !== "cancel" && error !== "close") ElMessage.error(documentError(error)); }
}
async function saveCopy() {
  try {
    const path = context.value.resource.path;
    const dot = path.lastIndexOf(".");
    const suggested = dot > path.lastIndexOf("/") ? `${path.slice(0, dot)} 副本${path.slice(dot)}` : `${path} 副本`;
    const { value } = await ElMessageBox.prompt("输入工作区内的相对路径，不会覆盖同名文件。", "另存副本", { inputValue: suggested, inputValidator: value => !!value?.trim() || "请输入文件路径", confirmButtonText: "保存", cancelButtonText: "取消" });
    await context.value.files.write(value.trim(), context.value.text, true);
    ElMessage.success("副本已保存");
  } catch (error) { if (error !== "cancel" && error !== "close") ElMessage.error(documentError(error)); }
}
</script>

<style scoped lang="scss">
.extView {
  display: flex;
  flex-direction: column;
  width: 100%;
  height: 100%;
  min-height: 0;
  background: var(--el-bg-color);
  .extError {
    display: flex;
    flex: none;
    align-items: center;
    justify-content: space-between;
    gap: 12px;
    padding: 8px 12px;
    color: var(--el-color-danger);
    background: var(--el-color-danger-light-9);
    font-size: 12px;
    line-height: 1.6;
    overflow-wrap: anywhere;
    /* 冲突与运行时异常使用不同的视觉层级：警示色、常驻直到载入最新版本。 */
    &.conflictPanel {
      color: var(--tf-text);
      background: color-mix(in srgb, var(--tf-warning) 14%, var(--tf-panel));
      border-bottom: 1px solid color-mix(in srgb, var(--tf-warning) 45%, transparent);
    }
    .errorActions { display: flex; flex-shrink: 0; flex-wrap: wrap; gap: 4px; }
  }
  .extContent { flex: 1; min-width: 0; min-height: 0; overflow: hidden; }
}
</style>
