<template>
  <el-dialog
    v-model="visible"
    :title="instance ? `ComfyUI 工作流：${instance.name}` : 'ComfyUI 工作流'"
    width="min(880px, calc(100vw - 32px))"
    alignCenter
    appendToBody
    destroyOnClose>
    <div v-if="instance" class="workflowsManager">
      <div class="instanceSummaryBar">
        <div class="summaryMeta">
          <el-tag size="small" :type="instance.scope === 'public' ? 'primary' : 'info'" effect="plain">
            {{ instance.scope === "public" ? "公共实例" : "个人实例" }}
          </el-tag>
          <el-tag size="small" :type="getComfyUiStatusMeta(instance.lastCheckStatus).type" effect="light">
            {{ getComfyUiStatusMeta(instance.lastCheckStatus).label }}
          </el-tag>
          <el-text size="small" type="info">{{ instance.endpointUrl }}</el-text>
        </div>
        <div class="summaryActions">
          <el-button :icon="IconDownload" @click="presetInstallVisible = true">安装内置预设</el-button>
          <el-button type="primary" :icon="IconPlus" @click="openImportEditor">导入 ComfyUI API JSON</el-button>
        </div>
      </div>

      <el-tabs v-model="activeTab" class="instanceDetailTabs">
        <el-tab-pane label="工作流" name="workflows">
          <div class="workflowsTabBody">
            <el-alert v-if="loadError" :title="loadError" type="error" :closable="false" showIcon />

            <div v-if="loading" class="loadingState">
              <el-text type="info">正在加载工作流...</el-text>
            </div>

            <div v-else-if="workflows.length === 0" class="emptyWorkflows">
              <el-empty description="该实例尚未注册 ComfyUI 工作流，请先导入 API 格式 JSON" :imageSize="56" />
            </div>

            <div v-else class="workflowList">
        <el-card
          v-for="wf in workflows"
          :key="wf.id"
          class="workflowCard"
          shadow="never"
          :data-workflow-id="wf.id">
          <div class="workflowCardHeader">
            <div class="workflowTitleBlock">
              <div class="workflowHeading">
                <span class="workflowTitle">{{ wf.name }}</span>
                <el-tag size="small" :type="wf.scope === 'public' ? 'primary' : 'info'" effect="plain">
                  {{ wf.scope === "public" ? "公共" : "个人" }}
                </el-tag>
                <el-tag size="small" effect="plain">{{ getMediaTypeLabel(wf.mediaType) }} · {{ wf.generationMode }}</el-tag>
                <el-tag
                  size="small"
                  :type="wf.status === 'published' ? 'success' : 'warning'"
                  effect="light">
                  {{ wf.status === "published" ? `已发布 v${wf.publishedVersionNumber}` : "草稿" }}
                </el-tag>
                <el-tag v-if="wf.hasUnpublishedChanges" size="small" type="warning" effect="plain">有未发布修改</el-tag>
              </div>
              <el-text size="small" type="info">模型 ID：{{ wf.modelId }}</el-text>
            </div>

            <div class="workflowToggle">
              <el-tooltip
                :content="wf.canToggleEnabled ? '控制该模型是否在我的画布和助手目录中可见' : '请先通过验证并发布工作流'"
                placement="top">
                <el-switch
                  :modelValue="wf.enabled"
                  :disabled="!wf.canToggleEnabled || togglingId === wf.id"
                  activeText="已启用"
                  inactiveText="未启用"
                  @update:modelValue="(val: string | number | boolean) => toggleEnabled(wf, Boolean(val))" />
              </el-tooltip>
            </div>
          </div>

          <el-alert
            v-if="wf.lastValidation && !wf.lastValidation.valid && wf.lastValidation.errors?.length"
            class="validationAlert"
            :title="`最近验证失败：${wf.lastValidation.errors[0]?.message || '存在配置错误'}`"
            type="error"
            :closable="false"
            showIcon />

          <div class="workflowCardFooter">
            <div class="workflowMetaInfo">
              <el-text size="small" type="info">
                自定义参数 {{ wf.draftDefinition?.inputs?.customParameters?.length ?? 0 }} 项 ·
                绑定 {{ wf.draftDefinition?.bindings?.length ?? 0 }} 项
              </el-text>
            </div>
            <el-space wrap>
              <el-button
                v-if="wf.canEdit"
                text
                :icon="IconEdit"
                @click="openEditWorkflow(wf)">
                编辑草稿
              </el-button>
              <el-button
                v-if="wf.canEdit"
                text
                :icon="IconCheck"
                :loading="validatingId === wf.id"
                @click="runValidate(wf)">
                验证
              </el-button>
              <el-button
                v-if="wf.canPublish"
                text
                type="primary"
                :icon="IconUpload"
                :loading="publishingId === wf.id"
                @click="runPublish(wf)">
                发布
              </el-button>
              <el-button
                v-if="wf.canEdit || wf.status === 'published'"
                text
                :icon="IconPlayerPlay"
                @click="openDryRun(wf, wf.canEdit)">
                试运行
              </el-button>
              <el-button
                v-if="wf.scope === 'public' && wf.canCopy"
                text
                :icon="IconCopy"
                :loading="copyingId === wf.id"
                @click="copyWorkflow(wf)">
                复制为个人
              </el-button>
              <el-popconfirm
                v-if="wf.canDelete"
                title="确定删除此工作流？"
                confirmButtonText="删除"
                cancelButtonText="取消"
                @confirm="removeWorkflow(wf)">
                <template #reference>
                  <el-button text type="danger" :icon="IconTrash" :loading="deletingId === wf.id">删除</el-button>
                </template>
              </el-popconfirm>
            </el-space>
          </div>
        </el-card>
            </div>
          </div>
        </el-tab-pane>

        <el-tab-pane label="任务队列" name="tasks">
          <comfyUiTaskQueuePanel :instance="instance" :active="visible && activeTab === 'tasks'" />
        </el-tab-pane>
      </el-tabs>
    </div>

    <comfyUiWorkflowEditorDialog
      v-if="instance"
      v-model="editorVisible"
      :instance="instance"
      :workflow="editingWorkflow"
      @saved="onWorkflowMutated"
      @published="onWorkflowPublished"
      @dryRun="(wf) => openDryRun(wf, true)" />

    <comfyUiPresetInstallDialog
      v-if="instance"
      v-model="presetInstallVisible"
      :instance="instance"
      :existingWorkflows="workflows"
      @installed="onPresetInstalled" />

    <comfyUiWorkflowDryRunDialog
      v-model="dryRunVisible"
      :workflow="dryRunWorkflow"
      :useDraft="dryRunUseDraft" />
  </el-dialog>
</template>

<script setup lang="ts">
import { defineAsyncComponent, ref, watch } from "vue";
import { ElMessage } from "element-plus";
import {
  IconCheck,
  IconCopy,
  IconDownload,
  IconEdit,
  IconPlayerPlay,
  IconPlus,
  IconTrash,
  IconUpload,
} from "@tabler/icons-vue";
import { extractApiError, getComfyUiStatusMeta, type ComfyUiInstance } from "./comfyUiApi";
import {
  copyComfyUiWorkflowToPersonal,
  deleteComfyUiWorkflow,
  getMediaTypeLabel,
  listComfyUiWorkflows,
  publishComfyUiWorkflow,
  setComfyUiWorkflowEnabled,
  validateComfyUiWorkflow,
  type ComfyUiWorkflow,
} from "./comfyUiWorkflowApi";
import { invalidateNodeModels } from "@/nodes/nodeCore/nodeAi";
import comfyUiTaskQueuePanel from "./comfyUiTaskQueuePanel.vue";

const comfyUiWorkflowEditorDialog = defineAsyncComponent(() => import("./comfyUiWorkflowEditorDialog.vue"));
const comfyUiWorkflowDryRunDialog = defineAsyncComponent(() => import("./comfyUiWorkflowDryRunDialog.vue"));
const comfyUiPresetInstallDialog = defineAsyncComponent(() => import("./comfyUiPresetInstallDialog.vue"));

const visible = defineModel<boolean>({ required: true });
const props = defineProps<{
  instance?: ComfyUiInstance;
  initialTab?: "workflows" | "tasks";
}>();
const emit = defineEmits<{ changed: [] }>();

const activeTab = ref<"workflows" | "tasks">("workflows");
const workflows = ref<ComfyUiWorkflow[]>([]);
const loading = ref(false);
const loadError = ref("");
const togglingId = ref("");
const validatingId = ref("");
const publishingId = ref("");
const copyingId = ref("");
const deletingId = ref("");

const editorVisible = ref(false);
const editingWorkflow = ref<ComfyUiWorkflow | undefined>();
const presetInstallVisible = ref(false);
const dryRunVisible = ref(false);
const dryRunWorkflow = ref<ComfyUiWorkflow | undefined>();
const dryRunUseDraft = ref(true);

watch(
  [visible, () => props.instance?.id, () => props.initialTab],
  ([open]) => {
    if (open && props.instance) {
      activeTab.value = props.initialTab === "tasks" ? "tasks" : "workflows";
      void loadWorkflows();
    }
  },
  { immediate: true },
);

function notifyCatalogChanged() {
  invalidateNodeModels("media");
  window.dispatchEvent(new Event("toonflow:provider-config-changed"));
  emit("changed");
}

async function loadWorkflows() {
  if (!props.instance) return;
  loading.value = true;
  loadError.value = "";
  try {
    workflows.value = await listComfyUiWorkflows(props.instance.id);
  } catch (error) {
    loadError.value = extractApiError(error, "读取工作流列表失败");
  } finally {
    loading.value = false;
  }
}

function openImportEditor() {
  editingWorkflow.value = undefined;
  editorVisible.value = true;
}

function openEditWorkflow(wf: ComfyUiWorkflow) {
  editingWorkflow.value = wf;
  editorVisible.value = true;
}

function openDryRun(wf: ComfyUiWorkflow, useDraft: boolean) {
  dryRunWorkflow.value = wf;
  dryRunUseDraft.value = useDraft;
  dryRunVisible.value = true;
}

function onWorkflowMutated(updated: ComfyUiWorkflow) {
  upsertWorkflowInList(updated);
}

function onWorkflowPublished(updated: ComfyUiWorkflow) {
  upsertWorkflowInList(updated);
  notifyCatalogChanged();
}

function onPresetInstalled() {
  void loadWorkflows();
  notifyCatalogChanged();
}

function upsertWorkflowInList(updated: ComfyUiWorkflow) {
  const idx = workflows.value.findIndex((item) => item.id === updated.id);
  if (idx >= 0) {
    workflows.value[idx] = updated;
  } else {
    workflows.value.push(updated);
  }
}

async function toggleEnabled(wf: ComfyUiWorkflow, enabled: boolean) {
  togglingId.value = wf.id;
  try {
    const updated = await setComfyUiWorkflowEnabled(wf.id, enabled);
    upsertWorkflowInList(updated);
    notifyCatalogChanged();
    ElMessage.success(enabled ? "已启用工作流" : "已停用工作流");
  } catch (error) {
    ElMessage.error(extractApiError(error, "切换启用状态失败"));
  } finally {
    togglingId.value = "";
  }
}

async function runValidate(wf: ComfyUiWorkflow) {
  validatingId.value = wf.id;
  try {
    const res = await validateComfyUiWorkflow(wf.id);
    upsertWorkflowInList(res.workflow);
    if (res.validation.valid) {
      ElMessage.success("工作流验证通过");
    } else {
      ElMessage.warning(res.validation.errors[0]?.message || "工作流验证未通过");
    }
  } catch (error) {
    ElMessage.error(extractApiError(error, "验证工作流失败"));
  } finally {
    validatingId.value = "";
  }
}

async function runPublish(wf: ComfyUiWorkflow) {
  publishingId.value = wf.id;
  try {
    const res = await publishComfyUiWorkflow(wf.id);
    upsertWorkflowInList(res.workflow);
    notifyCatalogChanged();
    ElMessage.success(`工作流已发布为版本 v${res.version.versionNumber}`);
  } catch (error) {
    ElMessage.error(extractApiError(error, "发布工作流失败"));
    await loadWorkflows();
  } finally {
    publishingId.value = "";
  }
}

async function copyWorkflow(wf: ComfyUiWorkflow) {
  copyingId.value = wf.id;
  try {
    const copy = await copyComfyUiWorkflowToPersonal(wf.id);
    upsertWorkflowInList(copy);
    ElMessage.success("已复制为个人工作流草稿");
  } catch (error) {
    ElMessage.error(extractApiError(error, "复制为个人工作流失败"));
  } finally {
    copyingId.value = "";
  }
}

async function removeWorkflow(wf: ComfyUiWorkflow) {
  deletingId.value = wf.id;
  try {
    await deleteComfyUiWorkflow(wf.id);
    workflows.value = workflows.value.filter((item) => item.id !== wf.id);
    notifyCatalogChanged();
    ElMessage.success("工作流已删除");
  } catch (error) {
    ElMessage.error(extractApiError(error, "删除工作流失败"));
  } finally {
    deletingId.value = "";
  }
}
</script>

<style scoped lang="scss">
.workflowsManager {
  display: flex;
  flex-direction: column;
  gap: 14px;
  min-height: 240px;

  .instanceSummaryBar {
    display: flex;
    align-items: center;
    justify-content: space-between;
    flex-wrap: wrap;
    gap: 10px;
    padding: 10px 12px;
    border-radius: var(--el-border-radius-base);
    background: var(--el-fill-color-light);

    .summaryMeta {
      display: flex;
      align-items: center;
      flex-wrap: wrap;
      gap: 8px;
    }
  }

  .loadingState,
  .emptyWorkflows {
    padding: 24px 0;
    text-align: center;
  }

  .workflowList {
    display: flex;
    flex-direction: column;
    gap: 10px;
    max-height: 58vh;
    overflow-y: auto;
  }

  .workflowCard {
    .workflowCardHeader {
      display: flex;
      align-items: flex-start;
      justify-content: space-between;
      gap: 12px;

      .workflowTitleBlock {
        display: flex;
        flex-direction: column;
        gap: 4px;

        .workflowHeading {
          display: flex;
          align-items: center;
          flex-wrap: wrap;
          gap: 6px;

          .workflowTitle {
            font-size: 14px;
            font-weight: 600;
            color: var(--el-text-color-primary);
          }
        }
      }
    }

    .validationAlert {
      margin-top: 10px;
    }

    .workflowCardFooter {
      display: flex;
      align-items: center;
      justify-content: space-between;
      flex-wrap: wrap;
      gap: 10px;
      margin-top: 12px;
      padding-top: 10px;
      border-top: 1px solid var(--el-border-color-lighter);
    }
  }
}
</style>
