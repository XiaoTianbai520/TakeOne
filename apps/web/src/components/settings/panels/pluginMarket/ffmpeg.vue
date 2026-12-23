<template>
  <div class="ffmpegPanel">
    <el-card class="downloadCard" shadow="never">
      <div class="componentHeader">
        <div class="componentTitle">
          <h3><icon-movie :size="18" aria-hidden="true" />FFmpeg</h3>
          <el-tag :type="statusError ? 'danger' : busy || loading ? 'info' : ready ? 'success' : 'warning'" >
            {{ statusError ? '检测失败' : busy ? phaseLabels[download.phase] : loading ? '检测中' : ready ? '已就绪' : '待配置' }}
          </el-tag>
        </div>
        <el-button  :icon="IconRefresh" :loading="loading" :disabled="submitting" @click="refreshStatus">重新检测</el-button>
      </div>
      <p class="introduction">{{ manageable ? "管理服务器共享的音视频处理环境。" : ready ? "可以使用音视频合成功能。" : "音视频合成需要 FFmpeg。请联系系统管理员完成配置。" }}</p>
      <el-alert v-if="statusError" :title="statusError" type="error" :closable="false" showIcon />
      <template v-if="manageable && status">
        <div class="downloadHeader">
          <span>下载线路</span>
          <el-text v-if="status" type="info" >{{ availableSourceCount }} 条可用线路</el-text>
        </div>
        <div class="downloadActions">
          <el-select
            v-model="sourceId"
            :disabled="!status || loading  || busy || submitting || !manageable"
            filterable
            placeholder="选择下载线路"
            aria-label="FFmpeg 下载源">
            <el-option-group v-for="group in sourceGroups" :key="group.label" :label="group.label">
              <el-option v-for="source in group.sources" :key="source.id" class="sourceOption" :label="source.label" :value="source.id">
                <span class="sourceLabel" :title="source.label">{{ source.label }}</span>
                <span class="sourceDescription" :title="source.description">{{ source.description }}</span>
              </el-option>
            </el-option-group>
          </el-select>
          <el-button  type="primary" :icon="IconDownload" :loading="submitting || busy" :disabled="!canDownload" @click="submitDownload('download')">
            {{ busy ? phaseLabels[download.phase] : download.phase === 'error' ? '重试安装' : downloaded || download.phase === 'completed' ? '重新安装' : '下载并安装' }}
          </el-button>
          <el-button v-if="canCancel"  :disabled="submitting" @click="submitDownload('cancel')">取消</el-button>
        </div>
        <div v-if="selectedSource" class="sourceHint">
          <span>下载较慢时，可取消后切换线路。</span>
          <el-link :href="selectedSource.homepage" target="_blank" rel="noopener noreferrer" :underline="false" type="primary">来源网站<icon-external-link :size="12" aria-hidden="true" /></el-link>
        </div>
        <p class="description">{{ ready ? '已检测到可用版本，无需重复安装。' : '下载后自动完成安装，无需手动解压或配置。' }}</p>
        <el-alert v-if="status && !status.supported" title="当前平台暂不提供下载，请通过部署配置使用系统安装版。" type="warning" :closable="false" showIcon />
        <el-alert v-if="status.config.mode === 'system'" title="当前仅使用系统安装版。部署方式为 auto 或 download 时会选用下载版。" type="info" :closable="false" showIcon />
        <div v-if="download.phase !== 'idle'" class="downloadProgress" aria-live="polite">
          <div class="progressHeader">
            <span>{{ phaseLabels[download.phase] }}<template v-if="busy && download.file && download.phase !== 'installing'"> · 组件 {{ download.file === 'ffprobe' ? '2' : '1' }}/2</template></span>
            <span v-if="download.received || download.total">{{ formatBytes(download.received) }}{{ download.total ? ` / ${formatBytes(download.total)}` : '' }}</span>
          </div>
          <el-progress
            :percentage="busy && !download.total ? 50 : percentage"
            :showText="!busy || !!download.total"
            :indeterminate="busy && !download.total"
            :status="download.phase === 'error' ? 'exception' : download.phase === 'completed' ? 'success' : undefined" />
        </div>
        <el-alert v-if="operationError || download.error" :title="operationError || download.error" type="error" :closable="false" showIcon />
      </template>
    </el-card>

    <el-collapse v-if="manageable && status" class="advancedSettings">
      <el-collapse-item title="高级设置" name="advanced">
        <p class="description">{{ modeDescriptions[status.config.mode] }} 统一由服务器部署配置指定。</p>
        <template v-if="status">
          <p class="description">运行环境：{{ status.platform }} / {{ status.arch }}</p>
          <p class="description">下载版本：{{ status.version }} · {{ status.target }}</p>
          <p class="description">保存在当前 TakeOne 服务的数据目录，下载后自动复用。</p>
          <code class="toolPath">{{ status.directory }}</code>
          <div v-for="name in toolNames" :key="name" class="toolInfo">
            <strong>{{ name }}</strong>
            <el-tag :type="status.tools[name].version ? 'success' : 'info'"  effect="plain">
              {{ status.tools[name].version ? (status.tools[name].origin === 'download' ? '下载版' : '系统安装版') : '不可用' }}
            </el-tag>
            <p v-if="status.tools[name].version" class="description">{{ status.tools[name].version }}</p>
            <code v-if="status.tools[name].path" class="toolPath">{{ status.tools[name].path }}</code>
            <p v-if="status.tools[name].error" class="description">{{ status.tools[name].error }}</p>
          </div>
        </template>
      </el-collapse-item>
    </el-collapse>
  </div>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from "vue";
import { IconDownload, IconRefresh } from "@tabler/icons-vue";
import { isAdmin } from "@/stores/auth";
import {
  FFMPEG_MODE_DESCRIPTIONS as modeDescriptions,
  FFMPEG_PHASE_LABELS as phaseLabels,
  FFMPEG_TOOL_NAMES as toolNames,
  availableFfmpegSourceCount,
  canCancelFfmpegDownload,
  canPollFfmpegProgress,
  canStartFfmpegDownload,
  cancelFfmpegDownload,
  fetchFfmpegProgress,
  fetchFfmpegStatus,
  ffmpegDownloadPercentage,
  ffmpegErrorMessage as errorMessage,
  formatFfmpegBytes as formatBytes,
  groupFfmpegSources,
  initialFfmpegDownloadState,
  isFfmpegBusy,
  isFfmpegFullStatus,
  pickFfmpegSourceId,
  shouldRefreshFfmpegAfterPhase,
  startFfmpegDownload,
  type FfmpegDownloadState,
  type FfmpegStatus,
} from "./ffmpegApi";

const props = withDefaults(defineProps<{ visible?: boolean }>(), { visible: true });
const outcome = ref<{ ready: boolean } | FfmpegStatus>();
const status = computed(() => (outcome.value && "tools" in outcome.value ? outcome.value : undefined));
const ready = computed(() => outcome.value?.ready === true);
const sourceId = ref("");
const downloaded = computed(() => toolNames.some(name => status.value?.tools[name].origin === "download"));
const selectedSource = computed(() => status.value?.sources.find(source => source.id === sourceId.value));
const availableSourceCount = computed(() => availableFfmpegSourceCount(status.value?.sources ?? []));
const sourceGroups = computed(() => groupFfmpegSources(status.value?.sources ?? []));
const download = ref<FfmpegDownloadState>(initialFfmpegDownloadState());
const statusError = ref("");
const operationError = ref("");
const loading = ref(false);
const submitting = ref(false);
const busy = computed(() => isFfmpegBusy(download.value.phase));
// 服务器级 FFmpeg 的下载/取消仅系统管理员可操作（契约 3.4.5 / 3.4.6），普通用户只读状态。
const manageable = computed(() => isAdmin());
const canDownload = computed(() => canStartFfmpegDownload({
  manageable: manageable.value,
  status: status.value,
  selectedSource: selectedSource.value,
  loading: loading.value,
  busy: busy.value,
  submitting: submitting.value,
}));
const canCancel = computed(() => canCancelFfmpegDownload({
  manageable: manageable.value,
  busy: busy.value,
  phase: download.value.phase,
}));
const percentage = computed(() => ffmpegDownloadPercentage(download.value));
let timer: ReturnType<typeof setTimeout> | undefined;
let readController = new AbortController();

function stopReading() {
  clearTimeout(timer);
  readController.abort();
}

function schedulePolling() {
  clearTimeout(timer);
  if (!canPollFfmpegProgress({
    manageable: manageable.value,
    visible: props.visible,
    aborted: readController.signal.aborted,
    busy: busy.value,
  })) return;
  const signal = readController.signal;
  timer = setTimeout(async () => {
    try {
      const next = await fetchFfmpegProgress(signal);
      if (signal.aborted) return;
      download.value = next;
      if (!shouldRefreshFfmpegAfterPhase(download.value.phase)) schedulePolling();
      else await refreshStatus();
    } catch (error) {
      if (!signal.aborted) operationError.value = `${errorMessage(error)}，请刷新查看下载状态。`;
    }
  }, 1000);
}

async function refreshStatus() {
  stopReading();
  readController = new AbortController();
  const signal = readController.signal;
  loading.value = true;
  statusError.value = "";
  operationError.value = "";
  try {
    const data = await fetchFfmpegStatus(signal);
    if (signal.aborted) return;
    outcome.value = data;
    if (isFfmpegFullStatus(data)) {
      download.value = data.download;
      sourceId.value = pickFfmpegSourceId(data, sourceId.value);
    } else {
      sourceId.value = "";
      download.value = initialFfmpegDownloadState();
    }
    schedulePolling();
    return true;
  } catch (error) {
    if (!signal.aborted) statusError.value = errorMessage(error);
    return false;
  } finally {
    if (!signal.aborted) loading.value = false;
  }
}

async function submitDownload(action: "download" | "cancel") {
  if (!manageable.value) return;
  if (submitting.value || action === "download" && !canDownload.value) return;
  stopReading();
  readController = new AbortController();
  submitting.value = true;
  operationError.value = "";
  try {
    const data = action === "download" ? await startFfmpegDownload(sourceId.value) : await cancelFfmpegDownload();
    download.value = data;
    if (props.visible && !readController.signal.aborted) {
      if (busy.value) schedulePolling();
      else await refreshStatus();
    }
  } catch (error) {
    const message = errorMessage(error);
    if (props.visible && !readController.signal.aborted) await refreshStatus();
    operationError.value = message;
  } finally {
    submitting.value = false;
  }
}

watch([() => props.visible, manageable], ([visible]) => {
  outcome.value = undefined;
  if (visible) void refreshStatus();
  else stopReading();
}, { immediate: true });
onBeforeUnmount(stopReading);
</script>

<style lang="scss" scoped>
.sourceOption {
  display: grid;
  grid-template-columns: minmax(0, 2fr) minmax(0, 3fr);
  align-items: center;
  gap: 20px;
  padding: 0 20px;

  .sourceLabel, .sourceDescription {
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }

  .sourceDescription {
    text-align: right;
    color: var(--el-text-color-secondary);
    font-size: 12px;
    font-weight: 400;
  }
}

.ffmpegPanel {
  .permissionHint { margin-top: 10px; }

  .description {
    margin: 6px 0 0;
    color: var(--el-text-color-secondary);
    font-size: 12px;
    line-height: 1.6;
    overflow-wrap: anywhere;
  }

  .downloadCard {
    :deep(.el-card__body) { padding: 12px; }

    .componentHeader, .downloadHeader, .progressHeader {
      display: flex;
      align-items: center;
      justify-content: space-between;
      flex-wrap: wrap;
      gap: 8px;
    }

    .componentHeader {
      gap: 12px;

      .componentTitle {
        display: flex;
        align-items: center;
        flex-wrap: wrap;
        gap: 8px;

        h3 {
          display: flex;
          align-items: center;
          gap: 6px;
          margin: 0;
          font-size: 14px;
          font-weight: 600;
        }
      }
    }

    .introduction {
      margin: 10px 0 0;
      color: var(--el-text-color-regular);
      font-size: 13px;
      line-height: 1.6;
    }

    .downloadHeader {
      margin-top: 16px;
      color: var(--el-text-color-regular);
      font-size: 13px;
    }

    .downloadActions {
      display: flex;
      flex-wrap: wrap;
      gap: 8px;
      margin-top: 8px;

      .el-select { flex: 1 1 200px; min-width: 0; }
      .el-button { margin-left: 0; }
    }

    .sourceHint {
      display: flex;
      align-items: baseline;
      flex-wrap: wrap;
      gap: 4px 12px;
      margin-top: 10px;
      color: var(--el-text-color-secondary);
      font-size: 12px;
      line-height: 1.6;

      .el-link { font-size: inherit; }
    }

    .downloadProgress {
      margin-top: 16px;

      .progressHeader {
        margin-bottom: 8px;
        color: var(--el-text-color-secondary);
        font-size: 12px;
      }
    }
  }

  .advancedSettings {
    --el-collapse-border-color: transparent;
    margin-top: 10px;

    .el-form { margin-top: 8px; }

    .toolInfo {
      margin-top: 16px;
      font-size: 13px;

      strong { margin-right: 12px; }
    }

    .toolPath {
      display: block;
      margin-top: 8px;
      color: var(--el-text-color-regular);
      font-size: 12px;
      overflow-wrap: anywhere;
      user-select: text;
    }
  }

  .el-alert { margin: 12px 0; }
}
</style>
