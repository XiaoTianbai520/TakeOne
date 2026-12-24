<template>
  <div v-if="loaded" class="mediaProviderPanel">
    <section class="protocolSection" aria-labelledby="comfyUiInstancesHeading">
      <div class="sectionHeader">
        <div class="sectionHeading">
          <h3 id="comfyUiInstancesHeading">ComfyUI 服务实例</h3>
          <el-text size="small" type="info">管理公共与个人 ComfyUI 算力实例，校验连接可达性与访问授权。</el-text>
        </div>
        <div class="sectionActions">
          <el-button v-if="isAdmin()" :icon="IconShieldCheck" @click="openAuthorizedEndpoints">授权内网地址</el-button>
          <el-button v-if="isAdmin()" type="primary" :icon="IconPlus" @click="openCreateInstance('public')">添加公共实例</el-button>
          <el-button :type="isAdmin() ? undefined : 'primary'" :icon="IconPlus" @click="openCreateInstance('personal')">添加个人实例</el-button>
        </div>
      </div>

      <el-alert v-if="comfyLoadError" class="sectionAlert" :title="comfyLoadError" type="error" :closable="false" showIcon />

      <div v-if="comfyInstances.length === 0" class="emptyInstances">
        <el-empty description="尚未配置可访问的 ComfyUI 服务实例" :imageSize="56" />
      </div>

      <div v-else class="instanceGroups">
        <div v-if="groupedInstances.publicInstances.length > 0" class="instanceGroup">
          <div class="groupLabel">公共实例</div>
          <div class="instanceList">
            <el-card
              v-for="item in groupedInstances.publicInstances"
              :key="item.id"
              class="instanceCard"
              shadow="never"
              :data-instance-id="item.id">
              <div class="instanceHeader">
                <div class="instanceTitleGroup">
                  <div class="instanceHeading">
                    <span class="instanceName">{{ item.name }}</span>
                    <el-tag size="small" type="primary" effect="plain">公共实例</el-tag>
                    <el-tag v-if="!item.enabled" size="small" type="info" effect="plain">已停用</el-tag>
                    <el-tag size="small" :type="getComfyUiStatusMeta(item.lastCheckStatus).type" effect="light">
                      {{ getComfyUiStatusMeta(item.lastCheckStatus).label }}
                    </el-tag>
                  </div>
                  <el-text class="instanceUrl" size="small" type="info" :title="item.endpointUrl">
                    {{ item.endpointUrl }}
                  </el-text>
                </div>
              </div>

              <el-alert
                v-if="item.lastCheckMessage && item.lastCheckStatus && item.lastCheckStatus !== 'reachable'"
                class="checkAlert"
                :title="item.lastCheckMessage"
                :type="getComfyUiStatusMeta(item.lastCheckStatus).type === 'danger' ? 'error' : 'warning'"
                :closable="false"
                showIcon />

              <div class="instanceFooter">
                <div class="instanceMeta">
                  <el-text size="small" type="info">{{ formatAccessPolicySummary(item) }}</el-text>
                  <el-text size="small" type="info">
                    {{ getAuthTypeLabel(item.authType) }}{{ item.hasCredentials ? " · 已配置凭据" : "" }}
                  </el-text>
                  <el-text v-if="item.lastCheckStatus === 'reachable' && item.lastCheckMessage" size="small" type="success">
                    {{ item.lastCheckMessage }}
                  </el-text>
                </div>
                <el-space class="instanceActions" wrap>
                  <el-button
                    text
                    :icon="IconAdjustments"
                    :disabled="!!testingInstanceId || !!deletingInstanceId"
                    @click="openInstanceWorkflows(item, 'workflows')">
                    管理工作流
                  </el-button>
                  <el-button
                    text
                    :icon="IconListCheck"
                    :disabled="!!testingInstanceId || !!deletingInstanceId"
                    @click="openInstanceWorkflows(item, 'tasks')">
                    任务队列
                  </el-button>
                  <el-button
                    text
                    :icon="IconPlugConnected"
                    :loading="testingInstanceId === item.id"
                    :disabled="!!testingInstanceId || !!deletingInstanceId"
                    @click="checkInstanceConnection(item)">
                    检测连接
                  </el-button>
                  <el-button
                    v-if="item.canEdit"
                    text
                    :icon="IconEdit"
                    :disabled="!!testingInstanceId || !!deletingInstanceId"
                    @click="openEditInstance(item)">
                    编辑
                  </el-button>
                  <el-popconfirm
                    v-if="item.canDelete"
                    title="确定删除此公共 ComfyUI 实例？"
                    confirmButtonText="删除"
                    cancelButtonText="取消"
                    @confirm="removeInstance(item)">
                    <template #reference>
                      <el-button
                        text
                        type="danger"
                        :icon="IconTrash"
                        :loading="deletingInstanceId === item.id"
                        :disabled="!!testingInstanceId || !!deletingInstanceId">
                        删除
                      </el-button>
                    </template>
                  </el-popconfirm>
                </el-space>
              </div>
            </el-card>
          </div>
        </div>

        <div v-if="groupedInstances.personalInstances.length > 0" class="instanceGroup">
          <div class="groupLabel">个人实例</div>
          <div class="instanceList">
            <el-card
              v-for="item in groupedInstances.personalInstances"
              :key="item.id"
              class="instanceCard"
              shadow="never"
              :data-instance-id="item.id">
              <div class="instanceHeader">
                <div class="instanceTitleGroup">
                  <div class="instanceHeading">
                    <span class="instanceName">{{ item.name }}</span>
                    <el-tag size="small" type="info" effect="plain">个人实例</el-tag>
                    <el-tag v-if="!item.enabled" size="small" type="info" effect="plain">已停用</el-tag>
                    <el-tag size="small" :type="getComfyUiStatusMeta(item.lastCheckStatus).type" effect="light">
                      {{ getComfyUiStatusMeta(item.lastCheckStatus).label }}
                    </el-tag>
                  </div>
                  <el-text class="instanceUrl" size="small" type="info" :title="item.endpointUrl">
                    {{ item.endpointUrl }}
                  </el-text>
                </div>
              </div>

              <el-alert
                v-if="item.lastCheckMessage && item.lastCheckStatus && item.lastCheckStatus !== 'reachable'"
                class="checkAlert"
                :title="item.lastCheckMessage"
                :type="getComfyUiStatusMeta(item.lastCheckStatus).type === 'danger' ? 'error' : 'warning'"
                :closable="false"
                showIcon />

              <div class="instanceFooter">
                <div class="instanceMeta">
                  <el-text size="small" type="info">{{ formatAccessPolicySummary(item) }}</el-text>
                  <el-text size="small" type="info">
                    {{ getAuthTypeLabel(item.authType) }}{{ item.hasCredentials ? ` · 凭据 ${item.authSecretMasked || "••••••"}` : "" }}
                  </el-text>
                  <el-text v-if="item.lastCheckStatus === 'reachable' && item.lastCheckMessage" size="small" type="success">
                    {{ item.lastCheckMessage }}
                  </el-text>
                </div>
                <el-space class="instanceActions" wrap>
                  <el-button
                    text
                    :icon="IconAdjustments"
                    :disabled="!!testingInstanceId || !!deletingInstanceId"
                    @click="openInstanceWorkflows(item, 'workflows')">
                    管理工作流
                  </el-button>
                  <el-button
                    text
                    :icon="IconListCheck"
                    :disabled="!!testingInstanceId || !!deletingInstanceId"
                    @click="openInstanceWorkflows(item, 'tasks')">
                    任务队列
                  </el-button>
                  <el-button
                    text
                    :icon="IconPlugConnected"
                    :loading="testingInstanceId === item.id"
                    :disabled="!!testingInstanceId || !!deletingInstanceId"
                    @click="checkInstanceConnection(item)">
                    检测连接
                  </el-button>
                  <el-button
                    v-if="item.canEdit"
                    text
                    :icon="IconEdit"
                    :disabled="!!testingInstanceId || !!deletingInstanceId"
                    @click="openEditInstance(item)">
                    编辑
                  </el-button>
                  <el-popconfirm
                    v-if="item.canDelete"
                    title="确定删除此个人 ComfyUI 实例？"
                    confirmButtonText="删除"
                    cancelButtonText="取消"
                    @confirm="removeInstance(item)">
                    <template #reference>
                      <el-button
                        text
                        type="danger"
                        :icon="IconTrash"
                        :loading="deletingInstanceId === item.id"
                        :disabled="!!testingInstanceId || !!deletingInstanceId">
                        删除
                      </el-button>
                    </template>
                  </el-popconfirm>
                </el-space>
              </div>
            </el-card>
          </div>
        </div>
      </div>
    </section>

    <el-divider />

    <section class="protocolSection providerList" aria-labelledby="httpProvidersHeading">
      <div class="sectionHeader">
        <div class="sectionHeading">
          <h3 id="httpProvidersHeading">HTTP 与声明式媒体供应商</h3>
          <el-text size="small" type="info">通用 HTTP 媒体模型供应商与自定义声明式模板。</el-text>
        </div>
      </div>

      <div class="itemList">
        <el-card v-for="item in providers" :key="item.fileName" class="providerItem" shadow="never">
          <div class="providerHeader">
            <div v-if="item.icon" class="providerMark" aria-hidden="true">
              <img class="providerLogo" :src="item.icon" alt="" />
            </div>
            <div class="providerInfo">
              <div class="providerHeading">
                <el-text class="providerName" tag="strong">{{ item.label }}</el-text>
              </div>
              <el-text class="providerId" size="small" type="info" :title="item.fileName">{{ item.fileName }}</el-text>
            </div>
          </div>
          <el-alert v-if="item.loadError" :title="item.loadError" type="error" :closable="false" showIcon />
          <providerBalance v-if="item.supportsBalance" :providerId="item.id" :visible="visible" />
          <div class="providerFooter">
            <div class="providerMeta">
              <el-tag v-if="item.version" size="small" type="info" effect="plain">v{{ item.version }}</el-tag>
              <el-text size="small" type="info">{{ item.models.length }} 个模型</el-text>
            </div>
            <el-space class="itemActions" wrap>
              <el-button
                v-if="item.modelsUrl"
                text
                :icon="IconDownload"
                :loading="fetchingFile === item.fileName"
                :disabled="!!fetchingFile || !!deletingFile || !!item.loadError || !item.revision"
                @click="fetchModels(item)">
                获取模型
              </el-button>
              <el-button
                text
                :icon="IconEdit"
                :disabled="!!fetchingFile || !!deletingFile || !!item.loadError"
                @click="editProvider(item)">
                编辑模型
              </el-button>
              <el-popconfirm
                title="确定删除此供应商及其模型？"
                confirmButtonText="删除"
                cancelButtonText="取消"
                @confirm="deleteProvider(item)">
                <template #reference>
                  <el-button
                    text
                    type="danger"
                    :icon="IconTrash"
                    :loading="deletingFile === item.fileName"
                    :disabled="!!fetchingFile || !!deletingFile || !item.revision">
                    删除
                  </el-button>
                </template>
              </el-popconfirm>
            </el-space>
          </div>
        </el-card>
      </div>
      <div class="providerActions">
        <el-button class="addButton" :icon="IconPlus" @click="openAdd('builtin')">添加供应商</el-button>
        <el-button class="addButton" :icon="IconSettings" @click="openAdd('custom')">添加自定义供应商</el-button>
        <el-button v-if="isAdmin()" class="addButton" @click="debugVisible = true">供应商沙箱调试器</el-button>
      </div>
    </section>

    <component
      :is="comfyUiInstanceDialog"
      v-model="instanceDialogVisible"
      :scope="instanceDialogScope"
      :instance="editingInstance"
      @saved="saveInstanceItem" />
    <component
      :is="comfyUiWorkflowsDialog"
      v-model="workflowsDialogVisible"
      :instance="activeWorkflowInstance"
      :initialTab="workflowsInitialTab" />
    <component
      :is="comfyUiAuthorizedEndpointsDialog"
      v-if="isAdmin()"
      v-model="authorizedEndpointsVisible" />
    <providerDebugDialog v-if="isAdmin() && debugVisible" v-model="debugVisible" />
    <component :is="mediaProviderDialog" v-model="providerDialogVisible" :mode="addMode" @added="saveProviderItem" />
    <component :is="editProviderDialog" v-model="editorVisible" :provider="editingProvider" @saved="saveProviderItem" />
  </div>
</template>

<script setup lang="ts">
import axios from "axios";
import { computed, defineAsyncComponent, onBeforeUnmount, onMounted, ref, shallowRef, type Component } from "vue";
import { ElMessage } from "element-plus";
import {
  IconAdjustments,
  IconDownload,
  IconEdit,
  IconListCheck,
  IconPlugConnected,
  IconPlus,
  IconSettings,
  IconShieldCheck,
  IconTrash,
} from "@tabler/icons-vue";
import type { MediaProvider } from "./types";
import {
  deleteComfyUiInstance,
  extractApiError,
  formatAccessPolicySummary,
  getAuthTypeLabel,
  getComfyUiStatusMeta,
  groupComfyUiInstances,
  listComfyUiInstances,
  testComfyUiInstance,
  type ComfyUiInstance,
  type ComfyUiInstanceScope,
} from "./comfyUiApi";
import { saveSettings } from "@/stores/settings";
import { isAdmin } from "@/stores/auth";
import { invalidateNodeModels } from "@/nodes/nodeCore/nodeAi";
import providerBalance from "../../providerBalance.vue";

const providerDebugDialog = defineAsyncComponent(() => import("../developer/providerDebugDialog.vue"));
const comfyUiInstanceDialog = shallowRef<Component>();
const comfyUiWorkflowsDialog = shallowRef<Component>();
const comfyUiAuthorizedEndpointsDialog = shallowRef<Component>();
const mediaProviderDialog = shallowRef<Component>();
const editProviderDialog = shallowRef<Component>();

const { visible = true } = defineProps<{ visible?: boolean }>();

const debugVisible = ref(false);
const loaded = ref(false);

const comfyInstances = ref<ComfyUiInstance[]>([]);
const groupedInstances = computed(() => groupComfyUiInstances(comfyInstances.value));
const comfyLoadError = ref("");
const instanceDialogVisible = ref(false);
const instanceDialogScope = ref<ComfyUiInstanceScope>("personal");
const editingInstance = ref<ComfyUiInstance>();
const workflowsDialogVisible = ref(false);
const workflowsInitialTab = ref<"workflows" | "tasks">("workflows");
const activeWorkflowInstance = ref<ComfyUiInstance>();
const authorizedEndpointsVisible = ref(false);
const testingInstanceId = ref("");
const deletingInstanceId = ref("");

const providers = ref<MediaProvider[]>([]);
const providerDialogVisible = ref(false);
const editorVisible = ref(false);
const addMode = ref<"builtin" | "custom">("builtin");
const editingProvider = ref<MediaProvider>();
const deletingFile = ref("");
const fetchingFile = ref("");
let loadRequest = 0;

function refreshInstalled(event: Event) {
  if ((event as CustomEvent<{ type: string }>).detail?.type === "provider") void loadAll();
}

onMounted(() => {
  void loadAll();
  window.addEventListener("toonflow:plugin-installed", refreshInstalled);
});

onBeforeUnmount(() => {
  loadRequest++;
  window.removeEventListener("toonflow:plugin-installed", refreshInstalled);
});

async function loadAll() {
  const request = ++loadRequest;
  comfyLoadError.value = "";
  const [instancesResult, providersResult] = await Promise.allSettled([
    listComfyUiInstances(),
    axios.get<{ data: MediaProvider[] }>("/api/providers/media/list"),
  ]);
  if (request !== loadRequest) return;

  if (instancesResult.status === "fulfilled") {
    comfyInstances.value = instancesResult.value;
  } else {
    comfyLoadError.value = extractApiError(instancesResult.reason, "读取 ComfyUI 服务实例失败");
  }

  if (providersResult.status === "fulfilled") {
    providers.value = providersResult.value.data.data;
  } else {
    ElMessage.error(extractApiError(providersResult.reason, "读取媒体供应商失败"));
  }
  loaded.value = true;
}

function openCreateInstance(scope: ComfyUiInstanceScope) {
  comfyUiInstanceDialog.value ??= defineAsyncComponent(() => import("./comfyUiInstanceDialog.vue"));
  instanceDialogScope.value = scope;
  editingInstance.value = undefined;
  instanceDialogVisible.value = true;
}

function openEditInstance(instance: ComfyUiInstance) {
  if (!instance.canEdit) return;
  comfyUiInstanceDialog.value ??= defineAsyncComponent(() => import("./comfyUiInstanceDialog.vue"));
  instanceDialogScope.value = instance.scope;
  editingInstance.value = instance;
  instanceDialogVisible.value = true;
}

function openInstanceWorkflows(instance: ComfyUiInstance, tab: "workflows" | "tasks" = "workflows") {
  comfyUiWorkflowsDialog.value ??= defineAsyncComponent(() => import("./comfyUiWorkflowsDialog.vue"));
  activeWorkflowInstance.value = instance;
  workflowsInitialTab.value = tab;
  workflowsDialogVisible.value = true;
}

function openAuthorizedEndpoints() {
  if (!isAdmin()) return;
  comfyUiAuthorizedEndpointsDialog.value ??= defineAsyncComponent(() => import("./comfyUiAuthorizedEndpointsDialog.vue"));
  authorizedEndpointsVisible.value = true;
}

function notifyMediaCatalogChanged() {
  invalidateNodeModels("media");
  window.dispatchEvent(new CustomEvent("toonflow:provider-config-changed"));
}

function saveInstanceItem(saved: ComfyUiInstance) {
  const index = comfyInstances.value.findIndex((each) => each.id === saved.id);
  if (index < 0) comfyInstances.value = [...comfyInstances.value, saved];
  else {
    const next = [...comfyInstances.value];
    next.splice(index, 1, saved);
    comfyInstances.value = next;
  }
  notifyMediaCatalogChanged();
}

async function checkInstanceConnection(instance: ComfyUiInstance) {
  if (testingInstanceId.value || deletingInstanceId.value) return;
  testingInstanceId.value = instance.id;
  try {
    const { probe, instance: updated } = await testComfyUiInstance(instance.id);
    saveInstanceItem(updated);
    if (probe.reachable) {
      ElMessage.success(probe.message || "ComfyUI 实例连接正常");
    } else {
      ElMessage.warning(`${getComfyUiStatusMeta(probe.status).label}：${probe.message}`);
    }
  } catch (error) {
    ElMessage.error(extractApiError(error, "检测 ComfyUI 连接失败"));
  } finally {
    testingInstanceId.value = "";
  }
}

async function removeInstance(instance: ComfyUiInstance) {
  if (!instance.canDelete || testingInstanceId.value || deletingInstanceId.value) return;
  deletingInstanceId.value = instance.id;
  try {
    await deleteComfyUiInstance(instance.id);
    comfyInstances.value = comfyInstances.value.filter((each) => each.id !== instance.id);
    notifyMediaCatalogChanged();
    ElMessage.success("ComfyUI 实例已删除");
  } catch (error) {
    ElMessage.error(extractApiError(error, "删除 ComfyUI 实例失败"));
  } finally {
    deletingInstanceId.value = "";
  }
}

function openAdd(mode: "builtin" | "custom") {
  mediaProviderDialog.value ??= defineAsyncComponent(() => import("./addCustomProviderDialog.vue"));
  addMode.value = mode;
  providerDialogVisible.value = true;
}

function editProvider(provider: MediaProvider) {
  if (fetchingFile.value || deletingFile.value || provider.loadError) return;
  editProviderDialog.value ??= defineAsyncComponent(() => import("./editProviderDialog.vue"));
  editingProvider.value = provider;
  editorVisible.value = true;
}

async function fetchModels(provider: MediaProvider) {
  if (fetchingFile.value || deletingFile.value || !provider.modelsUrl || !provider.revision || provider.loadError) return;
  fetchingFile.value = provider.fileName;
  try {
    const { data } = await axios.post<{ code: number; data: MediaProvider; message: string }>(
      "/api/providers/media/models",
      { fileName: provider.fileName, revision: provider.revision },
      { timeout: 35000 },
    );
    if (data.code !== 200 || !data.data) throw new Error(data.message || "获取模型失败");
    saveProviderItem(data.data);
    invalidateNodeModels("media");
    ElMessage.success("模型列表已更新");
  } catch (error) {
    ElMessage.error(extractApiError(error, "获取模型失败，请重试"));
  } finally {
    fetchingFile.value = "";
  }
}

async function deleteProvider(provider: MediaProvider) {
  if (fetchingFile.value || deletingFile.value || !provider.revision) return;
  deletingFile.value = provider.fileName;
  let deleted = false;
  try {
    await axios.delete("/api/providers/media/delete", {
      data: { fileName: provider.fileName, revision: provider.revision },
    });
    deleted = true;
    loadRequest++;
    invalidateNodeModels("media");
    providers.value = providers.value.filter((item) => item.fileName !== provider.fileName);
    await saveSettings((settings) => {
      const configs = settings.mediaProviders;
      if (!configs || typeof configs !== "object" || Array.isArray(configs) || !Object.hasOwn(configs, provider.id)) return;
      const current = { ...configs } as Record<string, unknown>;
      delete current[provider.id];
      return { mediaProviders: current };
    });
  } catch (error) {
    const message = extractApiError(error, "删除失败，请重试");
    ElMessage.error(deleted ? `供应商已删除，连接配置未清理：${message}` : message);
  } finally {
    deletingFile.value = "";
  }
}

function saveProviderItem(provider: MediaProvider) {
  loadRequest++;
  const index = providers.value.findIndex((item) => item.fileName === provider.fileName);
  if (index < 0) providers.value.push(provider);
  else providers.value.splice(index, 1, provider);
}
</script>

<style lang="scss" scoped src="../../providerList.scss"></style>
<style lang="scss" scoped>
.mediaProviderPanel {
  display: flex;
  flex-direction: column;
  gap: 8px;

  .protocolSection {
    display: flex;
    flex-direction: column;
    gap: 12px;

    .sectionHeader {
      display: flex;
      flex-wrap: wrap;
      align-items: flex-start;
      justify-content: space-between;
      gap: 12px;

      .sectionHeading {
        display: flex;
        flex-direction: column;
        gap: 4px;

        h3 {
          margin: 0;
          color: var(--el-text-color-primary);
          font-size: 14px;
          font-weight: 600;
        }
      }

      .sectionActions {
        display: flex;
        flex-wrap: wrap;
        gap: 8px;
      }
    }

    .sectionAlert {
      margin-bottom: 4px;
    }


    .emptyInstances {
      padding: 8px 0;
    }

    .instanceGroups {
      display: flex;
      flex-direction: column;
      gap: 14px;

      .instanceGroup {
        display: flex;
        flex-direction: column;
        gap: 8px;

        .groupLabel {
          color: var(--el-text-color-secondary);
          font-size: 12px;
          font-weight: 500;
        }

        .instanceList {
          display: flex;
          flex-direction: column;
          gap: 10px;

          .instanceCard {
            .instanceHeader {
              display: flex;
              align-items: flex-start;
              justify-content: space-between;
              gap: 12px;

              .instanceTitleGroup {
                display: flex;
                flex-direction: column;
                gap: 4px;
                min-width: 0;

                .instanceHeading {
                  display: flex;
                  flex-wrap: wrap;
                  align-items: center;
                  gap: 8px;

                  .instanceName {
                    color: var(--el-text-color-primary);
                    font-size: 15px;
                    font-weight: 600;
                    line-height: 1.5;
                    overflow-wrap: anywhere;
                  }
                }

                .instanceUrl {
                  font-variant-numeric: tabular-nums;
                  overflow-wrap: anywhere;
                }
              }
            }

            .checkAlert {
              margin-top: 10px;
            }

            .instanceFooter {
              display: flex;
              flex-wrap: wrap;
              align-items: center;
              justify-content: space-between;
              gap: 8px 16px;
              margin-top: 12px;

              .instanceMeta {
                display: flex;
                flex-wrap: wrap;
                align-items: center;
                gap: 8px 12px;
              }

              .instanceActions {
                margin-left: auto;
              }
            }
          }
        }
      }
    }
  }
}
</style>
