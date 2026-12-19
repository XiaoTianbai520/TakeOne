<template>
  <el-dialog
    v-model="visible"
    :title="instance ? `安装内置预设：${instance.name}` : '安装内置预设'"
    width="min(780px, calc(100vw - 32px))"
    alignCenter
    appendToBody
    destroyOnClose>
    <div v-if="instance" class="presetInstallDialog">
      <div class="presetOptionsBar">
        <div class="scopeControl">
          <el-text size="small" type="info">安装范围：</el-text>
          <el-select
            v-model="installScope"
            size="small"
            style="width: 140px"
            :disabled="!canInstallPublic || !!installingKey">
            <el-option label="个人工作流" value="personal" />
            <el-option v-if="canInstallPublic" label="公共工作流" value="public" />
          </el-select>
        </div>
        <el-switch
          v-model="autoPublish"
          activeText="安装后自动验证并发布"
          inactiveText="仅保存为草稿"
          :disabled="!!installingKey" />
      </div>

      <el-alert v-if="loadError" :title="loadError" type="error" :closable="false" showIcon />
      <el-alert v-if="actionNotice" :title="actionNotice" :type="actionNoticeType" :closable="true" showIcon @close="actionNotice = ''" />

      <div v-if="loading" class="loadingBox">
        <el-text type="info">正在加载内置预设目录...</el-text>
      </div>

      <div v-else-if="families.length === 0" class="emptyBox">
        <el-empty description="暂无可用的内置 ComfyUI 预设" :imageSize="48" />
      </div>

      <div v-else class="familyList">
        <el-card
          v-for="family in families"
          :key="family.familyId"
          class="familyCard"
          shadow="never"
          :data-preset-family="family.familyId">
          <div class="familyHeader">
            <div class="familyTitle">
              <div class="familyHeading">
                <el-text tag="strong">{{ family.familyLabel }}</el-text>
                <el-tag size="small" effect="plain">{{ family.presets.length }} 个预设</el-tag>
                <el-tag v-if="family.legacyProviderId" size="small" type="info" effect="plain">
                  兼容旧供应商 {{ family.legacyProviderId }}
                </el-tag>
              </div>
              <el-text size="small" type="info">{{ family.description }}</el-text>
            </div>
            <el-button
              type="primary"
              size="small"
              :icon="IconDownload"
              :loading="installingKey === `family:${family.familyId}`"
              :disabled="!!installingKey"
              @click="installFamily(family)">
              一键安装全部
            </el-button>
          </div>

          <div class="presetList">
            <div
              v-for="preset in family.presets"
              :key="preset.presetId"
              class="presetRow"
              :data-preset-id="preset.presetId">
              <div class="presetInfo">
                <div class="presetTitleLine">
                  <el-text tag="strong">{{ preset.name }}</el-text>
                  <el-tag size="small" effect="plain">{{ getMediaTypeLabel(preset.mediaType) }} · {{ preset.generationMode }}</el-tag>
                  <el-tag
                    v-if="existingModelIds.has(preset.modelId)"
                    size="small"
                    type="success"
                    effect="light">
                    已存在
                  </el-tag>
                </div>
                <el-text size="small" type="info">模型 ID：{{ preset.modelId }}</el-text>
                <el-text size="small" type="info">{{ preset.description }}</el-text>
              </div>
              <div class="presetActions">
                <el-button
                  size="small"
                  :loading="installingKey === `preset:${preset.presetId}`"
                  :disabled="!!installingKey"
                  @click="installSingle(preset)">
                  {{ existingModelIds.has(preset.modelId) ? "重新验证安装" : "安装预设" }}
                </el-button>
              </div>
            </div>
          </div>
        </el-card>
      </div>
    </div>

    <template #footer>
      <el-button @click="visible = false">关闭</el-button>
    </template>
  </el-dialog>
</template>

<script setup lang="ts">
import { computed, ref, watch } from "vue";
import { ElMessage } from "element-plus";
import { IconDownload } from "@tabler/icons-vue";
import { isAdmin } from "@/stores/auth";
import { extractApiError, type ComfyUiInstance } from "./comfyUiApi";
import { getMediaTypeLabel, type ComfyUiWorkflow } from "./comfyUiWorkflowApi";
import {
  installComfyUiPreset,
  installComfyUiPresetFamily,
  listComfyUiPresets,
  type ComfyUiBuiltinPreset,
  type ComfyUiBuiltinPresetFamily,
} from "./comfyUiPresetMigrationApi";

const visible = defineModel<boolean>({ required: true });
const props = defineProps<{
  instance?: ComfyUiInstance;
  existingWorkflows?: ComfyUiWorkflow[];
}>();
const emit = defineEmits<{ installed: [] }>();

const loading = ref(false);
const loadError = ref("");
const families = ref<ComfyUiBuiltinPresetFamily[]>([]);
const installScope = ref<"personal" | "public">("personal");
const autoPublish = ref(true);
const installingKey = ref("");
const actionNotice = ref("");
const actionNoticeType = ref<"success" | "warning" | "error">("success");

const canInstallPublic = computed(() => isAdmin() && props.instance?.scope === "public");
const existingModelIds = computed(() => {
  const ids = new Set<string>();
  for (const wf of props.existingWorkflows ?? []) {
    if (wf.scope === installScope.value) {
      ids.add(wf.modelId);
    }
  }
  return ids;
});

watch(
  [visible, () => props.instance?.id],
  ([open]) => {
    if (!open) return;
    installScope.value = "personal";
    actionNotice.value = "";
    void loadPresets();
  },
  { immediate: true },
);

async function loadPresets() {
  loading.value = true;
  loadError.value = "";
  try {
    const catalog = await listComfyUiPresets();
    families.value = catalog.families ?? [];
  } catch (error) {
    loadError.value = extractApiError(error, "读取内置工作流预设失败");
  } finally {
    loading.value = false;
  }
}

async function installSingle(preset: ComfyUiBuiltinPreset) {
  if (!props.instance || installingKey.value) return;
  installingKey.value = `preset:${preset.presetId}`;
  actionNotice.value = "";
  try {
    const res = await installComfyUiPreset(props.instance.id, preset.presetId, {
      scope: installScope.value,
      autoPublish: autoPublish.value,
    });
    emit("installed");
    if (autoPublish.value && !res.published) {
      actionNoticeType.value = "warning";
      actionNotice.value = `预设「${preset.modelId}」已保存为草稿，但自动验证发布未通过：${res.publishError || "请检查 ComfyUI 节点与模型文件"}`;
      ElMessage.warning(actionNotice.value);
    } else if (res.published) {
      actionNoticeType.value = "success";
      actionNotice.value = `预设「${preset.modelId}」已安装并发布到可执行目录`;
      ElMessage.success(actionNotice.value);
    } else {
      actionNoticeType.value = "success";
      actionNotice.value = `预设「${preset.modelId}」已安装为草稿`;
      ElMessage.success(actionNotice.value);
    }
  } catch (error) {
    actionNoticeType.value = "error";
    actionNotice.value = extractApiError(error, "安装内置预设失败");
    ElMessage.error(actionNotice.value);
  } finally {
    installingKey.value = "";
  }
}

async function installFamily(family: ComfyUiBuiltinPresetFamily) {
  if (!props.instance || installingKey.value) return;
  installingKey.value = `family:${family.familyId}`;
  actionNotice.value = "";
  try {
    const res = await installComfyUiPresetFamily(props.instance.id, family.familyId, {
      scope: installScope.value,
      autoPublish: autoPublish.value,
    });
    emit("installed");
    const failed = res.items.filter((item) => autoPublish.value && !item.published);
    if (failed.length > 0) {
      const firstErr = failed[0]?.publishError || "实例离线或缺少模型/节点";
      actionNoticeType.value = "warning";
      actionNotice.value = `${family.familyLabel} 已安装 ${res.totalCount} 项，已发布 ${res.publishedCount} 项；${failed.length} 项保留草稿（${firstErr}）`;
      ElMessage.warning(actionNotice.value);
    } else if (autoPublish.value) {
      actionNoticeType.value = "success";
      actionNotice.value = `${family.familyLabel} 共 ${res.publishedCount} 个预设已全部安装并发布`;
      ElMessage.success(actionNotice.value);
    } else {
      actionNoticeType.value = "success";
      actionNotice.value = `${family.familyLabel} 共 ${res.totalCount} 个预设已安装为草稿`;
      ElMessage.success(actionNotice.value);
    }
  } catch (error) {
    actionNoticeType.value = "error";
    actionNotice.value = extractApiError(error, "一键安装预设包失败");
    ElMessage.error(actionNotice.value);
  } finally {
    installingKey.value = "";
  }
}
</script>

<style scoped lang="scss">
.presetInstallDialog {
  display: flex;
  flex-direction: column;
  gap: 12px;

  .presetOptionsBar {
    display: flex;
    align-items: center;
    justify-content: space-between;
    flex-wrap: wrap;
    gap: 10px;
    padding: 10px 12px;
    border-radius: var(--el-border-radius-base);
    background: var(--el-fill-color-light);

    .scopeControl {
      display: flex;
      align-items: center;
      gap: 8px;
    }
  }

  .loadingBox,
  .emptyBox {
    padding: 20px 0;
    text-align: center;
  }

  .familyList {
    display: flex;
    flex-direction: column;
    gap: 12px;
    max-height: 58vh;
    overflow-y: auto;

    .familyCard {
      .familyHeader {
        display: flex;
        align-items: flex-start;
        justify-content: space-between;
        gap: 12px;
        margin-bottom: 12px;

        .familyTitle {
          display: flex;
          flex-direction: column;
          gap: 4px;

          .familyHeading {
            display: flex;
            align-items: center;
            flex-wrap: wrap;
            gap: 8px;
          }
        }
      }

      .presetList {
        display: flex;
        flex-direction: column;
        gap: 10px;

        .presetRow {
          display: flex;
          align-items: flex-start;
          justify-content: space-between;
          gap: 12px;
          padding: 10px 12px;
          border: 1px solid var(--el-border-color-lighter);
          border-radius: var(--el-border-radius-base);

          .presetInfo {
            display: flex;
            flex-direction: column;
            gap: 4px;
            min-width: 0;

            .presetTitleLine {
              display: flex;
              align-items: center;
              flex-wrap: wrap;
              gap: 6px;
            }
          }

          .presetActions {
            flex-shrink: 0;
          }
        }
      }
    }
  }
}
</style>
