<template>
  <div class="taskQueuePanel">
    <div class="queueToolbar">
      <div class="queueSummary">
        <el-text size="small" type="info">仅显示您本人在当前实例上的排队、生成中与近期任务</el-text>
        <el-tag v-if="activeCount > 0" size="small" type="primary" effect="light" class="numericMeta">
          进行中 {{ activeCount }}
        </el-tag>
      </div>
      <el-button text :icon="IconRefresh" :loading="loading" @click="loadTasks()">刷新队列</el-button>
    </div>

    <el-alert v-if="loadError" :title="loadError" type="error" :closable="false" showIcon />

    <div v-if="loading && tasks.length === 0" class="loadingState">
      <el-text type="info">正在加载任务队列...</el-text>
    </div>

    <div v-else-if="tasks.length === 0" class="emptyTasks">
      <el-empty description="当前实例暂无您的生成任务" :imageSize="56" />
    </div>

    <div v-else class="taskList">
      <el-card
        v-for="task in tasks"
        :key="task.id"
        class="taskCard"
        shadow="never"
        :data-task-id="task.id"
        :data-task-status="task.status">
        <div class="taskHeader">
          <div class="taskTitleBlock">
            <div class="taskHeading">
              <el-tag size="small" :type="getComfyUiTaskStatusMeta(task.status).type" effect="light">
                {{ getComfyUiTaskStatusMeta(task.status).label }}
              </el-tag>
              <el-tag size="small" type="info" effect="plain">
                {{ getComfyUiTaskSourceLabel(task.taskSource) }}
              </el-tag>
              <el-tag size="small" effect="plain" class="numericMeta">
                {{ formatTaskVersionBadge(task) }}
              </el-tag>
              <el-tag
                v-if="task.status === 'pending' && task.queueAheadCount > 0"
                size="small"
                type="warning"
                effect="plain"
                class="numericMeta">
                前方 {{ task.queueAheadCount }} 个任务
              </el-tag>
              <span class="taskTitle">{{ task.workflowName || task.modelId }}</span>
            </div>
            <el-text v-if="task.promptPreview" class="promptPreview" size="small" type="info">
              {{ task.promptPreview }}
            </el-text>
          </div>

          <div class="taskActions">
            <el-button
              v-if="task.canCancel"
              size="small"
              type="danger"
              plain
              :icon="IconPlayerStop"
              :loading="cancellingId === task.id"
              @click="handleCancel(task)">
              取消任务
            </el-button>
          </div>
        </div>

        <div class="taskProgressRow">
          <el-progress
            class="taskProgressBar"
            :percentage="Math.max(0, Math.min(100, task.progress || 0))"
            :status="progressStatus(task)"
            :strokeWidth="6"
            :showText="false" />
          <el-text size="small" class="progressPercent numericMeta">{{ Math.max(0, Math.min(100, task.progress || 0)) }}%</el-text>
        </div>

        <el-alert
          v-if="task.cancelState === 'uncertain' && task.cancelMessage"
          class="taskAlert"
          :title="task.cancelMessage"
          type="warning"
          :closable="false"
          showIcon />
        <el-alert
          v-else-if="task.cancelState === 'requested' && task.cancelMessage"
          class="taskAlert"
          :title="task.cancelMessage"
          type="info"
          :closable="false"
          showIcon />
        <el-alert
          v-else-if="task.status === 'failed' && task.errorMessage"
          class="taskAlert"
          :title="task.errorMessage"
          type="error"
          :closable="false"
          showIcon />
        <el-alert
          v-else-if="task.status === 'cancelled' && task.cancelMessage"
          class="taskAlert"
          :title="task.cancelMessage"
          type="info"
          :closable="false"
          showIcon />

        <div class="taskFooter">
          <div class="taskMeta">
            <el-text size="small" type="info">模型：{{ task.modelId }}</el-text>
            <el-text v-if="task.externalTaskId" size="small" type="info" class="numericMeta">
              远端任务：{{ task.externalTaskId }}
            </el-text>
            <el-text v-if="task.projectId" size="small" type="info" class="numericMeta">
              项目 #{{ task.projectId }}
            </el-text>
            <el-text v-else-if="task.taskSource === 'dry_run'" size="small" type="info">仅预览（不写入项目）</el-text>
            <el-text v-if="task.createdAt" size="small" type="info" class="numericMeta">
              {{ formatTime(task.createdAt) }}
            </el-text>
          </div>
          <el-text v-if="task.status === 'completed' && task.resultFiles?.length" size="small" type="success">
            已落盘 {{ task.resultFiles.length }} 个产物
          </el-text>
        </div>
      </el-card>
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from "vue";
import { ElMessage } from "element-plus";
import { IconPlayerStop, IconRefresh } from "@tabler/icons-vue";
import { extractApiError, type ComfyUiInstance } from "./comfyUiApi";
import {
  cancelComfyUiTask,
  formatTaskVersionBadge,
  getComfyUiTaskSourceLabel,
  getComfyUiTaskStatusMeta,
  isComfyUiTaskActive,
  listComfyUiInstanceTasks,
  summarizeCancelFeedback,
  type ComfyUiTaskItem,
} from "./comfyUiTaskApi";

const props = defineProps<{
  instance?: ComfyUiInstance;
  active: boolean;
}>();

const tasks = ref<ComfyUiTaskItem[]>([]);
const loading = ref(false);
const loadError = ref("");
const cancellingId = ref("");
let pollTimer: ReturnType<typeof setInterval> | null = null;
let loadSeq = 0;

const activeCount = computed(() => tasks.value.filter((item) => isComfyUiTaskActive(item.status)).length);

function stopPolling() {
  if (pollTimer !== null) {
    clearInterval(pollTimer);
    pollTimer = null;
  }
}

function startPolling() {
  stopPolling();
  if (!props.active || !props.instance) return;
  pollTimer = setInterval(() => {
    if (!props.active || !props.instance) {
      stopPolling();
      return;
    }
    void loadTasks(true);
  }, 1500);
}

watch(
  [() => props.active, () => props.instance?.id],
  ([isActive, instanceId], [, prevInstanceId]) => {
    stopPolling();
    if (instanceId !== prevInstanceId) {
      loadSeq++;
      tasks.value = [];
      loadError.value = "";
    }
    if (isActive && instanceId) {
      void loadTasks().then(() => {
        if (props.active && props.instance?.id === instanceId) {
          startPolling();
        }
      });
    }
  },
  { immediate: true },
);

onBeforeUnmount(() => {
  loadSeq++;
  stopPolling();
});

async function loadTasks(silent = false) {
  const targetInstanceId = props.instance?.id;
  if (!targetInstanceId) return;
  const seq = ++loadSeq;
  if (!silent) {
    loading.value = true;
  }
  loadError.value = "";
  try {
    const result = await listComfyUiInstanceTasks(targetInstanceId, 30);
    if (seq !== loadSeq || props.instance?.id !== targetInstanceId) return;
    tasks.value = result;
  } catch (error) {
    if (seq !== loadSeq || props.instance?.id !== targetInstanceId) return;
    loadError.value = extractApiError(error, "读取实例任务队列失败");
  } finally {
    if (!silent && seq === loadSeq && props.instance?.id === targetInstanceId) {
      loading.value = false;
    }
  }
}

async function handleCancel(task: ComfyUiTaskItem) {
  if (cancellingId.value) return;
  cancellingId.value = task.id;
  try {
    const updated = await cancelComfyUiTask(task.id);
    const idx = tasks.value.findIndex((item) => item.id === updated.id);
    if (idx >= 0) {
      tasks.value[idx] = updated;
    } else {
      await loadTasks(true);
    }
    const feedback = summarizeCancelFeedback(updated);
    if (feedback.kind === "success") {
      ElMessage.success(feedback.message);
    } else if (feedback.kind === "warning") {
      ElMessage.warning(feedback.message);
    } else {
      ElMessage.info(feedback.message);
    }
  } catch (error) {
    ElMessage.error(extractApiError(error, "取消任务失败"));
  } finally {
    cancellingId.value = "";
  }
}

function progressStatus(task: ComfyUiTaskItem): "" | "success" | "exception" | "warning" {
  if (task.status === "completed") return "success";
  if (task.status === "failed") return "exception";
  if (task.cancelState === "uncertain") return "warning";
  return "";
}

function formatTime(iso: string): string {
  const date = new Date(iso);
  if (Number.isNaN(date.getTime())) return iso;
  return date.toLocaleTimeString("zh-CN", { hour12: false });
}
</script>

<style scoped lang="scss">
.taskQueuePanel {
  display: flex;
  flex-direction: column;
  gap: 12px;
  min-height: 240px;

  .queueToolbar {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 10px;
    flex-wrap: wrap;

    .queueSummary {
      display: flex;
      align-items: center;
      gap: 8px;
      flex-wrap: wrap;
    }
  }

  .loadingState,
  .emptyTasks {
    padding: 24px 0;
    text-align: center;
  }

  .taskList {
    display: flex;
    flex-direction: column;
    gap: 10px;
    max-height: 54vh;
    overflow-y: auto;
  }

  .taskCard {
    .taskHeader {
      display: flex;
      align-items: flex-start;
      justify-content: space-between;
      gap: 12px;

      .taskTitleBlock {
        display: flex;
        flex-direction: column;
        gap: 6px;
        min-width: 0;
        flex: 1;

        .taskHeading {
          display: flex;
          align-items: center;
          flex-wrap: wrap;
          gap: 6px;

          .taskTitle {
            font-size: 14px;
            font-weight: 600;
            color: var(--el-text-color-primary);
          }
        }

        .promptPreview {
          overflow: hidden;
          text-overflow: ellipsis;
          white-space: nowrap;
        }
      }

      .taskActions {
        flex-shrink: 0;
      }
    }

    .taskProgressRow {
      display: flex;
      align-items: center;
      gap: 10px;
      margin-top: 10px;

      .taskProgressBar {
        flex: 1;
      }

      .progressPercent {
        min-width: 38px;
        text-align: right;
      }
    }

    .taskAlert {
      margin-top: 10px;
    }

    .taskFooter {
      display: flex;
      align-items: center;
      justify-content: space-between;
      flex-wrap: wrap;
      gap: 8px;
      margin-top: 10px;
      padding-top: 8px;
      border-top: 1px solid var(--el-border-color-lighter);

      .taskMeta {
        display: flex;
        align-items: center;
        flex-wrap: wrap;
        gap: 10px;
      }
    }
  }

  .numericMeta {
    font-variant-numeric: tabular-nums;
  }
}
</style>
