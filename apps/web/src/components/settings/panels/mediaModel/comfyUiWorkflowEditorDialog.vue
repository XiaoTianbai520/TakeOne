<template>
  <el-dialog
    v-model="visible"
    :title="dialogTitle"
    width="min(980px, calc(100vw - 32px))"
    alignCenter
    appendToBody
    destroyOnClose>
    <div class="editorBody">
      <el-alert
        v-if="validationResult"
        class="validationBanner"
        :title="validationResult.valid ? '工作流验证通过，可以发布' : `工作流验证未通过（${validationResult.errors.length} 项错误）`"
        :type="validationResult.valid ? 'success' : 'error'"
        :closable="false"
        showIcon>
        <template v-if="!validationResult.valid && validationResult.errors.length > 0" #default>
          <ul class="validationErrorList">
            <li v-for="(err, idx) in validationResult.errors" :key="`${err.code}-${idx}`">
              <strong>[{{ err.code }}]</strong>
              <span v-if="err.path" class="errorPath"> ({{ err.path }})</span>
              {{ err.message }}
            </li>
          </ul>
        </template>
      </el-alert>

      <el-form labelPosition="top" class="editorForm">
        <div class="metaGrid">
          <el-form-item label="工作流名称">
            <el-input v-model="form.name" maxlength="128" placeholder="例如：SDXL 文生图" aria-label="工作流名称" />
          </el-form-item>

          <el-form-item label="媒体模型 ID">
            <el-input
              v-model="form.modelId"
              maxlength="128"
              :disabled="isPublished"
              placeholder="例如：sdxlTextToImage"
              aria-label="媒体模型 ID" />
          </el-form-item>

          <el-form-item label="媒体类型">
            <el-select v-model="form.mediaType" class="fullWidth" aria-label="媒体类型" @change="onMediaTypeChange">
              <el-option label="图片 (image)" value="image" />
              <el-option label="视频 (video)" value="video" />
              <el-option label="音频 (audio)" value="audio" />
            </el-select>
          </el-form-item>

          <el-form-item label="生成模式">
            <el-input v-model="form.generationMode" maxlength="64" placeholder="例如：text2image / reference2video / voice_clone" aria-label="生成模式" />
          </el-form-item>

          <el-form-item v-if="!editingWorkflow && allowPublicScope" label="工作流作用域">
            <el-radio-group v-model="form.scope" aria-label="工作流作用域">
              <el-radio-button value="public">公共工作流</el-radio-button>
              <el-radio-button value="personal">个人工作流</el-radio-button>
            </el-radio-group>
          </el-form-item>
        </div>

        <el-divider contentPosition="left">1. 导入 ComfyUI API 格式 JSON</el-divider>
        <div class="jsonImportBar">
          <input ref="fileInputRef" type="file" accept=".json,application/json" hidden @change="onJsonFileSelected" />
          <el-button size="small" :icon="IconFileUpload" @click="fileInputRef?.click()">从 .json 文件导入</el-button>
          <el-text v-if="parsedGraph.nodes.length > 0" size="small" type="success">
            已识别 {{ parsedGraph.nodes.length }} 个 API 节点
          </el-text>
          <el-text v-else-if="parsedGraph.error" size="small" type="danger">{{ parsedGraph.error }}</el-text>
        </div>
        <el-form-item label="ComfyUI API 节点图 JSON">
          <el-input
            v-model="form.workflowJsonText"
            type="textarea"
            :rows="6"
            placeholder='粘贴 ComfyUI「Save (API Format)」导出的 JSON（例如 {"4":{"class_type":"CheckpointLoaderSimple","inputs":{...}}}）'
            aria-label="ComfyUI API JSON" />
        </el-form-item>

        <el-divider contentPosition="left">2. 通用输入、参考素材约束与自定义参数</el-divider>
        <div class="commonInputsRow">
          <el-checkbox v-model="form.promptRequired">提示词必填</el-checkbox>
          <el-checkbox v-model="form.negativePromptEnabled">启用反向提示词</el-checkbox>
        </div>
        <el-form-item v-if="form.negativePromptEnabled" label="默认反向提示词">
          <el-input v-model="form.negativePromptDefault" placeholder="可选默认反向提示词" aria-label="默认反向提示词" />
        </el-form-item>

        <div v-if="form.mediaType === 'image'" class="capabilityGrid">
          <el-form-item label="支持分辨率档位（逗号分隔）">
            <el-input v-model="imageSizesText" placeholder="例如：1K, 0.5MP, 2K" aria-label="支持图片分辨率档位" />
          </el-form-item>
          <el-form-item label="支持画幅比例（逗号分隔）">
            <el-input v-model="ratiosText" placeholder="例如：1:1, 16:9, 9:16, 4:3, 3:4" aria-label="支持画幅比例" />
          </el-form-item>
        </div>

        <div v-else-if="form.mediaType === 'video'" class="capabilityGrid">
          <el-form-item label="支持分辨率（逗号分隔）">
            <el-input v-model="resolutionsText" placeholder="例如：352p, 480p, 544p" aria-label="支持分辨率" />
          </el-form-item>
          <el-form-item label="支持时长秒数（逗号分隔）">
            <el-input v-model="durationsText" placeholder="例如：5, 8, 10, 15" aria-label="支持时长" />
          </el-form-item>
          <el-form-item label="支持画幅比例（逗号分隔）">
            <el-input v-model="ratiosText" placeholder="例如：16:9, 9:16, 1:1, 4:3, 3:4" aria-label="支持画幅比例" />
          </el-form-item>
          <el-form-item label="音频输出能力">
            <el-select v-model="supportsAudioValue" class="fullWidth" aria-label="视频音轨能力">
              <el-option label="无音频" value="false" />
              <el-option label="固定含原生音频" value="true" />
              <el-option label="可选开启音频" value="optional" />
            </el-select>
          </el-form-item>
        </div>

        <div v-else-if="form.mediaType === 'audio'" class="capabilityGrid">
          <el-form-item label="支持音频格式（逗号分隔）">
            <el-input v-model="formatsText" placeholder="例如：wav, mp3, ogg_opus" aria-label="支持音频格式" />
          </el-form-item>
          <el-form-item label="预设音色/指令 JSON（可选）">
            <el-input
              v-model="form.voicesJson"
              placeholder='例如：[{"title":"温柔女声","voice":"一位温柔自信的年轻女性"}]'
              aria-label="预设音色列表" />
          </el-form-item>
        </div>

        <div class="refInputsBox">
          <div class="subSectionHeader">
            <span class="subSectionTitle">参考素材输入约束（提交前校验并通过项目授权路径上传）</span>
          </div>
          <div v-if="form.referenceInputs" class="refSlotsGrid">
            <div class="refSlotRow">
              <el-checkbox v-model="form.referenceInputs.images!.enabled">参考图 (images)</el-checkbox>
              <template v-if="form.referenceInputs.images!.enabled">
                <el-checkbox v-model="form.referenceInputs.images!.required">必填</el-checkbox>
                <el-input-number v-model="form.referenceInputs.images!.minCount" size="small" :min="0" :max="16" controlsPosition="right" aria-label="参考图最小数量" />
                <span class="rangeSep">至</span>
                <el-input-number v-model="form.referenceInputs.images!.maxCount" size="small" :min="1" :max="16" controlsPosition="right" aria-label="参考图最大数量" />
              </template>
            </div>
            <div class="refSlotRow">
              <el-checkbox v-model="form.referenceInputs.firstFrame!.enabled">首帧图 (firstFrame)</el-checkbox>
              <template v-if="form.referenceInputs.firstFrame!.enabled">
                <el-checkbox v-model="form.referenceInputs.firstFrame!.required">必填</el-checkbox>
                <el-checkbox v-model="form.referenceInputs.firstFrame!.fallbackFromImages">兼容单图回退</el-checkbox>
              </template>
            </div>
            <div class="refSlotRow">
              <el-checkbox v-model="form.referenceInputs.lastFrame!.enabled">尾帧图 (lastFrame)</el-checkbox>
              <template v-if="form.referenceInputs.lastFrame!.enabled">
                <el-checkbox v-model="form.referenceInputs.lastFrame!.required">必填</el-checkbox>
              </template>
            </div>
            <div class="refSlotRow">
              <el-checkbox v-model="form.referenceInputs.videos!.enabled">参考视频 (videos)</el-checkbox>
              <template v-if="form.referenceInputs.videos!.enabled">
                <el-checkbox v-model="form.referenceInputs.videos!.required">必填</el-checkbox>
                <el-input-number v-model="form.referenceInputs.videos!.minCount" size="small" :min="0" :max="16" controlsPosition="right" aria-label="参考视频最小数量" />
                <span class="rangeSep">至</span>
                <el-input-number v-model="form.referenceInputs.videos!.maxCount" size="small" :min="1" :max="16" controlsPosition="right" aria-label="参考视频最大数量" />
              </template>
            </div>
            <div class="refSlotRow">
              <el-checkbox v-model="form.referenceInputs.audios!.enabled">参考音频 (audios)</el-checkbox>
              <template v-if="form.referenceInputs.audios!.enabled">
                <el-checkbox v-model="form.referenceInputs.audios!.required">必填</el-checkbox>
                <el-input-number v-model="form.referenceInputs.audios!.minCount" size="small" :min="0" :max="16" controlsPosition="right" aria-label="参考音频最小数量" />
                <span class="rangeSep">至</span>
                <el-input-number v-model="form.referenceInputs.audios!.maxCount" size="small" :min="1" :max="16" controlsPosition="right" aria-label="参考音频最大数量" />
                <el-checkbox v-model="form.referenceInputs.audios!.acceptsTranscript">支持转写文本</el-checkbox>
              </template>
            </div>
            <div class="refComboRow">
              <span class="comboLabel">素材总数上限</span>
              <el-input-number v-model="form.referenceInputs.maxTotalCount" size="small" :min="1" :max="48" controlsPosition="right" placeholder="不限" aria-label="参考素材总数上限" />
              <span class="comboLabel">至少提供其一</span>
              <el-select
                v-model="requireAtLeastOneOfValue"
                size="small"
                multiple
                placeholder="可选槽位组合"
                aria-label="至少提供参考素材槽位">
                <el-option label="参考图 (images)" value="images" />
                <el-option label="首帧 (firstFrame)" value="firstFrame" />
                <el-option label="尾帧 (lastFrame)" value="lastFrame" />
                <el-option label="参考视频 (videos)" value="videos" />
                <el-option label="参考音频 (audios)" value="audios" />
              </el-select>
            </div>
          </div>
        </div>

        <div class="subSectionHeader">
          <span class="subSectionTitle">自定义参数（将同步呈现到画布、助手与试运行）</span>
          <el-button size="small" :icon="IconPlus" @click="addCustomParam">添加参数</el-button>
        </div>
        <div v-if="form.customParameters.length === 0" class="emptyRowHint">暂无自定义参数</div>
        <div v-else class="rowList">
          <div v-for="(param, index) in form.customParameters" :key="index" class="paramRow">
            <el-input v-model="param.name" size="small" placeholder="参数键（如 steps）" aria-label="自定义参数名" />
            <el-input v-model="param.label" size="small" placeholder="显示名称（如 步数）" aria-label="自定义参数名称" />
            <el-select v-model="param.type" size="small" aria-label="自定义参数类型">
              <el-option label="文本 (string)" value="string" />
              <el-option label="整数 (integer)" value="integer" />
              <el-option label="小数 (number)" value="number" />
              <el-option label="布尔 (boolean)" value="boolean" />
              <el-option label="下拉 (select)" value="select" />
            </el-select>
            <el-input v-model="param.default" size="small" placeholder="默认值" aria-label="自定义参数默认值" />
            <template v-if="param.type === 'integer' || param.type === 'number'">
              <el-input-number v-model="param.min" size="small" placeholder="最小" controlsPosition="right" />
              <el-input-number v-model="param.max" size="small" placeholder="最大" controlsPosition="right" />
              <el-input-number v-model="param.step" size="small" :min="0.01" placeholder="步长" controlsPosition="right" />
            </template>
            <el-input
              v-else-if="param.type === 'select'"
              v-model="param.optionsText"
              size="small"
              class="optionsInput"
              placeholder="选项（逗号分隔，如 euler, dpmpp_2m）"
              aria-label="下拉选项" />
            <el-checkbox v-model="param.required">必填</el-checkbox>
            <el-button text type="danger" :icon="IconTrash" aria-label="删除参数" @click="form.customParameters.splice(index, 1)" />
          </div>
        </div>

        <el-divider contentPosition="left">3. 节点参数绑定（固定值 / 动态输入 / 派生计算 / 条件绑定 / 重复子图）</el-divider>
        <div class="subSectionHeader">
          <span class="subSectionTitle">声明式绑定（白名单安全算子与规则，禁止脚本执行）</span>
          <el-button size="small" :icon="IconPlus" @click="addBinding">添加绑定</el-button>
        </div>
        <div v-if="form.bindings.length === 0" class="emptyRowHint">暂无绑定，点击“添加绑定”将提示词、参数、派生值或参考素材映射到 ComfyUI 节点</div>
        <div v-else class="rowList">
          <div v-for="(binding, index) in form.bindings" :key="index" class="bindingCard">
            <div class="bindingRow">
              <el-select
                v-model="binding.nodeId"
                size="small"
                filterable
                allowCreate
                :disabled="binding.kind === 'conditional' || binding.kind === 'repeat'"
                placeholder="目标节点"
                aria-label="绑定目标节点">
                <el-option
                  v-for="node in parsedGraph.nodes"
                  :key="node.nodeId"
                  :label="`#${node.nodeId} ${node.classType}`"
                  :value="node.nodeId" />
              </el-select>
              <el-select
                v-model="binding.inputName"
                size="small"
                filterable
                allowCreate
                :disabled="binding.kind === 'conditional' || binding.kind === 'repeat'"
                placeholder="节点输入字段"
                aria-label="绑定输入字段">
                <el-option
                  v-for="key in nodeInputKeys(binding.nodeId)"
                  :key="key"
                  :label="key"
                  :value="key" />
              </el-select>
              <el-select v-model="binding.kind" size="small" aria-label="绑定类型" @change="onBindingKindChange(binding)">
                <el-option label="动态输入" value="input" />
                <el-option label="固定值" value="fixed" />
                <el-option label="派生计算" value="derived" />
                <el-option label="条件绑定" value="conditional" />
                <el-option label="重复子图" value="repeat" />
              </el-select>
              <el-select
                v-if="binding.kind === 'input'"
                v-model="binding.source"
                size="small"
                filterable
                allowCreate
                placeholder="输入来源"
                aria-label="输入来源">
                <el-option
                  v-for="src in availableBindingSources"
                  :key="src.value"
                  :label="src.label"
                  :value="src.value" />
              </el-select>
              <el-input
                v-else-if="binding.kind === 'fixed'"
                v-model="binding.valueText"
                size="small"
                placeholder='固定标量值或连线 ["3",1]'
                aria-label="固定绑定值" />
              <el-select
                v-else-if="binding.kind === 'derived'"
                v-model="binding.operator"
                size="small"
                placeholder="选择白名单派生算子"
                aria-label="派生算子"
                @change="onDerivedOperatorChange(binding)">
                <el-option
                  v-for="op in DERIVED_OPERATOR_OPTIONS"
                  :key="op.value"
                  :label="op.label"
                  :value="op.value" />
              </el-select>
              <el-select
                v-else-if="binding.kind === 'conditional'"
                v-model="binding.whenOp"
                size="small"
                placeholder="条件谓词"
                aria-label="条件谓词">
                <el-option
                  v-for="op in PREDICATE_OPERATOR_OPTIONS"
                  :key="op.value"
                  :label="op.label"
                  :value="op.value" />
              </el-select>
              <el-select
                v-else
                v-model="binding.repeatSource"
                size="small"
                placeholder="重复参考列表"
                aria-label="重复素材来源">
                <el-option label="参考图列表 (ref.images)" value="ref.images" />
                <el-option label="参考视频列表 (ref.videos)" value="ref.videos" />
                <el-option label="参考音频列表 (ref.audios)" value="ref.audios" />
              </el-select>
              <el-button text type="danger" :icon="IconTrash" aria-label="删除绑定" @click="form.bindings.splice(index, 1)" />
            </div>

            <div v-if="binding.kind === 'derived'" class="bindingExtra">
              <div class="extraRow">
                <el-input v-model="binding.asVar" size="small" placeholder="可选派生变量名（供 derived.xxx 复用）" aria-label="派生变量名" />
              </div>
              <el-input
                v-model="binding.paramsJson"
                type="textarea"
                :rows="3"
                size="small"
                placeholder='派生算子参数 JSON，例如 {"source":"duration","mode":"grid","fps":24,"step":17,"offset":5}'
                aria-label="派生参数 JSON" />
            </div>

            <div v-else-if="binding.kind === 'conditional'" class="bindingExtra">
              <div class="extraGrid">
                <el-select v-model="binding.whenSource" size="small" filterable allowCreate placeholder="判断来源" aria-label="条件来源">
                  <el-option v-for="src in availableBindingSources" :key="src.value" :label="src.label" :value="src.value" />
                </el-select>
                <el-input v-model="binding.whenValueText" size="small" placeholder="比较值（isBlank/isNotBlank 可留空）" aria-label="条件比较值" />
              </div>
              <div class="extraGrid">
                <el-input
                  v-model="binding.thenJson"
                  type="textarea"
                  :rows="3"
                  size="small"
                  placeholder='then 分支 JSON，如 {"setInputs":[{"nodeId":"4","inputName":"reference_text","source":"ref.audios[0].transcript"}],"removeNodes":["3"]}'
                  aria-label="条件 then 分支 JSON" />
                <el-input
                  v-model="binding.elseJson"
                  type="textarea"
                  :rows="3"
                  size="small"
                  placeholder='else 分支 JSON（可选），如 {"setInputs":[{"nodeId":"4","inputName":"reference_text","link":["3",1]}]}'
                  aria-label="条件 else 分支 JSON" />
              </div>
            </div>

            <div v-else-if="binding.kind === 'repeat'" class="bindingExtra">
              <div class="extraGridThree">
                <el-input-number v-model="binding.maxRepeat" size="small" :min="1" :max="16" controlsPosition="right" placeholder="上限(1-16)" aria-label="重复上限" />
                <el-input-number v-model="binding.baseNodeId" size="small" :min="1" :max="999999" controlsPosition="right" placeholder="起始节点ID" aria-label="起始节点 ID" />
                <el-input v-model="binding.templateClassType" size="small" placeholder="模板节点 class_type（如 LoadImage）" aria-label="模板节点类型" />
              </div>
              <div class="extraGridThree">
                <el-select v-model="binding.targetNodeId" size="small" filterable allowCreate placeholder="目标收集节点" aria-label="重复目标节点">
                  <el-option v-for="node in parsedGraph.nodes" :key="node.nodeId" :label="`#${node.nodeId} ${node.classType}`" :value="node.nodeId" />
                </el-select>
                <el-input v-model="binding.targetInputPattern" size="small" placeholder="连线字段模式（如 ref_images.ref_image_${index}）" aria-label="重复连线字段模式" />
                <el-input-number v-model="binding.outputSlot" size="small" :min="0" :max="16" controlsPosition="right" placeholder="输出槽位" aria-label="输出槽位" />
              </div>
              <div class="extraGrid">
                <el-input
                  v-model="binding.templateInputsJson"
                  type="textarea"
                  :rows="2"
                  size="small"
                  placeholder='模板节点 inputs JSON，如 {"image":"{{item.filename}}"}'
                  aria-label="重复节点输入 JSON" />
                <el-input
                  v-model="binding.extraConfigJson"
                  type="textarea"
                  :rows="2"
                  size="small"
                  placeholder='可选高级配置 JSON（removeTemplateNodes / itemBindings / extraTargets）'
                  aria-label="重复高级配置 JSON" />
              </div>
            </div>
          </div>
        </div>

        <el-divider contentPosition="left">4. 输出节点声明</el-divider>
        <div class="outputGrid">
          <el-form-item label="输出节点">
            <el-select
              v-model="form.outputNodeId"
              class="fullWidth"
              filterable
              allowCreate
              placeholder="选择 SaveImage / SaveVideo / SaveAudioAdvanced 等输出节点"
              aria-label="输出节点">
              <el-option
                v-for="node in parsedGraph.nodes"
                :key="node.nodeId"
                :label="`#${node.nodeId} ${node.classType}`"
                :value="node.nodeId" />
            </el-select>
          </el-form-item>
          <el-form-item label="输出字段（可选）">
            <el-input v-model="form.outputField" placeholder="默认 images / videos / audio" aria-label="输出字段" />
          </el-form-item>
        </div>
      </el-form>
    </div>

    <template #footer>
      <div class="editorFooter">
        <div class="footerLeft">
          <el-button
            :loading="validating"
            :disabled="saving || publishing"
            @click="saveAndValidate">
            验证工作流
          </el-button>
          <el-button
            v-if="savedWorkflow"
            :disabled="saving || validating || publishing"
            @click="emit('dryRun', savedWorkflow)">
            试运行
          </el-button>
        </div>
        <div class="footerRight">
          <el-button :disabled="saving || validating || publishing" @click="visible = false">关闭</el-button>
          <el-button :loading="saving" :disabled="validating || publishing" @click="saveDraftOnly">
            保存草稿
          </el-button>
          <el-button type="primary" :loading="publishing" :disabled="saving || validating" @click="saveAndPublish">
            发布版本
          </el-button>
        </div>
      </div>
    </template>
  </el-dialog>
</template>

<script setup lang="ts">
import axios from "axios";
import { computed, ref, watch } from "vue";
import { ElMessage } from "element-plus";
import { IconFileUpload, IconPlus, IconTrash } from "@tabler/icons-vue";
import { extractApiError, type ComfyUiInstance } from "./comfyUiApi";
import {
  buildComfyUiWorkflowPayload,
  COMMON_BINDING_SOURCES,
  createEmptyReferenceInputs,
  createEmptyWorkflowDraftForm,
  createComfyUiWorkflow,
  defaultOutputFieldForType,
  DERIVED_OPERATOR_OPTIONS,
  parseComfyUiApiGraph,
  PREDICATE_OPERATOR_OPTIONS,
  publishComfyUiWorkflow,
  updateComfyUiWorkflowDraft,
  validateComfyUiWorkflow,
  workflowToDraftForm,
  type ComfyUiBindingFormItem,
  type ComfyUiReferenceSlotKey,
  type ComfyUiValidationResult,
  type ComfyUiWorkflow,
  type ComfyUiWorkflowDraftForm,
} from "./comfyUiWorkflowApi";
import { isAdmin } from "@/stores/auth";

const visible = defineModel<boolean>({ required: true });
const props = defineProps<{
  instance: ComfyUiInstance;
  workflow?: ComfyUiWorkflow;
}>();
const emit = defineEmits<{
  saved: [workflow: ComfyUiWorkflow];
  published: [workflow: ComfyUiWorkflow];
  dryRun: [workflow: ComfyUiWorkflow];
}>();

const fileInputRef = ref<HTMLInputElement>();
const savedWorkflow = ref<ComfyUiWorkflow | undefined>();
const editingWorkflow = computed(() => savedWorkflow.value ?? props.workflow);
const isPublished = computed(() => editingWorkflow.value?.status === "published");
const allowPublicScope = computed(() => isAdmin() && props.instance.scope === "public");

const form = ref<ComfyUiWorkflowDraftForm>(createEmptyWorkflowDraftForm("personal"));
const validationResult = ref<ComfyUiValidationResult | null>(null);
const saving = ref(false);
const validating = ref(false);
const publishing = ref(false);

const dialogTitle = computed(() =>
  editingWorkflow.value ? `编辑工作流：${editingWorkflow.value.name}` : "导入 ComfyUI 工作流 JSON");

const parsedGraph = computed(() => parseComfyUiApiGraph(form.value.workflowJsonText));

const imageSizesText = computed({
  get: () => form.value.imageSizes.join(", "),
  set: (val: string) => {
    form.value.imageSizes = val.split(/[,，\s]+/).map((s) => s.trim()).filter(Boolean);
  },
});

const resolutionsText = computed({
  get: () => (form.value.supportedResolutions ?? []).join(", "),
  set: (val: string) => {
    form.value.supportedResolutions = val.split(/[,，\s]+/).map((s) => s.trim()).filter(Boolean);
  },
});

const durationsText = computed({
  get: () => (form.value.supportedDurations ?? []).join(", "),
  set: (val: string) => {
    form.value.supportedDurations = val
      .split(/[,，\s]+/)
      .map((s) => Number(s.trim()))
      .filter((n) => Number.isInteger(n) && n > 0);
  },
});

const ratiosText = computed({
  get: () => form.value.imageRatios.join(", "),
  set: (val: string) => {
    form.value.imageRatios = val.split(/[,，\s]+/).map((s) => s.trim()).filter(Boolean);
  },
});

const formatsText = computed({
  get: () => (form.value.supportedFormats ?? []).join(", "),
  set: (val: string) => {
    form.value.supportedFormats = val.split(/[,，\s]+/).map((s) => s.trim()).filter(Boolean);
  },
});

const supportsAudioValue = computed({
  get: () => String(form.value.supportsAudio ?? false),
  set: (val: string) => {
    form.value.supportsAudio = val === "optional" ? "optional" : val === "true";
  },
});

const requireAtLeastOneOfValue = computed<ComfyUiReferenceSlotKey[]>({
  get: () => [...(form.value.referenceInputs?.requireAtLeastOneOf ?? [])],
  set: (val) => {
    form.value.referenceInputs ??= createEmptyReferenceInputs();
    form.value.referenceInputs.requireAtLeastOneOf = val;
  },
});

const availableBindingSources = computed(() => [
  ...COMMON_BINDING_SOURCES,
  ...form.value.customParameters
    .filter((p) => p.name.trim())
    .map((p) => ({
      value: `custom.${p.name.trim()}`,
      label: `自定义：${p.label.trim() || p.name.trim()} (custom.${p.name.trim()})`,
    })),
  ...form.value.bindings
    .filter((b) => b.kind === "derived" && b.asVar?.trim())
    .map((b) => ({
      value: `derived.${b.asVar!.trim()}`,
      label: `派生变量：${b.asVar!.trim()} (derived.${b.asVar!.trim()})`,
    })),
]);

watch(
  [visible, () => props.workflow?.id],
  ([open]) => {
    if (!open) return;
    savedWorkflow.value = props.workflow;
    if (props.workflow) {
      form.value = workflowToDraftForm(props.workflow);
      validationResult.value = props.workflow.lastValidation ?? null;
    } else {
      form.value = createEmptyWorkflowDraftForm(allowPublicScope.value ? "public" : "personal");
      validationResult.value = null;
    }
    form.value.referenceInputs ??= createEmptyReferenceInputs();
  },
  { immediate: true },
);

watch(
  () => parsedGraph.value.suggestedOutputNodeId,
  (suggested) => {
    if (suggested && !form.value.outputNodeId) {
      form.value.outputNodeId = suggested;
    }
  },
);

function nodeInputKeys(nodeId: string): string[] {
  return parsedGraph.value.nodes.find((n) => n.nodeId === nodeId)?.inputKeys ?? [];
}

function onMediaTypeChange() {
  form.value.outputField = defaultOutputFieldForType(form.value.mediaType);
  if (!form.value.generationMode || form.value.generationMode.startsWith("text2")) {
    form.value.generationMode = `text2${form.value.mediaType}`;
  }
}

function onBindingKindChange(binding: ComfyUiBindingFormItem) {
  if (binding.kind === "derived") {
    binding.operator ||= "dimensionAlign";
    const preset = DERIVED_OPERATOR_OPTIONS.find((op) => op.value === binding.operator);
    if (!binding.paramsJson?.trim()) {
      binding.paramsJson = JSON.stringify(preset?.defaultParams ?? {}, null, 2);
    }
  } else if (binding.kind === "conditional") {
    binding.whenSource ||= "ref.audios[0].transcript";
    binding.whenOp ||= "isNotBlank";
    binding.thenJson ||= JSON.stringify({ setInputs: [] }, null, 2);
  } else if (binding.kind === "repeat") {
    binding.repeatSource ||= "ref.images";
    binding.maxRepeat ||= 9;
    binding.baseNodeId ||= 100;
    binding.templateClassType ||= "LoadImage";
    binding.templateInputsJson ||= JSON.stringify({ image: "{{item.filename}}" }, null, 2);
    binding.targetNodeId ||= parsedGraph.value.nodes[0]?.nodeId ?? "";
    binding.targetInputPattern ||= "ref_images.ref_image_${index}";
    binding.outputSlot ??= 0;
  }
}

function onDerivedOperatorChange(binding: ComfyUiBindingFormItem) {
  const preset = DERIVED_OPERATOR_OPTIONS.find((op) => op.value === binding.operator);
  if (preset) {
    binding.paramsJson = JSON.stringify(preset.defaultParams, null, 2);
  }
}

async function onJsonFileSelected(event: Event) {
  const input = event.target as HTMLInputElement;
  const file = input.files?.[0];
  input.value = "";
  if (!file) return;
  if (!/\.json$/i.test(file.name)) {
    ElMessage.error("仅支持导入 .json 格式的 ComfyUI API 工作流文件，不支持脚本文件");
    return;
  }
  const text = await file.text();
  form.value.workflowJsonText = text;
  const parsed = parseComfyUiApiGraph(text);
  if (parsed.error) {
    ElMessage.warning(parsed.error);
  } else {
    if (!form.value.name) {
      form.value.name = file.name.replace(/\.json$/i, "");
    }
    if (parsed.suggestedOutputNodeId && !form.value.outputNodeId) {
      form.value.outputNodeId = parsed.suggestedOutputNodeId;
    }
    ElMessage.success(`已读取 ${parsed.nodes.length} 个节点`);
  }
}

function addCustomParam() {
  form.value.customParameters.push({
    name: "",
    label: "",
    type: "integer",
    required: false,
    default: "",
    optionsText: "",
  });
}

function addBinding() {
  const firstNode = parsedGraph.value.nodes[0];
  form.value.bindings.push({
    nodeId: firstNode?.nodeId ?? "",
    inputName: firstNode?.inputKeys[0] ?? "",
    kind: "input",
    source: "prompt",
    valueText: "",
  });
}

async function persistDraftInternal(): Promise<ComfyUiWorkflow> {
  if (!form.value.name.trim()) {
    throw new Error("请填写工作流名称");
  }
  if (!form.value.modelId.trim()) {
    throw new Error("请填写媒体模型 ID");
  }
  const current = editingWorkflow.value;
  const payload = buildComfyUiWorkflowPayload(form.value, current?.revision);
  const result = current
    ? await updateComfyUiWorkflowDraft(current.id, payload)
    : await createComfyUiWorkflow(props.instance.id, payload);
  savedWorkflow.value = result;
  emit("saved", result);
  return result;
}

async function saveDraftOnly() {
  if (saving.value) return;
  saving.value = true;
  try {
    await persistDraftInternal();
    ElMessage.success("工作流草稿已保存");
  } catch (error) {
    ElMessage.error(extractApiError(error, "保存工作流草稿失败"));
  } finally {
    saving.value = false;
  }
}

async function saveAndValidate() {
  if (validating.value) return;
  validating.value = true;
  try {
    const wf = await persistDraftInternal();
    const res = await validateComfyUiWorkflow(wf.id);
    savedWorkflow.value = res.workflow;
    validationResult.value = res.validation;
    emit("saved", res.workflow);
    if (res.validation.valid) {
      ElMessage.success("工作流验证通过");
    } else {
      ElMessage.warning(`工作流验证发现 ${res.validation.errors.length} 项错误，草稿已保留`);
    }
  } catch (error) {
    ElMessage.error(extractApiError(error, "验证工作流失败"));
  } finally {
    validating.value = false;
  }
}

async function saveAndPublish() {
  if (publishing.value) return;
  publishing.value = true;
  try {
    const wf = await persistDraftInternal();
    const res = await publishComfyUiWorkflow(wf.id);
    savedWorkflow.value = res.workflow;
    validationResult.value = res.validation;
    emit("published", res.workflow);
    ElMessage.success(`工作流已发布为版本 v${res.version.versionNumber}`);
    visible.value = false;
  } catch (error) {
    if (axios.isAxiosError<{ data?: { validation?: ComfyUiValidationResult }; message?: string }>(error)) {
      const val = error.response?.data?.data?.validation;
      if (val) {
        validationResult.value = val;
      }
    }
    ElMessage.error(extractApiError(error, "发布工作流失败"));
  } finally {
    publishing.value = false;
  }
}
</script>

<style scoped lang="scss">
.editorBody {
  display: flex;
  flex-direction: column;
  gap: 12px;
  max-height: 70vh;
  overflow-y: auto;
  padding-right: 4px;

  .validationErrorList {
    margin: 6px 0 0;
    padding-left: 18px;
    font-size: 12px;
    line-height: 1.6;

    .errorPath {
      color: var(--el-text-color-secondary);
      font-family: monospace;
    }
  }

  .metaGrid,
  .capabilityGrid,
  .outputGrid {
    display: grid;
    grid-template-columns: repeat(2, minmax(0, 1fr));
    gap: 10px 14px;
  }

  .fullWidth {
    width: 100%;
  }

  .jsonImportBar {
    display: flex;
    align-items: center;
    gap: 12px;
    margin-bottom: 8px;
  }

  .commonInputsRow {
    display: flex;
    align-items: center;
    gap: 20px;
    margin-bottom: 10px;
  }

  .refInputsBox {
    margin: 8px 0 12px;
    padding: 10px 12px;
    border: 1px solid var(--el-border-color-lighter);
    border-radius: var(--el-border-radius-base);
    background: var(--el-fill-color-blank);

    .refSlotsGrid {
      display: flex;
      flex-direction: column;
      gap: 8px;

      .refSlotRow {
        display: flex;
        flex-wrap: wrap;
        align-items: center;
        gap: 10px;

        .rangeSep {
          font-size: 12px;
          color: var(--el-text-color-secondary);
        }

        .el-input-number {
          width: 96px;
        }
      }

      .refComboRow {
        display: flex;
        flex-wrap: wrap;
        align-items: center;
        gap: 10px;
        padding-top: 6px;
        border-top: 1px dashed var(--el-border-color-lighter);

        .comboLabel {
          font-size: 12px;
          color: var(--el-text-color-secondary);
        }

        .el-input-number {
          width: 100px;
        }

        .el-select {
          min-width: 220px;
          flex: 1 1 220px;
        }
      }
    }
  }

  .subSectionHeader {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 8px;
    margin-bottom: 8px;

    .subSectionTitle {
      font-size: 13px;
      font-weight: 500;
      color: var(--el-text-color-regular);
    }
  }

  .emptyRowHint {
    padding: 10px 12px;
    font-size: 12px;
    color: var(--el-text-color-secondary);
    border: 1px dashed var(--el-border-color);
    border-radius: var(--el-border-radius-base);
    margin-bottom: 8px;
  }

  .rowList {
    display: flex;
    flex-direction: column;
    gap: 8px;
    margin-bottom: 8px;

    .paramRow {
      display: flex;
      flex-wrap: wrap;
      align-items: center;
      gap: 8px;
      padding: 8px;
      border: 1px solid var(--el-border-color-lighter);
      border-radius: var(--el-border-radius-base);

      > * {
        flex: 1 1 100px;
      }

      .optionsInput {
        flex: 2 1 180px;
      }

      > .el-checkbox,
      > .el-button {
        flex: 0 0 auto;
      }
    }

    .bindingCard {
      display: flex;
      flex-direction: column;
      gap: 8px;
      padding: 8px;
      border: 1px solid var(--el-border-color-lighter);
      border-radius: var(--el-border-radius-base);

      .bindingRow {
        display: grid;
        grid-template-columns: 1.1fr 1fr 0.9fr 1.3fr auto;
        align-items: center;
        gap: 8px;
      }

      .bindingExtra {
        display: flex;
        flex-direction: column;
        gap: 8px;
        padding-top: 6px;
        border-top: 1px dashed var(--el-border-color-lighter);

        .extraRow {
          display: flex;
          gap: 8px;
        }

        .extraGrid {
          display: grid;
          grid-template-columns: repeat(2, minmax(0, 1fr));
          gap: 8px;
        }

        .extraGridThree {
          display: grid;
          grid-template-columns: repeat(3, minmax(0, 1fr));
          gap: 8px;
        }
      }
    }
  }
}

.editorFooter {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;

  .footerLeft,
  .footerRight {
    display: flex;
    align-items: center;
    gap: 8px;
  }
}
</style>
