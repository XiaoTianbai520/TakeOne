<template>
  <Teleport to="body">
    <AnimatePresence>
      <Motion
        v-if="modelValue"
        key="asset-preview-scrim"
        class="assetModalMask assetModalScrim"
        :initial="{ opacity: 0 }"
        :animate="{ opacity: 1 }"
        :exit="{ opacity: 0, transition: { duration: 0.16 } }"
        @mousedown.self="close">
        <Motion
          key="asset-preview-panel"
          as="section"
          class="assetModal previewModal assetModalPanel"
          role="dialog"
          aria-modal="true"
          aria-labelledby="assetPreviewTitle"
          :initial="{ opacity: 0, y: 14, scale: 0.97 }"
          :animate="{ opacity: 1, y: 0, scale: 1 }"
          :exit="{ opacity: 0, y: 8, scale: 0.97, transition: { duration: 0.15 } }"
          :transition="springPanel">
        <header class="previewHeader">
          <div class="previewHeaderLeft">
            <h2 id="assetPreviewTitle" class="previewTitle">素材预览</h2>
            <span v-if="current" class="previewTypeBadge" :class="`type-${current.mediaType}`">{{ typeLabel }}</span>
          </div>
          <div class="previewHeaderRight">
            <div v-if="showNav" class="previewNav" role="group" aria-label="逐份预览">
              <button
                type="button"
                class="previewNavButton"
                aria-label="上一份素材"
                title="上一份"
                data-testid="asset-preview-prev"
                :disabled="!navState.prevId"
                @click="goRelative(-1)">
                <IconChevronLeft :size="16" aria-hidden="true" />
              </button>
              <span class="previewNavPos" data-testid="asset-preview-position">{{ navState.positionLabel }}</span>
              <button
                type="button"
                class="previewNavButton"
                aria-label="下一份素材"
                title="下一份"
                data-testid="asset-preview-next"
                :disabled="!navState.nextId"
                @click="goRelative(1)">
                <IconChevronRight :size="16" aria-hidden="true" />
              </button>
            </div>
            <button type="button" class="modalClose" aria-label="关闭预览" @click="close">
              <IconX :size="17" aria-hidden="true" />
            </button>
          </div>
        </header>

        <div v-if="current" class="previewBody">
          <!-- ==================== 舞台区 ==================== -->
          <div class="previewStageWrap">
            <!-- 图片：缩略预览 + 缩放 -->
            <div
              v-if="isImage"
              class="previewStage previewImageStage"
              @wheel.prevent="onWheel"
              @dblclick="toggleZoom">
              <div class="zoomToolbar" role="toolbar" aria-label="图片缩放">
                <button type="button" class="zoomButton" aria-label="缩小图片" title="缩小" :disabled="zoom <= MIN_ZOOM" @click="zoomOut">
                  <IconZoomOut :size="16" />
                </button>
                <button type="button" class="zoomValue" aria-label="重置缩放" title="重置为 100%" @click="resetZoom">{{ zoomPercent }}%</button>
                <button type="button" class="zoomButton" aria-label="放大图片" title="放大" :disabled="zoom >= MAX_ZOOM" @click="zoomIn">
                  <IconZoomIn :size="16" />
                </button>
                <button type="button" class="zoomButton" aria-label="恢复原始比例" title="恢复 100%" :disabled="zoom === 1" @click="resetZoom">
                  <IconRotate :size="15" />
                </button>
              </div>

              <div v-if="imageFailed" class="stageState" role="alert">
                <IconAlertCircle :size="28" aria-hidden="true" />
                <p>图片加载失败</p>
                <button type="button" class="stageRetry" @click="retryImage">重新加载</button>
              </div>
              <div v-else class="previewImageScroll">
                <img
                  class="previewImage"
                  :style="{ transform: `scale(${zoom})` }"
                  :src="imageSource"
                  :alt="current.name"
                  draggable="false"
                  @error="onImageError" />
              </div>
              <p class="stageHint">滚轮缩放 · 双击切换 100% / 200%</p>
            </div>

            <!-- 视频：原生播放器（Range 直连，支持拖动定位） -->
            <div v-else-if="isVideo" class="previewStage previewMediaStage">
              <div v-if="playbackLoading" class="stageState" role="status">
                <IconLoader2 class="spin" :size="26" aria-hidden="true" />
                <p>正在准备播放…</p>
              </div>
              <div v-else-if="playbackError" class="stageState" role="alert">
                <IconAlertCircle :size="28" aria-hidden="true" />
                <p>{{ playbackError }}</p>
                <button type="button" class="stageRetry" @click="loadViewerContent">重试</button>
              </div>
              <template v-else-if="playbackUrl">
                <video
                  ref="mediaEl"
                  class="previewVideo"
                  controls
                  preload="metadata"
                  playsinline
                  :src="playbackUrl"
                  @error="onMediaError"
                  @timeupdate="onMediaTimeUpdate"
                  @durationchange="onMediaDurationChange"
                  @loadedmetadata="onMediaDurationChange"></video>
                <div class="seekBar" role="group" aria-label="定位播放时间点">
                  <span class="seekClock" aria-live="off">{{ playbackClockLabel }}</span>
                  <input
                    v-model="seekInput"
                    class="seekInput"
                    type="text"
                    inputmode="decimal"
                    autocomplete="off"
                    aria-label="定位时间点"
                    placeholder="定位到：00:05 或 5.5 秒"
                    :disabled="playbackLoading"
                    @keyup.enter="seekToTarget" />
                  <button type="button" class="seekButton" :disabled="playbackLoading" @click="seekToTarget">定位</button>
                  <span v-if="seekError" class="seekError" role="alert">{{ seekError }}</span>
                </div>
              </template>
            </div>

            <!-- 音频：原生播放器（支持定位） -->
            <div v-else-if="isAudio" class="previewStage previewMediaStage previewAudioStage">
              <div v-if="playbackLoading" class="stageState" role="status">
                <IconLoader2 class="spin" :size="26" aria-hidden="true" />
                <p>正在准备播放…</p>
              </div>
              <div v-else-if="playbackError" class="stageState" role="alert">
                <IconAlertCircle :size="28" aria-hidden="true" />
                <p>{{ playbackError }}</p>
                <button type="button" class="stageRetry" @click="loadViewerContent">重试</button>
              </div>
              <div v-else class="audioCard">
                <span class="audioArtwork" aria-hidden="true"><IconHeadphones :size="44" stroke="1.3" /></span>
                <p class="audioName" :title="current.name">{{ current.name }}</p>
                <p class="audioMeta">{{ typeLabel }} · {{ sizeLabel }}<template v-if="extraMeta"> · {{ extraMeta }}</template></p>
                <audio
                  v-if="playbackUrl"
                  ref="mediaEl"
                  class="previewAudio"
                  controls
                  preload="metadata"
                  :src="playbackUrl"
                  @error="onMediaError"
                  @timeupdate="onMediaTimeUpdate"
                  @durationchange="onMediaDurationChange"
                  @loadedmetadata="onMediaDurationChange"></audio>
                <div v-if="playbackUrl" class="seekBar" role="group" aria-label="定位播放时间点">
                  <span class="seekClock" aria-live="off">{{ playbackClockLabel }}</span>
                  <input
                    v-model="seekInput"
                    class="seekInput"
                    type="text"
                    inputmode="decimal"
                    autocomplete="off"
                    aria-label="定位时间点"
                    placeholder="定位到：00:05 或 5.5 秒"
                    :disabled="playbackLoading"
                    @keyup.enter="seekToTarget" />
                  <button type="button" class="seekButton" :disabled="playbackLoading" @click="seekToTarget">定位</button>
                  <span v-if="seekError" class="seekError" role="alert">{{ seekError }}</span>
                </div>
              </div>
            </div>

            <!-- 文本：服务端安全读取 -->
            <div v-else class="previewStage previewTextStage">
              <div v-if="textLoading" class="stageState" role="status">
                <IconLoader2 class="spin" :size="26" aria-hidden="true" />
                <p>正在读取文本…</p>
              </div>
              <div v-else-if="textError" class="stageState" role="alert">
                <IconAlertCircle :size="28" aria-hidden="true" />
                <p>{{ textError }}</p>
                <button type="button" class="stageRetry" @click="loadText">重试</button>
              </div>
              <template v-else-if="textContent">
                <div class="textViewerHead">
                  <span class="textViewerName" :title="current.name">{{ current.name }}</span>
                  <span class="textViewerMeta">{{ textContent.encoding || "UTF-8" }} · {{ formatBytes(textContent.totalBytes) }}</span>
                </div>
                <pre class="previewText">{{ textContent.text }}</pre>
                <p v-if="textContent.truncated" class="textNotice">
                  内容较长，仅显示前 {{ formatBytes(textContent.returnedBytes) }}（共 {{ formatBytes(textContent.totalBytes) }}）。
                </p>
              </template>
            </div>
          </div>

          <!-- ==================== 信息与操作面板 ==================== -->
          <aside class="previewSide" aria-label="素材信息与操作">
            <div class="sideScroll">
              <p v-if="conflictMessage" class="sideConflict" role="status">{{ conflictMessage }}</p>
              <p v-if="actionError" class="sideError" role="alert">{{ actionError }}</p>

              <section class="sideSection">
                <h3 class="sideLabel">基本信息</h3>
                <dl class="metaList">
                  <div class="metaRow"><dt>类型</dt><dd>{{ typeLabel }} · {{ mimeShort }}</dd></div>
                  <div class="metaRow"><dt>大小</dt><dd>{{ sizeLabel }}</dd></div>
                  <div v-if="extraMeta" class="metaRow"><dt>{{ isImage ? "尺寸" : "时长" }}</dt><dd>{{ extraMeta }}</dd></div>
                  <div class="metaRow"><dt>更新时间</dt><dd>{{ dateLabel }}</dd></div>
                </dl>
              </section>

              <section v-if="generationInfo" class="sideSection" aria-label="生成信息">
                <h3 class="sideLabel">生成信息</h3>
                <dl class="metaList">
                  <div v-if="generationInfo.sourceLabel" class="metaRow"><dt>来源</dt><dd>{{ generationInfo.sourceLabel }}</dd></div>
                  <div v-if="generationInfo.modelLabel" class="metaRow"><dt>模型</dt><dd>{{ generationInfo.modelLabel }}</dd></div>
                  <div v-if="generationInfo.workflowLabel" class="metaRow"><dt>工作流版本</dt><dd>{{ generationInfo.workflowLabel }}</dd></div>
                  <div v-if="generationInfo.outputLabel" class="metaRow"><dt>输出</dt><dd>{{ generationInfo.outputLabel }}</dd></div>
                </dl>
                <template v-if="generationInfo.params.length">
                  <h3 class="sideLabel genParamsLabel">生成参数</h3>
                  <dl class="metaList genParamsList">
                    <div v-for="item in generationInfo.params" :key="item.label" class="metaRow genParamRow">
                      <dt :title="item.label">{{ item.label }}</dt>
                      <dd :title="item.value">{{ item.value }}</dd>
                    </div>
                  </dl>
                </template>
              </section>

              <section
                v-if="showWorkflowSection"
                class="sideSection workflowSection"
                aria-label="上游工作流"
                data-testid="asset-workflow-section">
                <div class="sideSectionRow workflowHeader">
                  <h3 class="sideLabel">上游工作流</h3>
                  <span class="workflowStatus" :class="`is-${workflowTone}`" data-testid="asset-workflow-status">{{ workflowStatusText }}</span>
                </div>
                <div class="workflowActions">
                  <button
                    v-if="workflowCanAttach"
                    type="button"
                    class="pillButton"
                    data-testid="asset-workflow-save"
                    :disabled="workflowBusy || workflowAttaching || workflowLoading"
                    @click="saveWorkflowSnapshot">
                    {{ workflowAttaching ? "保存中…" : "保存上游工作流" }}
                  </button>
                  <button
                    type="button"
                    class="pillButton"
                    data-testid="asset-workflow-check"
                    :disabled="workflowBusy || workflowLoading || !current.hasWorkflow"
                    @click="loadWorkflowInspection">
                    检查
                  </button>
                  <button
                    type="button"
                    class="pillButton"
                    data-testid="asset-workflow-refresh"
                    :disabled="workflowBusy || workflowLoading || !current.hasWorkflow"
                    @click="loadWorkflowInspection">
                    刷新
                  </button>
                  <button
                    type="button"
                    class="pillButton workflowReuseButton"
                    data-testid="asset-workflow-reuse"
                    :disabled="workflowBusy || workflowLoading || !workflowCanReuse"
                    @click="reuseWorkflow">
                    {{ workflowBusy ? "复用中…" : "复用为可编辑工作流" }}
                  </button>
                </div>
                <p
                  v-if="workflowError || workflowNotice || workflowView"
                  class="workflowNotice"
                  :class="{ 'is-error': !!workflowError || workflowView?.tone === 'error', 'is-warn': !workflowError && workflowView?.tone === 'warn' }"
                  data-testid="asset-workflow-message"
                  role="alert">
                  {{ workflowError || workflowNotice || workflowView?.message }}
                </p>
                <p v-else-if="workflowLoading || workflowPending" class="workflowHint">正在检查上游工作流快照…</p>

                <template v-if="workflowView">
                  <dl class="metaList workflowMeta">
                    <div class="metaRow"><dt>状态</dt><dd>{{ workflowView.title }}</dd></div>
                    <div class="metaRow"><dt>来源工作流</dt><dd>{{ workflowView.workflowLabel }}</dd></div>
                    <div class="metaRow"><dt>保存</dt><dd>{{ workflowView.saveLabel }}</dd></div>
                  </dl>
                  <ul v-if="workflowView.notices.length" class="workflowNoticeList">
                    <li v-for="(notice, index) in workflowView.notices" :key="index">{{ notice }}</li>
                  </ul>

                  <div class="workflowBlock" data-testid="asset-workflow-nodes">
                    <h4 class="workflowHeading">节点（{{ workflowView.nodes.length }}）</h4>
                    <p v-if="!workflowView.nodes.length" class="workflowEmpty">暂无可展示的节点。</p>
                    <details v-for="node in workflowView.nodes" :key="node.id" class="workflowNode">
                      <summary class="workflowNodeSummary">
                        <span class="workflowNodeTitle">{{ node.title }}</span>
                        <span class="workflowNodeType">{{ node.classType || node.id }}</span>
                      </summary>
                      <div class="workflowNodeBody">
                        <p class="workflowNodeId">#{{ node.id }}</p>
                        <dl v-if="node.inputs.length" class="workflowParams">
                          <div v-for="input in node.inputs" :key="input.key" class="workflowParamRow">
                            <dt>{{ input.key }}</dt>
                            <dd>{{ input.value }}</dd>
                          </div>
                        </dl>
                        <p v-else class="workflowEmpty">该节点没有可展示的参数。</p>
                      </div>
                    </details>
                  </div>

                  <div class="workflowBlock" data-testid="asset-workflow-links">
                    <h4 class="workflowHeading">连接（{{ workflowView.links.length }}）</h4>
                    <p v-if="!workflowView.links.length" class="workflowEmpty">暂无可展示的连接。</p>
                    <ul v-else class="workflowList">
                      <li v-for="link in workflowView.links" :key="link.key" class="workflowLink">{{ link.label }}</li>
                    </ul>
                  </div>

                  <div class="workflowBlock" data-testid="asset-workflow-params">
                    <h4 class="workflowHeading">参数（{{ workflowView.params.length }}）</h4>
                    <p v-if="!workflowView.params.length" class="workflowEmpty">暂无可展示的参数。</p>
                    <dl v-else class="workflowParams">
                      <div v-for="param in workflowView.params" :key="param.key" class="workflowParamRow">
                        <dt>{{ param.key }}</dt>
                        <dd>{{ param.value }}</dd>
                      </div>
                    </dl>
                  </div>

                  <div class="workflowBlock" data-testid="asset-workflow-references">
                    <h4 class="workflowHeading">引用（{{ workflowView.references.length }}）</h4>
                    <p v-if="!workflowView.references.length" class="workflowEmpty">暂无引用。</p>
                    <ul v-else class="workflowList">
                      <li
                        v-for="reference in workflowView.references"
                        :key="reference.key"
                        class="workflowReference"
                        :class="{ 'is-unavailable': !reference.available }">
                        <span class="workflowRefKind">{{ reference.kindLabel }}</span>
                        <span class="workflowRefTarget">{{ reference.targetLabel }}</span>
                        <span class="workflowRefStatus">{{ reference.statusLabel }}</span>
                      </li>
                    </ul>
                  </div>

                  <div
                    v-if="workflowView.redactions.length"
                    class="workflowBlock workflowRedactions"
                    data-testid="asset-workflow-redactions">
                    <h4 class="workflowHeading">已剔除 / 隐藏内容（{{ workflowView.redactions.length }}）</h4>
                    <ul class="workflowList">
                      <li v-for="(item, index) in workflowView.redactions" :key="`${item.path}-${index}`" class="workflowRedaction">
                        <code class="workflowRedactionPath">{{ item.path }}</code>
                        <span>{{ item.reason }}</span>
                        <span v-if="item.source === 'display'" class="workflowRedactionSource">展示时隐藏</span>
                      </li>
                    </ul>
                  </div>
                </template>
              </section>

              <section class="sideSection">
                <h3 class="sideLabel">名称</h3>
                <div v-if="current.capabilities.canEdit" class="nameEditor">
                  <input
                    v-model="nameDraft"
                    class="sideInput"
                    type="text"
                    maxlength="255"
                    aria-label="素材名称"
                    placeholder="素材名称"
                    :disabled="saving"
                    @keydown.enter.prevent="saveName" />
                  <button
                    type="button"
                    class="pillButton"
                    :disabled="saving || !nameDirty"
                    @click="saveName">
                    保存
                  </button>
                </div>
                <p v-else class="sideReadonly">{{ current.name }}</p>
              </section>

              <section v-if="current.capabilities.canEdit" class="sideSection">
                <div class="sideSectionRow">
                  <h3 class="sideLabel">收藏</h3>
                  <button
                    type="button"
                    class="favoriteToggle"
                    :class="{ active: current.favorite }"
                    :aria-pressed="current.favorite"
                    :disabled="saving"
                    @click="toggleFavorite">
                    <component :is="current.favorite ? IconStarFilled : IconStar" :size="15" aria-hidden="true" />
                    {{ current.favorite ? "已收藏" : "加入收藏" }}
                  </button>
                </div>
              </section>

              <section v-if="canCurate" class="sideSection" aria-label="精选">
                <div class="sideSectionRow">
                  <h3 class="sideLabel">精选</h3>
                  <button
                    type="button"
                    class="curateToggle"
                    :class="{ active: current.curated }"
                    :aria-pressed="current.curated"
                    data-testid="asset-curate-toggle"
                    :disabled="saving"
                    @click="toggleCurated">
                    <IconSparkles :size="15" aria-hidden="true" />
                    {{ curateLabel }}
                  </button>
                </div>
                <p class="sideHint">
                  {{ current.curated ? "已进入常规素材列表，取消后仅保留在全部产物。" : "候选稿只出现在全部产物，加入精选后进入常规素材列表。" }}
                </p>
              </section>

              <section class="sideSection">
                <h3 class="sideLabel">标签</h3>
                <div v-if="current.tags.length" class="sideTags">
                  <span v-for="tag in current.tags" :key="tag" class="sideTag">
                    <span>#{{ tag }}</span>
                    <button
                      v-if="current.capabilities.canEdit"
                      type="button"
                      class="sideTagRemove"
                      :aria-label="`移除标签 ${tag}`"
                      :disabled="saving"
                      @click="removeTag(tag)">
                      <IconX :size="11" aria-hidden="true" />
                    </button>
                  </span>
                </div>
                <p v-else class="sideReadonly">暂无标签</p>
                <div v-if="current.capabilities.canEdit" class="tagEditor">
                  <input
                    v-model="tagDraft"
                    class="sideInput"
                    type="text"
                    maxlength="48"
                    aria-label="添加标签"
                    placeholder="输入标签后回车"
                    :disabled="saving"
                    @keydown.enter.prevent="addTag" />
                  <button type="button" class="pillButton" :disabled="saving || !tagDraft.trim()" @click="addTag">
                    添加
                  </button>
                </div>
                <p v-if="tagError" class="sideError" role="alert">{{ tagError }}</p>
                <p v-else-if="current.capabilities.canEdit" class="sideHint">用标签归类素材，列表可按标签筛选。</p>
              </section>

              <section class="sideSection profileLinkSection" data-testid="asset-profile-links">
                <h3 class="sideLabel">创作资产</h3>
                <div v-if="profileLinksLoading" class="sideReadonly">正在读取关联创作资产…</div>
                <div v-else-if="linkedProfiles.length" class="linkedProfileList">
                  <div v-for="profile in linkedProfiles" :key="profile.id" class="linkedProfileItem" :data-profile-id="profile.id">
                    <span class="linkedProfileBadge">{{ profile.typeName }}</span>
                    <span class="linkedProfileName" :title="profile.name">{{ profile.name }}</span>
                    <button
                      v-if="profile.capabilities?.canAssign"
                      type="button"
                      class="sideTagRemove"
                      :aria-label="`解除创作资产关联 ${profile.name}`"
                      :title="`解除与「${profile.name}」的关联（不会删除素材或创作资产）`"
                      :disabled="profileLinksSaving"
                      @click="unlinkProfile(profile)">
                      <IconX :size="11" aria-hidden="true" />
                    </button>
                  </div>
                </div>
                <p v-else-if="!profileError" class="sideReadonly">尚未关联创作资产</p>
                <div v-if="linkableProfiles.length" class="profileLinkEditor">
                  <select v-model="profileLinkId" class="sideInput profileLinkSelect" aria-label="选择要关联的创作资产" :disabled="profileLinksSaving">
                    <option value="">选择创作资产…</option>
                    <option v-for="profile in linkableProfiles" :key="profile.id" :value="profile.id">
                      {{ profile.typeName }} · {{ profile.name }}
                    </option>
                  </select>
                  <button
                    type="button"
                    class="pillButton"
                    data-testid="asset-profile-link-submit"
                    :disabled="profileLinksSaving || !profileLinkId"
                    @click="linkProfile">
                    关联
                  </button>
                </div>
                <p v-else-if="!profileLinksLoading && !profileError && !linkedProfiles.length" class="sideHint">
                  暂无可关联的创作资产，可在素材库“管理创作资产”中创建。
                </p>
                <p v-if="profileError" class="sideError" role="alert">{{ profileError }}</p>
                <p v-else-if="linkedProfiles.length" class="sideHint">同一素材可关联多个创作资产；解除关联不会删除素材。</p>
              </section>

              <section class="sideSection detailSection">
                <button
                  type="button"
                  class="detailToggle"
                  :aria-expanded="detailExpanded"
                  aria-controls="assetPreviewDetails"
                  data-testid="asset-detail-toggle"
                  @click="detailExpanded = !detailExpanded">
                  <span class="sideLabel">详细信息</span>
                  <span class="detailToggleHint">{{ detailExpanded ? "收起" : "展开" }}</span>
                  <component :is="detailExpanded ? IconChevronDown : IconChevronRight" :size="14" aria-hidden="true" />
                </button>
                <dl v-if="detailExpanded" id="assetPreviewDetails" class="detailList" data-testid="asset-detail-list">
                  <div v-for="row in detailRows" :key="row.key" class="detailRow" :data-detail-key="row.key">
                    <dt>{{ row.label }}</dt>
                    <dd :title="row.title">{{ row.value }}</dd>
                  </div>
                </dl>
              </section>
            </div>

            <footer class="sideFooter">
              <button
                v-if="canUpdateContent"
                type="button"
                class="pillButton"
                data-testid="asset-preview-content-update"
                :disabled="saving || deleting"
                @click="emit('updateContent', current)">
                <IconUpload :size="14" aria-hidden="true" />
                更新原件内容
              </button>
              <liquidButton variant="primary" shape="pill" :disabled="deleting" @click="downloadCurrent">
                <template #icon><IconDownload :size="15" /></template>
                下载原件
              </liquidButton>
              <button
                v-if="current.capabilities.canDelete"
                type="button"
                class="dangerButton"
                :disabled="saving || deleting"
                @click="deleteCurrent">
                <IconTrash :size="14" aria-hidden="true" />
                {{ deleting ? "删除中…" : "删除素材" }}
              </button>
            </footer>
          </aside>
        </div>

        <div v-else class="previewEmpty">素材已不可用，请关闭后刷新列表。</div>
        </Motion>
      </Motion>
    </AnimatePresence>
    <assetDeleteDialog v-model="deleteDialogOpen" :assets="deleteDialogTargets" @deleted="onDeleteDialogDeleted" />
  </Teleport>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from "vue";
import { AnimatePresence, Motion } from "motion-v";
import { springPanel } from "@/components/ui/motionTokens";
import { ElMessage, ElMessageBox } from "element-plus";
import {
  IconAlertCircle,
  IconChevronDown,
  IconChevronLeft,
  IconChevronRight,
  IconDownload,
  IconFileText,
  IconHeadphones,
  IconLoader2,
  IconMusic,
  IconPhoto,
  IconRotate,
  IconSparkles,
  IconStar,
  IconStarFilled,
  IconTrash,
  IconUpload,
  IconVideo,
  IconX,
  IconZoomIn,
  IconZoomOut,
} from "@tabler/icons-vue";
import liquidButton from "@/components/ui/liquidButton.vue";
import assetDeleteDialog from "./assetDeleteDialog.vue";
import {
  assetContentUrl,
  assetPreviewUrl,
  getAsset,
  linkCreativeProfileAsset,
  listAssetCreativeProfiles,
  listCreativeProfiles,
  readAssetText,
  reuseAssetWorkflow,
  saveAssetWorkflowSnapshot,
  unlinkCreativeProfileAsset,
  updateAsset,
} from "./api";
import type {
  AssetScope,
  AssetTextContent,
  AssetView,
  CreativeProfileView,
  UpdateAssetRequest,
} from "./types";
import { formatAssetDate, formatBytes, formatDuration, mediaTypeLabel } from "./assetFormat";
import { describeAssetError, isAssetConflictError } from "./assetErrors";
import { canToggleCurated, curationLabel, curationPatch, describeGenerationMeta } from "./assetCuration";
import {
  describeWorkflowInspection,
  describeWorkflowReuseError,
  describeWorkflowReuseSuccess,
  describeWorkflowSaveError,
  isWorkflowReusable,
  newWorkflowReuseKey,
} from "./assetWorkflow";
import { resolvePlaybackSource, triggerDownload } from "./playback";
import { previewNavState, stepPreviewId } from "./assetPreviewNav";
import { buildAssetDetailRows } from "./assetDetails";
import { canUpdateAssetContent } from "./assetContentUpdate";
import { clampSeekSeconds, formatPlaybackTime, parseTimecode } from "./playbackSeek";

const MIN_ZOOM = 0.5;
const MAX_ZOOM = 4;
const ZOOM_STEP = 0.25;
const MAX_TAGS = 32;
const MAX_TAG_LENGTH = 48;

const props = defineProps<{
  modelValue: boolean;
  asset: AssetView | null;
  scope: AssetScope;
  /** 当前筛选结果列表（用于逐份切换，不改变筛选范围）。 */
  items?: AssetView[];
  folderLabel?: string;
  libraryLabel?: string;
}>();

const emit = defineEmits<{
  "update:modelValue": [value: boolean];
  updated: [asset: AssetView];
  deleted: [asset: AssetView];
  select: [id: string];
  "profiles-changed": [];
  updateContent: [asset: AssetView];
}>();

const current = ref<AssetView | null>(null);
const zoom = ref(1);
const imageFailed = ref(false);
const useOriginalImage = ref(false);
const nameDraft = ref("");
const tagDraft = ref("");
const tagError = ref("");
const saving = ref(false);
const deleting = ref(false);
const deleteDialogOpen = ref(false);
const actionError = ref("");
const conflictMessage = ref("");
const detailExpanded = ref(false);
const linkedProfiles = ref<CreativeProfileView[]>([]);
const availableProfiles = ref<CreativeProfileView[]>([]);
const profileLinkId = ref("");
const profileLinksLoading = ref(false);
const profileLinksSaving = ref(false);
const profileError = ref("");
let profileLinksSeq = 0;

const textContent = ref<AssetTextContent | null>(null);
const textLoading = ref(false);
const textError = ref("");
let textSeq = 0;
let textAbort: AbortController | null = null;

const playbackUrl = ref("");
const playbackObjectUrl = ref(false);
const playbackLoading = ref(false);
const playbackError = ref("");
let playbackSeq = 0;
const mediaEl = ref<HTMLVideoElement | HTMLAudioElement | null>(null);
const seekInput = ref("");
const seekError = ref("");
const currentSeconds = ref(0);
const mediaDuration = ref<number | null>(null);

const workflowLoading = ref(false);
const workflowBusy = ref(false);
const workflowAttaching = ref(false);
const workflowReady = ref(false);
const workflowError = ref("");
const workflowNotice = ref("");
let workflowSeq = 0;

let previousBodyOverflow: string | null = null;

const deleteDialogTargets = computed(() =>
  current.value ? [{ id: current.value.id, name: current.value.name, version: current.value.version }] : [],
);

const isImage = computed(() => current.value?.mediaType === "image");
const isVideo = computed(() => current.value?.mediaType === "video");
const isAudio = computed(() => current.value?.mediaType === "audio");
const isText = computed(() => current.value?.mediaType === "text");
const typeLabel = computed(() => mediaTypeLabel(current.value?.mediaType ?? ""));
const sizeLabel = computed(() => formatBytes(current.value?.sizeBytes));
const dateLabel = computed(() => formatAssetDate(current.value?.updatedAt));
const zoomPercent = computed(() => Math.round(zoom.value * 100));
const nameDirty = computed(() => !!current.value && nameDraft.value.trim() !== current.value.name);
const canCurate = computed(() => canToggleCurated(current.value));
const canUpdateContent = computed(() => canUpdateAssetContent(current.value));
const curateLabel = computed(() => curationLabel(current.value));
const generationInfo = computed(() => describeGenerationMeta(current.value));
const workflowView = computed(() => (workflowReady.value ? describeWorkflowInspection(current.value) : null));
const workflowCanReuse = computed(() => isWorkflowReusable(workflowView.value) && !workflowError.value);
const workflowPending = computed(() => current.value?.hasWorkflow === true && !workflowReady.value);
const workflowCanAttach = computed(() =>
  !!current.value
  && current.value.hasWorkflow !== true
  && !!generationInfo.value?.workflowLabel
  && current.value.capabilities?.canCurate === true,
);
const showWorkflowSection = computed(
  () =>
    workflowView.value !== null
    || !!workflowError.value
    || workflowPending.value
    || workflowLoading.value
    || workflowCanAttach.value
    || workflowAttaching.value,
);
const workflowTone = computed(() => {
  if (workflowError.value) return "error";
  return workflowView.value?.tone ?? "warn";
});
const workflowStatusText = computed(() => {
  if (workflowAttaching.value) return "保存中…";
  if (workflowLoading.value) return "检查中…";
  if (workflowError.value) return "读取失败";
  return workflowView.value?.statusLabel ?? (workflowCanAttach.value ? "待保存" : "待检查");
});
const assetDurationSeconds = computed(() => {
  const ms = current.value?.durationMs;
  return typeof ms === "number" && Number.isFinite(ms) && ms > 0 ? ms / 1000 : null;
});
const playbackClockLabel = computed(() => {
  const currentLabel = formatPlaybackTime(currentSeconds.value);
  const total = mediaDuration.value ?? assetDurationSeconds.value;
  return total !== null && total > 0 ? `${currentLabel} / ${formatPlaybackTime(total)}` : currentLabel;
});
const linkableProfiles = computed(() => {
  const linked = new Set(linkedProfiles.value.map(profile => profile.id));
  return availableProfiles.value.filter(
    profile => !linked.has(profile.id) && profile.capabilities?.canAssign,
  );
});

const navState = computed(() => previewNavState(props.items ?? [], current.value?.id));
const showNav = computed(() => navState.value.index >= 0 && navState.value.total > 1);
const detailRows = computed(() => {
  const asset = current.value;
  if (!asset) return [];
  return buildAssetDetailRows({
    asset,
    folderLabel: props.folderLabel || (asset.folderId ? "所选文件夹" : "根目录（未分类）"),
    libraryLabel: props.libraryLabel || "素材库",
  });
});

function goRelative(delta: -1 | 1): void {
  const targetId = stepPreviewId(props.items ?? [], current.value?.id, delta);
  if (targetId) emit("select", targetId);
}

const mimeShort = computed(() => {
  const mime = current.value?.mimeType ?? "";
  return mime.split(";")[0]?.trim() || "未知";
});

const extraMeta = computed(() => {
  const asset = current.value;
  if (!asset) return "";
  if ((asset.mediaType === "video" || asset.mediaType === "audio") && asset.durationMs) {
    return formatDuration(asset.durationMs);
  }
  if (asset.mediaType === "image" && asset.width && asset.height) {
    return `${asset.width}×${asset.height}`;
  }
  return "";
});

const imageSource = computed(() => {
  const asset = current.value;
  if (!asset) return "";
  if (asset.hasPreview && !useOriginalImage.value) return assetPreviewUrl(asset.id);
  return assetContentUrl(asset.id);
});

function resetWorkflowInspection(): void {
  workflowSeq += 1;
  workflowLoading.value = false;
  workflowBusy.value = false;
  workflowAttaching.value = false;
  workflowReady.value = false;
  workflowError.value = "";
  workflowNotice.value = "";
}

async function loadWorkflowInspection(): Promise<void> {
  const asset = current.value;
  const seq = ++workflowSeq;
  workflowError.value = "";
  workflowNotice.value = "";
  if (!asset || !asset.hasWorkflow) {
    workflowLoading.value = false;
    workflowReady.value = true;
    return;
  }
  workflowLoading.value = true;
  try {
    const latest = await getAsset(asset.id);
    if (seq !== workflowSeq || current.value?.id !== latest.id) return;
    current.value = {
      ...current.value,
      hasWorkflow: latest.hasWorkflow === true,
      workflow: latest.workflow ?? null,
    };
    workflowReady.value = true;
  } catch (error) {
    if (seq !== workflowSeq) return;
    const failure = describeWorkflowReuseError(error, "读取上游工作流失败，请稍后重试。");
    workflowError.value = failure.status === 403
      ? "当前账号无权查看该上游工作流或其引用内容，未展示受限内容。"
      : failure.status === 404
        ? "素材不存在或当前账号无权查看，无法读取上游工作流。"
        : failure.message;
    workflowReady.value = false;
  } finally {
    if (seq === workflowSeq) workflowLoading.value = false;
  }
}

async function reuseWorkflow(): Promise<void> {
  const asset = current.value;
  if (!asset || !workflowCanReuse.value || workflowBusy.value) return;
  const seq = workflowSeq;
  const idempotencyKey = newWorkflowReuseKey();
  workflowBusy.value = true;
  workflowError.value = "";
  workflowNotice.value = "";
  try {
    const result = await reuseAssetWorkflow(asset.id, idempotencyKey);
    if (seq !== workflowSeq || current.value?.id !== asset.id) return;
    const success = describeWorkflowReuseSuccess(result);
    workflowNotice.value = success.message;
    ElMessage.success(success.message);
  } catch (error) {
    if (seq !== workflowSeq || current.value?.id !== asset.id) return;
    const failure = describeWorkflowReuseError(error);
    workflowError.value = failure.message;
    ElMessage.error(failure.message);
  } finally {
    if (seq === workflowSeq) workflowBusy.value = false;
  }
}

/** 生成后再决定保存上游工作流：服务端按当前权限校验并幂等补存脱敏快照。 */
async function saveWorkflowSnapshot(): Promise<void> {
  const asset = current.value;
  if (!asset || !workflowCanAttach.value || workflowBusy.value || workflowAttaching.value) return;
  const seq = workflowSeq;
  workflowAttaching.value = true;
  workflowError.value = "";
  workflowNotice.value = "";
  try {
    const saved = await saveAssetWorkflowSnapshot(asset.id);
    if (seq !== workflowSeq || current.value?.id !== asset.id) return;
    const merged: AssetView = {
      ...asset,
      hasWorkflow: saved.hasWorkflow === true,
      workflow: saved.workflow === undefined ? asset.workflow : saved.workflow,
    };
    current.value = merged;
    emit("updated", merged);
    workflowAttaching.value = false;
    workflowNotice.value = "已保存脱敏上游工作流快照。";
    ElMessage.success("已保存上游工作流");
    await loadWorkflowInspection();
  } catch (error) {
    if (seq !== workflowSeq || current.value?.id !== asset.id) return;
    const failure = describeWorkflowSaveError(error);
    workflowError.value = failure.message;
    ElMessage.error(failure.message);
  } finally {
    if (current.value?.id === asset.id) workflowAttaching.value = false;
  }
}

function resetViewer(): void {
  zoom.value = 1;
  imageFailed.value = false;
  useOriginalImage.value = false;
  tagDraft.value = "";
  tagError.value = "";
  actionError.value = "";
  conflictMessage.value = "";
  teardownPlayback();
  abortText();
  textContent.value = null;
  textError.value = "";
  textLoading.value = false;
}

function abortText(): void {
  textSeq += 1;
  textAbort?.abort();
  textAbort = null;
}

function revokePlaybackUrl(): void {
  if (playbackObjectUrl.value && playbackUrl.value) {
    try {
      URL.revokeObjectURL(playbackUrl.value);
    } catch {
      // ignore
    }
  }
  playbackUrl.value = "";
  playbackObjectUrl.value = false;
}

function teardownPlayback(): void {
  playbackSeq += 1;
  const media = mediaEl.value;
  if (media) {
    try {
      media.pause();
    } catch {
      // ignore
    }
  }
  revokePlaybackUrl();
  playbackLoading.value = false;
  playbackError.value = "";
  resetSeekState();
}

function applyUpdated(updated: AssetView, options: { syncName?: boolean } = {}): void {
  const previousName = current.value?.name;
  const previousWorkflow = current.value?.workflow;
  const keepWorkflow = updated.hasWorkflow === true && updated.workflow === undefined && previousWorkflow !== undefined;
  current.value = {
    ...updated,
    tags: [...updated.tags],
    ...(keepWorkflow ? { workflow: previousWorkflow } : {}),
  };
  const draft = nameDraft.value.trim();
  if (options.syncName || draft === previousName || !draft) {
    nameDraft.value = updated.name;
  }
}

async function patchAsset(patch: Omit<UpdateAssetRequest, "expectedVersion">): Promise<boolean> {
  const asset = current.value;
  if (!asset || !asset.capabilities.canEdit || saving.value) return false;
  saving.value = true;
  actionError.value = "";
  conflictMessage.value = "";
  try {
    const updated = await updateAsset(asset.id, { expectedVersion: asset.version, ...patch });
    applyUpdated(updated, { syncName: patch.name !== undefined });
    emit("updated", updated);
    return true;
  } catch (error) {
    if (isAssetConflictError(error)) {
      const message = describeAssetError(error, "素材已被其他操作更新，已为你刷新最新内容，请确认后重试");
      conflictMessage.value = message;
      ElMessage.warning(message);
      await refreshFromServer();
    } else {
      const message = describeAssetError(error, "保存失败，请重试");
      actionError.value = message;
      ElMessage.error(message);
    }
    return false;
  } finally {
    saving.value = false;
  }
}

async function refreshFromServer(): Promise<void> {
  const asset = current.value;
  if (!asset) return;
  try {
    const latest = await getAsset(asset.id);
    if (current.value?.id !== latest.id) return;
    applyUpdated(latest, { syncName: true });
    emit("updated", latest);
  } catch (error) {
    actionError.value = describeAssetError(error, "刷新最新内容失败，请关闭后重试");
  }
}

async function saveName(): Promise<void> {
  const asset = current.value;
  if (!asset || !asset.capabilities.canEdit) return;
  const name = nameDraft.value.trim();
  if (!name) {
    actionError.value = "素材名称不能为空";
    return;
  }
  if (name === asset.name) return;
  const ok = await patchAsset({ name });
  if (ok) ElMessage.success("名称已更新");
  else if (!conflictMessage.value) nameDraft.value = current.value?.name ?? "";
}

async function toggleFavorite(): Promise<void> {
  const asset = current.value;
  if (!asset) return;
  await patchAsset({ favorite: !asset.favorite });
}

async function toggleCurated(): Promise<void> {
  const asset = current.value;
  if (!asset || !canToggleCurated(asset)) return;
  const ok = await patchAsset(curationPatch(asset));
  if (ok) ElMessage.success(current.value?.curated ? "已加入精选" : "已取消精选");
}

async function addTag(): Promise<void> {
  const asset = current.value;
  if (!asset || !asset.capabilities.canEdit) return;
  const raw = tagDraft.value.trim().replace(/^#+/, "").trim();
  tagError.value = "";
  if (!raw) return;
  if (raw.length > MAX_TAG_LENGTH) {
    tagError.value = `标签长度不能超过 ${MAX_TAG_LENGTH} 个字符`;
    return;
  }
  if (asset.tags.includes(raw)) {
    tagError.value = "该标签已存在";
    return;
  }
  if (asset.tags.length >= MAX_TAGS) {
    tagError.value = `最多添加 ${MAX_TAGS} 个标签`;
    return;
  }
  const ok = await patchAsset({ tags: [...asset.tags, raw] });
  if (ok) tagDraft.value = "";
}

async function removeTag(tag: string): Promise<void> {
  const asset = current.value;
  if (!asset || !asset.capabilities.canEdit) return;
  tagError.value = "";
  await patchAsset({ tags: asset.tags.filter(item => item !== tag) });
}

// ------------------------------------------------------------------ 创作资产反查与关联

function resetProfileLinks(): void {
  profileLinksSeq += 1;
  linkedProfiles.value = [];
  availableProfiles.value = [];
  profileLinkId.value = "";
  profileLinksLoading.value = false;
  profileLinksSaving.value = false;
  profileError.value = "";
}

async function loadProfileLinks(options: { silent?: boolean } = {}): Promise<void> {
  const asset = current.value;
  if (!asset) {
    resetProfileLinks();
    return;
  }
  const seq = ++profileLinksSeq;
  if (!options.silent) profileLinksLoading.value = true;
  profileError.value = "";
  try {
    const [linked, all] = await Promise.all([
      listAssetCreativeProfiles(asset.id),
      listCreativeProfiles(asset.scope as AssetScope, asset.projectId),
    ]);
    if (seq !== profileLinksSeq || current.value?.id !== asset.id) return;
    linkedProfiles.value = Array.isArray(linked.items) ? linked.items : [];
    availableProfiles.value = Array.isArray(all.items) ? all.items : [];
    if (!linkableProfiles.value.some(profile => profile.id === profileLinkId.value)) {
      profileLinkId.value = "";
    }
  } catch (error) {
    if (seq !== profileLinksSeq || current.value?.id !== asset.id) return;
    profileError.value = describeAssetError(error, "读取创作资产失败，请重试");
  } finally {
    if (seq === profileLinksSeq) profileLinksLoading.value = false;
  }
}

async function linkProfile(): Promise<void> {
  const asset = current.value;
  const profile = linkableProfiles.value.find(item => item.id === profileLinkId.value);
  if (!asset || !profile || profileLinksSaving.value) return;
  profileLinksSaving.value = true;
  profileError.value = "";
  try {
    await linkCreativeProfileAsset(profile.id, asset.id);
    profileLinkId.value = "";
    ElMessage.success(`已关联到「${profile.name}」`);
    emit("profiles-changed");
    await loadProfileLinks({ silent: true });
  } catch (error) {
    profileError.value = describeAssetError(error, "关联创作资产失败，请重试");
  } finally {
    profileLinksSaving.value = false;
  }
}

async function unlinkProfile(profile: CreativeProfileView): Promise<void> {
  const asset = current.value;
  if (!asset || !profile.capabilities?.canAssign || profileLinksSaving.value) return;
  try {
    await ElMessageBox.confirm(
      `解除素材「${asset.name}」与创作资产「${profile.name}」的关联？素材和创作资产都会保留，可随时重新关联。`,
      "解除创作资产关联",
      { type: "warning", confirmButtonText: "解除关联", cancelButtonText: "取消" },
    );
  } catch {
    return;
  }
  profileLinksSaving.value = true;
  profileError.value = "";
  try {
    await unlinkCreativeProfileAsset(profile.id, asset.id);
    ElMessage.success("已解除创作资产关联，素材与创作资产均已保留");
    emit("profiles-changed");
    await loadProfileLinks({ silent: true });
  } catch (error) {
    profileError.value = describeAssetError(error, "解除创作资产关联失败，请重试");
  } finally {
    profileLinksSaving.value = false;
  }
}

/** 删除前先打开影响说明弹窗（#39）；真正删除由弹窗携带一次性确认令牌完成。 */
function deleteCurrent(): void {
  const asset = current.value;
  if (!asset || !asset.capabilities.canDelete || deleting.value || saving.value || deleteDialogOpen.value) return;
  actionError.value = "";
  conflictMessage.value = "";
  deleteDialogOpen.value = true;
}

function onDeleteDialogDeleted(ids: string[]): void {
  const asset = current.value;
  if (ids.length > 0) ElMessage.success("素材已删除");
  if (asset && ids.includes(asset.id)) {
    emit("deleted", asset);
    emit("update:modelValue", false);
  }
}

function downloadCurrent(): void {
  const asset = current.value;
  if (asset) triggerDownload(asset);
}

// ------------------------------------------------------------------ 图片缩放

function setZoom(value: number): void {
  zoom.value = Math.min(MAX_ZOOM, Math.max(MIN_ZOOM, Math.round(value * 100) / 100));
}

function zoomIn(): void {
  setZoom(zoom.value + ZOOM_STEP);
}

function zoomOut(): void {
  setZoom(zoom.value - ZOOM_STEP);
}

function resetZoom(): void {
  zoom.value = 1;
}

function toggleZoom(): void {
  resetZoom();
  zoom.value = 2;
  if (zoom.value === 1) setZoom(2);
}

function onWheel(event: WheelEvent): void {
  if (!isImage.value || imageFailed.value) return;
  const step = event.deltaY < 0 ? ZOOM_STEP / 2 : -ZOOM_STEP / 2;
  setZoom(zoom.value + step);
}

function onImageError(): void {
  const asset = current.value;
  if (asset?.hasPreview && !useOriginalImage.value) {
    useOriginalImage.value = true;
    return;
  }
  imageFailed.value = true;
}

function retryImage(): void {
  useOriginalImage.value = false;
  imageFailed.value = false;
  zoom.value = 1;
}

// ------------------------------------------------------------------ 文本加载

async function loadText(): Promise<void> {
  const asset = current.value;
  if (!asset || asset.mediaType !== "text") return;
  abortText();
  const seq = textSeq;
  const controller = new AbortController();
  textAbort = controller;
  textLoading.value = true;
  textError.value = "";
  try {
    const content = await readAssetText(asset.id, undefined, controller.signal);
    if (seq !== textSeq || controller.signal.aborted) return;
    textContent.value = content;
  } catch (error) {
    if (seq !== textSeq || controller.signal.aborted) return;
    textError.value = describeAssetError(error, "读取文本失败，请重试");
  } finally {
    if (seq === textSeq) textLoading.value = false;
  }
}

// ------------------------------------------------------------------ 音视频加载

async function loadPlayback(): Promise<void> {
  const asset = current.value;
  if (!asset || (asset.mediaType !== "video" && asset.mediaType !== "audio")) return;
  teardownPlayback();
  const seq = playbackSeq;
  playbackLoading.value = true;
  playbackError.value = "";
  try {
    const source = await resolvePlaybackSource(assetContentUrl(asset.id));
    if (seq !== playbackSeq || !props.modelValue || current.value?.id !== asset.id) {
      if (source.objectUrl) {
        try {
          URL.revokeObjectURL(source.url);
        } catch {
          // ignore
        }
      }
      return;
    }
    playbackUrl.value = source.url;
    playbackObjectUrl.value = source.objectUrl;
  } catch (error) {
    if (seq !== playbackSeq) return;
    playbackError.value = describeAssetError(error, "无法加载播放地址，请重试");
  } finally {
    if (seq === playbackSeq) playbackLoading.value = false;
  }
}

function onMediaError(): void {
  if (!playbackUrl.value) return;
  playbackError.value = "播放失败，请重试";
}

function resetSeekState(): void {
  seekInput.value = "";
  seekError.value = "";
  currentSeconds.value = 0;
  mediaDuration.value = null;
}

function onMediaTimeUpdate(): void {
  const time = mediaEl.value?.currentTime ?? Number.NaN;
  currentSeconds.value = Number.isFinite(time) && time > 0 ? time : 0;
}

function onMediaDurationChange(): void {
  const duration = mediaEl.value?.duration ?? Number.NaN;
  if (Number.isFinite(duration) && duration > 0) mediaDuration.value = duration;
}

/** #38 成片/音视频定位：纯模块解析并夹取时间点，再交给原生媒体元素定位（支持 Range/seek）。 */
function seekToTarget(): void {
  const parsed = parseTimecode(seekInput.value);
  if (!parsed.ok) {
    seekError.value =
      parsed.reason === "empty"
        ? "请输入要定位的时间点，例如 00:05 或 5.5"
        : parsed.reason === "negative"
          ? "时间点不能为负数"
          : "时间格式无效，请使用秒数、mm:ss 或 hh:mm:ss";
    return;
  }
  const media = mediaEl.value;
  if (!media) {
    seekError.value = "播放器尚未就绪，请稍后重试";
    return;
  }
  const known =
    Number.isFinite(media.duration) && media.duration > 0 ? media.duration : assetDurationSeconds.value;
  const target = clampSeekSeconds(parsed.seconds, known);
  try {
    media.currentTime = target;
  } catch {
    seekError.value = "媒体尚未加载完成，暂时无法定位";
    return;
  }
  currentSeconds.value = target;
  seekError.value = "";
  seekInput.value = "";
}

function loadViewerContent(): void {
  if (!props.modelValue || !current.value) return;
  if (isText.value) void loadText();
  else if (isVideo.value || isAudio.value) void loadPlayback();
}

// ------------------------------------------------------------------ 弹窗生命周期

function close(): void {
  if (deleteDialogOpen.value) return;
  if (saving.value || deleting.value || profileLinksSaving.value || workflowBusy.value || workflowAttaching.value) return;
  emit("update:modelValue", false);
}

/** Element Plus 的确认框/下拉等表层浮层打开时，第一次 Esc 先交给它们自己处理。 */
function hasBlockingOverlay(): boolean {
  if (typeof document === "undefined") return false;
  const overlays = document.querySelectorAll<HTMLElement>(
    ".el-overlay-message-box, .el-message-box, .el-popper, .el-select-dropdown",
  );
  for (const element of overlays) {
    if (element.style.display === "none" || element.getAttribute("aria-hidden") === "true") continue;
    if (element.getClientRects().length > 0) return true;
  }
  return false;
}

function onKeydown(event: KeyboardEvent): void {
  if (!props.modelValue) return;
  // 删除确认弹窗位于最上层，键盘事件（包含 Esc 与缩放快捷键）全部交给它处理。
  if (deleteDialogOpen.value) return;
  if (event.key === "Escape") {
    if (hasBlockingOverlay()) return;
    event.preventDefault();
    event.stopImmediatePropagation();
    close();
    return;
  }
  if (!isImage.value) return;
  const target = event.target as HTMLElement | null;
  const tag = target?.tagName;
  if (tag === "INPUT" || tag === "TEXTAREA" || tag === "SELECT" || target?.isContentEditable) return;
  if (event.key === "+" || event.key === "=") {
    event.preventDefault();
    zoomIn();
  } else if (event.key === "-") {
    event.preventDefault();
    zoomOut();
  } else if (event.key === "0") {
    event.preventDefault();
    resetZoom();
  }
}

function lockBody(): void {
  if (typeof document === "undefined" || previousBodyOverflow !== null) return;
  previousBodyOverflow = document.body.style.overflow;
  document.body.style.overflow = "hidden";
}

function unlockBody(): void {
  if (typeof document === "undefined" || previousBodyOverflow === null) return;
  document.body.style.overflow = previousBodyOverflow;
  previousBodyOverflow = null;
}

watch(
  () => props.asset,
  value => {
    const changed = (current.value?.id ?? null) !== (value?.id ?? null);
    current.value = value ? { ...value, tags: [...value.tags] } : null;
    if (changed || !value) {
      nameDraft.value = value?.name ?? "";
      resetViewer();
      resetWorkflowInspection();
      resetProfileLinks();
      if (props.modelValue && value) {
        loadViewerContent();
        void loadProfileLinks();
        void loadWorkflowInspection();
      }
    }
  },
);

watch(
  () => props.modelValue,
  open => {
    if (open) {
      lockBody();
      if (current.value) {
        nameDraft.value = current.value.name;
        loadViewerContent();
        void loadProfileLinks();
        void loadWorkflowInspection();
      }
    } else {
      deleteDialogOpen.value = false;
      unlockBody();
      detailExpanded.value = false;
      abortText();
      resetWorkflowInspection();
      resetProfileLinks();
      teardownPlayback();
    }
  },
);

onMounted(() => {
  // 捕获阶段处理 Esc：预览作为最上层弹窗优先关闭，不再连带关闭下层工作台浮窗。
  window.addEventListener("keydown", onKeydown, true);
  if (props.modelValue) lockBody();
});

onBeforeUnmount(() => {
  window.removeEventListener("keydown", onKeydown, true);
  abortText();
  resetWorkflowInspection();
  profileLinksSeq += 1;
  teardownPlayback();
  unlockBody();
});
</script>

<style scoped lang="scss">
.assetModalMask {
  position: fixed;
  inset: 0;
  z-index: 3300;
  display: flex;
  align-items: center;
  justify-content: center;
  padding: 28px;
}

.assetModal {
  color: var(--tf-text);
  border-radius: var(--tf-r-card, 20px);
  border: 1px solid var(--tf-line);
  background: var(--tf-glass-elevated, var(--tf-glass-card));
  backdrop-filter: blur(28px) saturate(1.2);
  -webkit-backdrop-filter: blur(28px) saturate(1.2);
}

.previewModal {
  display: flex;
  flex-direction: column;
  width: min(1180px, 100%);
  height: min(84vh, 820px);
  overflow: hidden;
}

.previewHeader {
  flex: none;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 16px;
  padding: 14px 18px 12px 22px;
  border-bottom: 1px solid var(--tf-line);
}

.previewHeaderLeft {
  display: flex;
  align-items: center;
  gap: 10px;
  min-width: 0;
}

.previewTitle {
  margin: 0;
  font-size: 15px;
  font-weight: 650;
  letter-spacing: -0.01em;
  color: var(--tf-text);
}

.previewTypeBadge {
  height: 22px;
  padding: 0 9px;
  display: inline-flex;
  align-items: center;
  border-radius: 999px;
  font-size: 11.5px;
  border: 1px solid var(--tf-line);
  background: var(--tf-glass-inset);
  color: var(--tf-text-2);
}

.modalClose {
  flex: none;
  width: 32px;
  height: 32px;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  border-radius: 999px;
  border: 1px solid var(--tf-line);
  background: var(--tf-glass-inset);
  color: var(--tf-text-2);
  cursor: pointer;
  transition:
    color var(--tf-dur-fast) var(--tf-ease-standard),
    background-color var(--tf-dur-fast) var(--tf-ease-standard);
}

.modalClose:hover {
  color: var(--tf-text);
  background: var(--tf-glass-card);
}

.previewBody {
  flex: 1;
  min-height: 0;
  display: grid;
  grid-template-columns: minmax(0, 1fr) 320px;
}

.previewStageWrap {
  position: relative;
  min-width: 0;
  min-height: 0;
  display: flex;
  background: color-mix(in srgb, var(--tf-media-bg) 76%, var(--tf-glass-inset));
}

.previewStage {
  position: relative;
  flex: 1;
  min-width: 0;
  min-height: 0;
  display: flex;
  flex-direction: column;
  overflow: hidden;
}

.previewImageStage {
  user-select: none;
}

.previewImageScroll {
  flex: 1;
  min-height: 0;
  overflow: auto;
  display: flex;
  align-items: center;
  justify-content: center;
  padding: 22px;
}

.previewImage {
  display: block;
  max-width: 100%;
  max-height: calc(84vh - 180px);
  object-fit: contain;
  transform-origin: center center;
  transition: transform var(--tf-dur-fast) var(--tf-ease-standard);
  border-radius: 6px;
  box-shadow: var(--tf-shadow-media);
  will-change: transform;
}

.zoomToolbar {
  position: absolute;
  top: 14px;
  right: 16px;
  z-index: 2;
  display: flex;
  align-items: center;
  gap: 2px;
  padding: 4px;
  border-radius: 999px;
  background: var(--tf-media-chip);
  border: 1px solid var(--tf-media-border-soft);
  backdrop-filter: blur(14px);
  -webkit-backdrop-filter: blur(14px);
}

.zoomButton,
.zoomValue {
  height: 28px;
  min-width: 28px;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  border: none;
  border-radius: 999px;
  background: transparent;
  color: var(--tf-media-text);
  font-size: 12px;
  cursor: pointer;
  transition: background-color var(--tf-dur-fast) var(--tf-ease-standard);
}

.zoomValue {
  padding: 0 8px;
  min-width: 52px;
  font-variant-numeric: tabular-nums;
}

.zoomButton:hover:not(:disabled),
.zoomValue:hover {
  background: var(--tf-media-hover);
}

.zoomButton:disabled {
  opacity: 0.36;
  cursor: not-allowed;
}

.stageHint {
  position: absolute;
  left: 50%;
  bottom: 12px;
  transform: translateX(-50%);
  margin: 0;
  padding: 4px 10px;
  border-radius: 999px;
  font-size: 11px;
  color: var(--tf-media-text-dim);
  background: var(--tf-media-chip);
  pointer-events: none;
  white-space: nowrap;
}

.previewMediaStage {
  align-items: center;
  justify-content: center;
  padding: 20px;
}

.previewVideo {
  max-width: 100%;
  max-height: calc(100% - 56px);
  width: auto;
  height: auto;
  border-radius: 10px;
  background: var(--tf-media-bg);
  outline: none;
  box-shadow: var(--tf-shadow-media-strong);
}

.previewAudioStage {
  padding: 28px;
}

.audioCard {
  width: min(420px, 100%);
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 8px;
  padding: 28px 24px 22px;
  border-radius: var(--tf-r-card, 20px);
  border: 1px solid var(--tf-line);
  background: var(--tf-glass-card);
  box-shadow:
    inset 0 1px 0 var(--tf-specular-top),
    var(--tf-shadow-card);
}

.audioArtwork {
  width: 92px;
  height: 92px;
  display: grid;
  place-items: center;
  border-radius: 26px;
  background:
    radial-gradient(circle at 30% 20%, color-mix(in srgb, var(--tf-type-audio) 34%, transparent), transparent 62%),
    var(--tf-glass-inset);
  color: var(--tf-type-audio);
  margin-bottom: 6px;
}

.audioName {
  margin: 0;
  max-width: 100%;
  font-size: 14px;
  font-weight: 600;
  color: var(--tf-text);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.audioMeta {
  margin: 0;
  font-size: 12px;
  color: var(--tf-text-3);
  font-variant-numeric: tabular-nums;
}

.previewAudio {
  width: 100%;
  margin-top: 12px;
  accent-color: var(--tf-accent);
}

.seekBar {
  flex: none;
  width: min(100%, 560px);
  margin-top: 12px;
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
  padding: 8px 10px;
  border-radius: 14px;
  border: 1px solid var(--tf-line);
  background: var(--tf-glass-card);
  color: var(--tf-text-2);
  font-size: 12px;
  box-shadow: inset 0 1px 0 var(--tf-specular-top);
}

.seekClock {
  flex: none;
  font-variant-numeric: tabular-nums;
  color: var(--tf-text);
  white-space: nowrap;
}

.seekInput {
  flex: 1 1 140px;
  min-width: 0;
  height: 28px;
  padding: 0 10px;
  border-radius: 999px;
  border: 1px solid var(--tf-line);
  background: var(--tf-glass-inset);
  color: var(--tf-text);
  font-size: 12px;
  outline: none;
}

.seekInput::placeholder {
  color: var(--tf-text-3);
}

.seekInput:focus {
  border-color: color-mix(in srgb, var(--tf-accent) 55%, var(--tf-line));
}

.seekButton {
  flex: none;
  height: 28px;
  padding: 0 14px;
  border-radius: 999px;
  border: 1px solid var(--tf-line);
  background: var(--tf-glass-card);
  color: var(--tf-text);
  font-size: 12px;
  cursor: pointer;
}

.seekButton:hover:not(:disabled) {
  border-color: color-mix(in srgb, var(--tf-accent) 50%, var(--tf-line));
}

.seekButton:disabled {
  opacity: 0.5;
  cursor: not-allowed;
}

.seekError {
  flex: 1 1 100%;
  margin: 0;
  font-size: 11.5px;
  line-height: 1.4;
  color: var(--tf-danger);
}

.previewTextStage {
  overflow: auto;
  padding: 18px 20px 20px;
  background: var(--tf-glass-inset);
}

.textViewerHead {
  flex: none;
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: 12px;
  margin-bottom: 12px;
}

.textViewerName {
  font-size: 13px;
  font-weight: 600;
  color: var(--tf-text);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.textViewerMeta {
  flex: none;
  font-size: 11.5px;
  color: var(--tf-text-3);
  font-variant-numeric: tabular-nums;
}

.previewText {
  margin: 0;
  padding: 14px 16px;
  border-radius: var(--tf-r-control, 14px);
  border: 1px solid var(--tf-line);
  background: var(--tf-glass-card);
  color: var(--tf-text);
  font-family: "JetBrains Mono", "Cascadia Mono", Consolas, "Courier New", monospace;
  font-size: 12.5px;
  line-height: 1.7;
  white-space: pre-wrap;
  word-break: break-word;
  overflow-wrap: anywhere;
  tab-size: 2;
}

.textNotice {
  margin: 10px 2px 0;
  font-size: 12px;
  color: var(--tf-text-3);
}

.stageState {
  flex: 1;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 10px;
  padding: 32px;
  text-align: center;
  font-size: 13px;
  color: var(--tf-text-2);
}

.stageState p {
  margin: 0;
}

.stageRetry {
  height: 30px;
  padding: 0 14px;
  border-radius: 999px;
  border: 1px solid var(--tf-line);
  background: var(--tf-glass-card);
  color: var(--tf-text);
  font-size: 12.5px;
  cursor: pointer;
}

.stageRetry:hover {
  border-color: color-mix(in srgb, var(--tf-accent) 50%, var(--tf-line));
}

.spin {
  animation: assetSpin 1s linear infinite;
}

@keyframes assetSpin {
  to {
    transform: rotate(360deg);
  }
}

/* ---------- 右侧信息面板 ---------- */

.previewSide {
  display: flex;
  flex-direction: column;
  min-height: 0;
  min-width: 0;
  border-left: 1px solid var(--tf-line);
  background: var(--tf-glass-card);
}

.sideScroll {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  padding: 16px 18px 8px;
  display: flex;
  flex-direction: column;
  gap: 16px;
}

.sideConflict,
.sideError {
  margin: 0;
  padding: 8px 10px;
  border-radius: 10px;
  font-size: 12px;
  line-height: 1.5;
  word-break: break-word;
}

.sideConflict {
  color: var(--tf-type-text);
  background: color-mix(in srgb, var(--tf-type-text) 14%, transparent);
  border: 1px solid color-mix(in srgb, var(--tf-type-text) 32%, transparent);
}

.sideError {
  color: var(--tf-danger);
  background: color-mix(in srgb, var(--tf-danger) 10%, transparent);
  border: 1px solid color-mix(in srgb, var(--tf-danger) 28%, transparent);
}

.sideSection {
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.sideLabel {
  margin: 0;
  font-size: 11.5px;
  font-weight: 600;
  letter-spacing: 0.04em;
  color: var(--tf-text-3);
}

.sideSectionRow {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
}

.workflowSection {
  padding: 10px 12px;
  border-radius: 12px;
  border: 1px solid var(--tf-line-soft, var(--tf-line));
  background: var(--tf-glass-inset);
}

.workflowHeader {
  align-items: flex-start;
}

.workflowStatus {
  flex: none;
  padding: 2px 8px;
  border-radius: 999px;
  font-size: 11px;
  font-weight: 600;
  line-height: 1.5;
  border: 1px solid var(--tf-line);
  color: var(--tf-text-2);
  background: var(--tf-glass-card);
}

.workflowStatus.is-ok {
  color: var(--tf-accent);
  border-color: color-mix(in srgb, var(--tf-accent) 36%, transparent);
  background: var(--tf-accent-soft);
}

.workflowStatus.is-warn {
  color: var(--tf-type-text);
  border-color: color-mix(in srgb, var(--tf-type-text) 36%, transparent);
  background: color-mix(in srgb, var(--tf-type-text) 14%, transparent);
}

.workflowStatus.is-error {
  color: var(--tf-danger);
  border-color: color-mix(in srgb, var(--tf-danger) 34%, transparent);
  background: color-mix(in srgb, var(--tf-danger) 10%, transparent);
}

.workflowActions {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}

.workflowActions .pillButton {
  height: 28px;
  padding: 0 10px;
  border-radius: 8px;
  font-size: 12px;
}

.workflowReuseButton {
  font-weight: 600;
}

.workflowNotice {
  margin: 0;
  padding: 7px 9px;
  border-radius: 8px;
  font-size: 12px;
  line-height: 1.55;
  word-break: break-word;
  color: var(--tf-text-2);
  background: var(--tf-glass-card);
  border: 1px solid var(--tf-line);
}

.workflowNotice.is-warn {
  color: var(--tf-type-text);
  background: color-mix(in srgb, var(--tf-type-text) 14%, transparent);
  border-color: color-mix(in srgb, var(--tf-type-text) 32%, transparent);
}

.workflowNotice.is-error {
  color: var(--tf-danger);
  background: color-mix(in srgb, var(--tf-danger) 10%, transparent);
  border-color: color-mix(in srgb, var(--tf-danger) 28%, transparent);
}

.workflowHint,
.workflowEmpty {
  margin: 0;
  font-size: 12px;
  line-height: 1.5;
  color: var(--tf-text-3);
}

.workflowMeta dd {
  text-align: right;
  word-break: break-word;
}

.workflowNoticeList,
.workflowList {
  margin: 0;
  padding: 0;
  list-style: none;
  display: flex;
  flex-direction: column;
  gap: 4px;
}

.workflowNoticeList li {
  position: relative;
  padding-left: 10px;
  font-size: 12px;
  line-height: 1.55;
  color: var(--tf-text-2);
  word-break: break-word;
}

.workflowNoticeList li::before {
  content: "";
  position: absolute;
  left: 0;
  top: 7px;
  width: 4px;
  height: 4px;
  border-radius: 50%;
  background: var(--tf-text-3);
}

.workflowBlock {
  display: flex;
  flex-direction: column;
  gap: 5px;
  min-width: 0;
  padding-top: 7px;
  border-top: 1px dashed var(--tf-line);
}

.workflowHeading {
  margin: 0;
  font-size: 12px;
  font-weight: 600;
  color: var(--tf-text-2);
}

.workflowNode {
  border-radius: 8px;
  border: 1px solid var(--tf-line);
  background: var(--tf-glass-card);
  padding: 6px 8px;
}

.workflowNodeSummary {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  cursor: pointer;
  font-size: 12px;
  color: var(--tf-text);
  outline: none;
  list-style-position: inside;
}

.workflowNodeSummary:focus-visible {
  outline: 2px solid var(--tf-accent);
  outline-offset: 2px;
  border-radius: 4px;
}

.workflowNodeTitle {
  min-width: 0;
  overflow-wrap: anywhere;
  font-weight: 500;
}

.workflowNodeType {
  flex: none;
  font-size: 11px;
  color: var(--tf-text-3);
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
}

.workflowNodeBody {
  display: flex;
  flex-direction: column;
  gap: 5px;
  padding: 6px 2px 2px;
}

.workflowNodeId {
  margin: 0;
  font-size: 11px;
  color: var(--tf-text-3);
  word-break: break-all;
}

.workflowParams {
  margin: 0;
  display: flex;
  flex-direction: column;
  gap: 4px;
}

.workflowParamRow {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: 10px;
  font-size: 12px;
  line-height: 1.5;
}

.workflowParamRow dt {
  flex: none;
  max-width: 44%;
  color: var(--tf-text-3);
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
  font-size: 11px;
  word-break: break-word;
}

.workflowParamRow dd {
  margin: 0;
  min-width: 0;
  color: var(--tf-text-2);
  text-align: right;
  word-break: break-word;
  overflow-wrap: anywhere;
}

.workflowList li {
  font-size: 12px;
  line-height: 1.55;
  color: var(--tf-text-2);
  word-break: break-word;
}

.workflowLink {
  overflow-wrap: anywhere;
}

.workflowReference {
  display: flex;
  flex-wrap: wrap;
  align-items: baseline;
  gap: 4px 6px;
}

.workflowRefKind {
  flex: none;
  padding: 1px 6px;
  border-radius: 6px;
  border: 1px solid var(--tf-line);
  background: var(--tf-glass-card);
  font-size: 11px;
  color: var(--tf-text-3);
}

.workflowRefTarget {
  min-width: 0;
  overflow-wrap: anywhere;
}

.workflowRefStatus {
  color: var(--tf-accent);
  font-weight: 500;
}

.workflowReference.is-unavailable .workflowRefStatus {
  color: var(--tf-type-text);
}

.workflowRedaction {
  display: flex;
  flex-wrap: wrap;
  align-items: baseline;
  gap: 4px 6px;
}

.workflowRedactionPath {
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
  font-size: 11px;
  color: var(--tf-text-3);
  word-break: break-all;
}

.workflowRedactionSource {
  font-size: 11px;
  color: var(--tf-text-3);
}

.metaList {
  margin: 0;
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.metaRow {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: 14px;
  font-size: 12.5px;
}

.metaRow dt {
  flex: none;
  color: var(--tf-text-3);
}

.metaRow dd {
  margin: 0;
  color: var(--tf-text-2);
  text-align: right;
  word-break: break-all;
  font-variant-numeric: tabular-nums;
}

.nameEditor,
.tagEditor {
  display: flex;
  align-items: center;
  gap: 6px;
}

.sideInput {
  flex: 1;
  min-width: 0;
  height: 32px;
  padding: 0 10px;
  border-radius: 10px;
  border: 1px solid var(--tf-line);
  background: var(--tf-glass-inset);
  color: var(--tf-text);
  font-size: 12.5px;
  outline: none;
  transition: border-color var(--tf-dur-fast) var(--tf-ease-standard);
}

.sideInput:focus {
  border-color: color-mix(in srgb, var(--tf-accent) 58%, transparent);
}

.sideInput::placeholder {
  color: var(--tf-text-3);
}

.sideInput:disabled {
  opacity: 0.6;
}

.pillButton {
  flex: none;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  gap: 6px;
  height: 32px;
  padding: 0 12px;
  border-radius: 10px;
  border: 1px solid color-mix(in srgb, var(--tf-accent) 40%, transparent);
  background: var(--tf-accent-soft);
  color: var(--tf-accent);
  font-size: 12.5px;
  font-weight: 500;
  cursor: pointer;
  transition:
    background-color var(--tf-dur-fast) var(--tf-ease-standard),
    opacity var(--tf-dur-fast) var(--tf-ease-standard);
}

.pillButton:hover:not(:disabled) {
  background: color-mix(in srgb, var(--tf-accent) 22%, transparent);
}

.pillButton:disabled {
  opacity: 0.42;
  cursor: not-allowed;
}

.sideReadonly {
  margin: 0;
  font-size: 12.5px;
  line-height: 1.55;
  color: var(--tf-text-2);
  word-break: break-word;
}

.sideHint {
  margin: 0;
  font-size: 11.5px;
  color: var(--tf-text-3);
}

.favoriteToggle {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  height: 28px;
  padding: 0 10px;
  border-radius: 999px;
  border: 1px solid var(--tf-line);
  background: var(--tf-glass-inset);
  color: var(--tf-text-2);
  font-size: 12px;
  cursor: pointer;
  transition:
    color var(--tf-dur-fast) var(--tf-ease-standard),
    border-color var(--tf-dur-fast) var(--tf-ease-standard),
    background-color var(--tf-dur-fast) var(--tf-ease-standard);
}

.favoriteToggle:hover:not(:disabled) {
  color: var(--tf-text);
}

.favoriteToggle.active {
  color: var(--tf-type-text);
  border-color: color-mix(in srgb, var(--tf-type-text) 42%, transparent);
  background: color-mix(in srgb, var(--tf-type-text) 12%, transparent);
}

.favoriteToggle:disabled {
  opacity: 0.5;
  cursor: not-allowed;
}

.curateToggle {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  height: 28px;
  padding: 0 10px;
  border-radius: 999px;
  border: 1px solid var(--tf-line);
  background: var(--tf-glass-inset);
  color: var(--tf-text-2);
  font-size: 12px;
  cursor: pointer;
  transition:
    color var(--tf-dur-fast) var(--tf-ease-standard),
    border-color var(--tf-dur-fast) var(--tf-ease-standard),
    background-color var(--tf-dur-fast) var(--tf-ease-standard);
}

.curateToggle:hover:not(:disabled) {
  color: var(--tf-text);
}

.curateToggle.active {
  color: var(--tf-accent);
  border-color: color-mix(in srgb, var(--tf-accent) 42%, transparent);
  background: var(--tf-accent-soft);
}

.curateToggle:disabled {
  opacity: 0.5;
  cursor: not-allowed;
}

.genParamsLabel {
  margin-top: 2px;
}

.genParamsList {
  gap: 4px;
}

.genParamRow dd {
  flex: 1;
  min-width: 0;
  white-space: pre-wrap;
  overflow-wrap: anywhere;
}

.sideTags {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}

.sideTag {
  display: inline-flex;
  align-items: center;
  gap: 3px;
  height: 24px;
  padding: 0 4px 0 9px;
  border-radius: 999px;
  border: 1px solid var(--tf-line);
  background: var(--tf-glass-inset);
  color: var(--tf-text-2);
  font-size: 12px;
}

.sideTagRemove {
  width: 18px;
  height: 18px;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  border: none;
  border-radius: 999px;
  background: transparent;
  color: var(--tf-text-3);
  cursor: pointer;
}

.sideTagRemove:hover:not(:disabled) {
  color: var(--tf-text);
  background: var(--tf-glass-card);
}

.profileLinkSection {
  min-width: 0;
}

.linkedProfileList {
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.linkedProfileItem {
  display: flex;
  align-items: center;
  gap: 7px;
  min-width: 0;
  padding: 6px 8px;
  border-radius: 9px;
  border: 1px solid var(--tf-line);
  background: color-mix(in srgb, var(--tf-accent) 6%, transparent);
}

.linkedProfileBadge {
  flex-shrink: 0;
  padding: 1px 6px;
  border-radius: 999px;
  font-size: 10px;
  color: var(--tf-accent);
  background: color-mix(in srgb, var(--tf-accent) 14%, transparent);
}

.linkedProfileName {
  min-width: 0;
  flex: 1;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-size: 12.5px;
}

.profileLinkEditor {
  display: flex;
  align-items: center;
  gap: 7px;
  margin-top: 4px;
}

.profileLinkSelect {
  min-width: 0;
  flex: 1;
}

.sideFooter {
  flex: none;
  display: flex;
  flex-direction: column;
  gap: 8px;
  padding: 12px 18px 16px;
  border-top: 1px solid var(--tf-line);
}

.dangerButton {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  gap: 6px;
  height: 32px;
  border-radius: 999px;
  border: 1px solid transparent;
  background: transparent;
  color: var(--tf-text-3);
  font-size: 12.5px;
  cursor: pointer;
  transition:
    color var(--tf-dur-fast) var(--tf-ease-standard),
    background-color var(--tf-dur-fast) var(--tf-ease-standard),
    border-color var(--tf-dur-fast) var(--tf-ease-standard);
}

.dangerButton:hover:not(:disabled) {
  color: var(--tf-danger);
  background: color-mix(in srgb, var(--tf-danger) 9%, transparent);
  border-color: color-mix(in srgb, var(--tf-danger) 28%, transparent);
}

.dangerButton:disabled {
  opacity: 0.5;
  cursor: not-allowed;
}

.previewHeaderRight {
  display: inline-flex;
  align-items: center;
  gap: 10px;
  flex: none;
}

.previewNav {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  height: 32px;
  padding: 0 4px;
  border-radius: 999px;
  border: 1px solid var(--tf-line);
  background: var(--tf-glass-inset);
}

.previewNavButton {
  width: 26px;
  height: 26px;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  border: none;
  border-radius: 999px;
  background: transparent;
  color: var(--tf-text-2);
  cursor: pointer;
  transition:
    color var(--tf-dur-fast) var(--tf-ease-standard),
    background-color var(--tf-dur-fast) var(--tf-ease-standard);

  &:hover:not(:disabled) {
    color: var(--tf-text);
    background: var(--tf-glass-card);
  }

  &:disabled {
    opacity: 0.35;
    cursor: not-allowed;
  }
}

.previewNavPos {
  min-width: 74px;
  text-align: center;
  font-size: 12px;
  color: var(--tf-text-2);
  font-variant-numeric: tabular-nums;
  white-space: nowrap;
}

.detailSection {
  padding-top: 2px;
  border-top: 1px solid var(--tf-line);
}

.detailToggle {
  display: flex;
  align-items: center;
  gap: 6px;
  width: 100%;
  padding: 4px 0;
  border: none;
  background: transparent;
  color: var(--tf-text-2);
  text-align: left;
  cursor: pointer;

  &:hover {
    color: var(--tf-text);
  }

  .sideLabel {
    flex: 1;
  }
}

.detailToggleHint {
  font-size: 11.5px;
  color: var(--tf-text-3);
}

.detailList {
  margin: 2px 0 0;
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.detailRow {
  display: grid;
  grid-template-columns: 82px minmax(0, 1fr);
  gap: 10px;
  align-items: baseline;
  font-size: 12.5px;
  line-height: 1.5;

  dt {
    color: var(--tf-text-3);
  }

  dd {
    margin: 0;
    min-width: 0;
    color: var(--tf-text);
    overflow-wrap: anywhere;
  }
}

.previewEmpty {
  padding: 60px 24px;
  text-align: center;
  font-size: 13px;
  color: var(--tf-text-2);
}

@media (prefers-reduced-motion: reduce) {
  .modalClose,
  .previewImage,
  .zoomButton,
  .zoomValue,
  .pillButton,
  .favoriteToggle,
  .dangerButton,
  .sideTagRemove {
    transition-duration: 0.01ms !important;
  }

  .spin {
    animation-duration: 1.6s;
  }
}

/* T5: keyboard focus ring for custom controls (docs/design.md focus-visible contract). */
button:focus-visible,
a:focus-visible,
input:focus-visible,
select:focus-visible,
textarea:focus-visible,
[role="button"]:focus-visible {
  outline: 2px solid var(--tf-accent);
  outline-offset: 2px;
}
</style>
