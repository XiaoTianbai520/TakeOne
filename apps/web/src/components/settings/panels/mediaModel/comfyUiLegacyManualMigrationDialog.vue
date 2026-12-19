<template>
  <el-dialog
    v-model="visible"
    :title="item ? `手动迁移旧供应商：${item.legacyLabel}（${item.legacyProviderId}）` : '手动迁移旧供应商'"
    width="min(780px, calc(100vw - 32px))"
    alignCenter
    appendToBody
    destroyOnClose
    :closeOnClickModal="false"
    :closeOnPressEscape="!submitting"
    :showClose="!submitting">
    <div v-if="item" class="manualMigrationDialog">
      <el-alert
        title="旧版自定义脚本无法直接执行，已完整保留原记录与配置。请选择目标协议并导入声明式 JSON 定义以完成迁移。"
        type="info"
        :closable="false"
        showIcon />

      <el-tabs v-model="activeMode">
        <el-tab-pane label="迁移为 ComfyUI 工作流" name="comfyui">
          <el-form labelPosition="top" :disabled="submitting" @submit.prevent>
            <el-form-item label="目标 ComfyUI 服务实例" required>
              <el-select
                v-model="selectedInstanceId"
                placeholder="请选择已配置的 ComfyUI 实例"
                style="width: 100%"
                noDataText="请先在上方添加 ComfyUI 服务实例">
                <el-option
                  v-for="inst in instances"
                  :key="inst.id"
                  :label="`${inst.name}（${inst.endpointUrl}）`"
                  :value="inst.id" />
              </el-select>
            </el-form-item>

            <el-form-item label="保留旧画布模型 ID 别名（可选）">
              <el-input
                v-model="legacyModelId"
                placeholder="例如：customImgModel（留空则自动绑定原模型列表或目标 modelId）" />
            </el-form-item>

            <el-form-item label="声明式 ComfyUI 工作流 JSON 定义" required>
              <el-input
                v-model="comfyDefinitionText"
                type="textarea"
                dir="ltr"
                :rows="10"
                placeholder='{"name":"自定义工作流","modelId":"customModel","mediaType":"image","generationMode":"text2image","workflowJson":{...},"bindings":[...],"outputs":[...]}' />
            </el-form-item>

            <el-form-item>
              <el-switch
                v-model="publishImmediately"
                activeText="校验通过后立即发布并启用"
                inactiveText="仅保存为草稿（不立即发布）" />
            </el-form-item>
          </el-form>
        </el-tab-pane>

        <el-tab-pane label="替换为声明式 HTTP JSON 模板" name="http">
          <el-form labelPosition="top" :disabled="submitting" @submit.prevent>
            <el-form-item label="从本地导入 .json 模板（可选）">
              <div class="fileRow">
                <input ref="httpFileInput" type="file" accept=".json" hidden :disabled="submitting" @change="onSelectHttpFile" />
                <el-input :modelValue="httpFileName" placeholder="尚未选择 .json 文件" readonly />
                <el-button :icon="IconFolderOpen" @click="httpFileInput?.click()">选择 JSON 文件</el-button>
              </div>
            </el-form-item>

            <el-form-item label="声明式 HTTP 媒体供应商 JSON 模板（id 须与原供应商一致）" required>
              <el-input
                v-model="httpTemplateText"
                type="textarea"
                dir="ltr"
                :rows="10"
                :placeholder="`{&quot;id&quot;:&quot;${item.legacyProviderId}&quot;,&quot;label&quot;:&quot;${item.legacyLabel}&quot;,&quot;baseUrl&quot;:&quot;https://api.example.com/v1&quot;,&quot;endpoints&quot;:{...},&quot;models&quot;:[...]}`" />
            </el-form-item>
          </el-form>
        </el-tab-pane>
      </el-tabs>

      <el-alert v-if="errorText" :title="errorText" type="error" :closable="false" showIcon />
    </div>

    <template #footer>
      <el-button :disabled="submitting" @click="visible = false">取消</el-button>
      <el-button type="primary" :loading="submitting" @click="submitManualMigration">
        校验并完成迁移
      </el-button>
    </template>
  </el-dialog>
</template>

<script setup lang="ts">
import { ref, watch } from "vue";
import { ElMessage } from "element-plus";
import { IconFolderOpen } from "@tabler/icons-vue";
import { extractApiError, type ComfyUiInstance } from "./comfyUiApi";
import {
  manualMigrateLegacyProvider,
  parseManualComfyUiDefinitionJson,
  validateManualHttpTemplateJson,
  type LegacyProviderMigrationItem,
} from "./comfyUiPresetMigrationApi";

const visible = defineModel<boolean>({ required: true });
const props = defineProps<{
  item?: LegacyProviderMigrationItem;
  instances: ComfyUiInstance[];
}>();
const emit = defineEmits<{ migrated: [item: LegacyProviderMigrationItem] }>();

const activeMode = ref<"comfyui" | "http">("comfyui");
const selectedInstanceId = ref("");
const legacyModelId = ref("");
const comfyDefinitionText = ref("");
const publishImmediately = ref(true);

const httpFileInput = ref<HTMLInputElement>();
const httpFileName = ref("");
const httpTemplateText = ref("");
const errorText = ref("");
const submitting = ref(false);

watch(
  [visible, () => props.item?.legacyProviderId],
  ([open]) => {
    if (!open || !props.item) return;
    activeMode.value = props.instances.length > 0 ? "comfyui" : "http";
    selectedInstanceId.value = props.instances[0]?.id ?? "";
    const snapshotModels = props.item.originalConfigSnapshot?.modelIds ?? [];
    legacyModelId.value = snapshotModels[0] ?? "";
    comfyDefinitionText.value = "";
    httpTemplateText.value = "";
    httpFileName.value = "";
    publishImmediately.value = true;
    errorText.value = "";
  },
  { immediate: true },
);

watch(activeMode, () => {
  errorText.value = "";
});

async function onSelectHttpFile(event: Event) {
  const input = event.target as HTMLInputElement;
  const file = input.files?.[0];
  input.value = "";
  if (!file) return;
  errorText.value = "";
  if (!/\.json$/i.test(file.name) || file.size > 2 * 1024 * 1024) {
    errorText.value = "请选择不超过 2 MB 的声明式 .json 模板文件（不支持 .ts 脚本）";
    return;
  }
  httpTemplateText.value = await file.text();
  httpFileName.value = file.name;
}

async function submitManualMigration() {
  if (!props.item || submitting.value) return;
  errorText.value = "";

  if (activeMode.value === "comfyui") {
    if (!selectedInstanceId.value) {
      errorText.value = "请先选择目标 ComfyUI 服务实例";
      return;
    }
    const parsed = parseManualComfyUiDefinitionJson(comfyDefinitionText.value);
    if (!parsed.definition) {
      errorText.value = parsed.error;
      return;
    }
    submitting.value = true;
    try {
      const res = await manualMigrateLegacyProvider(props.item.legacyProviderId, {
        mode: "comfyui",
        instanceId: selectedInstanceId.value,
        definition: parsed.definition,
        ...(legacyModelId.value.trim() ? { legacyModelId: legacyModelId.value.trim() } : {}),
        publish: publishImmediately.value,
      });
      ElMessage.success("已成功迁移为 ComfyUI 声明式工作流");
      emit("migrated", res.migration);
      visible.value = false;
    } catch (error) {
      errorText.value = extractApiError(error, "手动迁移失败，原始配置已保留");
    } finally {
      submitting.value = false;
    }
    return;
  }

  const httpErr = validateManualHttpTemplateJson(httpTemplateText.value, props.item.legacyProviderId);
  if (httpErr) {
    errorText.value = httpErr;
    return;
  }
  submitting.value = true;
  try {
    const res = await manualMigrateLegacyProvider(props.item.legacyProviderId, {
      mode: "http",
      source: httpTemplateText.value,
    });
    ElMessage.success("已成功替换为声明式 HTTP JSON 模板（原密钥配置已保留）");
    emit("migrated", res.migration);
    visible.value = false;
  } catch (error) {
    errorText.value = extractApiError(error, "HTTP 模板校验失败，原始配置已保留");
  } finally {
    submitting.value = false;
  }
}
</script>

<style scoped lang="scss">
.manualMigrationDialog {
  display: flex;
  flex-direction: column;
  gap: 12px;

  .fileRow {
    display: flex;
    width: 100%;
    gap: 8px;
  }
}
</style>
