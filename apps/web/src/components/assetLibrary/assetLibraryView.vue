<template>
  <section class="assetLibrary" aria-label="素材库">
    <!-- ==================== 页头 ==================== -->
    <header class="libraryHero">
      <div class="heroText">
        <span class="heroEyebrow">
          <span class="eyebrowDot" aria-hidden="true"></span>
          TakeOne 素材库
        </span>
        <h2 class="heroTitle">{{ isProjectScope ? "项目素材库" : "个人素材库" }}</h2>
        <p class="heroSubtitle">
          {{
            isProjectScope
              ? "项目内共享的图片、音视频与文本素材，按项目成员权限访问。"
              : "图片、音视频与文本原件集中保存在这里，随时预览与下载。"
          }}
        </p>
      </div>
      <liquidButton
        variant="primary"
        shape="pill"
        :disabled="!ready || !canUpload"
        :title="ready && !canUpload ? '当前项目角色仅可查看素材' : undefined"
        data-testid="asset-upload-trigger"
        @click="openUpload">
        <template #icon><IconCloudUpload :size="17" /></template>
        上传素材
      </liquidButton>
    </header>

    <div v-if="!ready" class="libraryState libraryStateCompact" role="status">
      <span class="emptyArt" aria-hidden="true"><IconFolder :size="32" stroke="1.3" /></span>
      <p class="stateTitle">尚未选择项目</p>
      <p class="stateDesc">请先进入一个项目，再查看项目素材库。</p>
    </div>

    <div v-else class="libraryWorkspace" :class="{ categoryCollapsed }">
      <!-- ==================== 文件夹侧栏 ==================== -->
      <aside v-show="!categoryCollapsed" id="assetFolderPanel" class="folderPanel" aria-label="文件夹">
        <div class="folderHead">
          <h3 class="folderTitle">文件夹</h3>
          <button
            type="button"
            class="folderAdd"
            aria-label="新建文件夹"
            title="新建文件夹"
            @click="promptCreateFolder(selectedFolderId)">
            <IconFolderPlus :size="16" />
          </button>
        </div>
        <nav class="folderNav" aria-label="文件夹树">
          <button
            type="button"
            class="folderItem"
            :class="{ active: folderFilter === 'all' }"
            :aria-current="folderFilter === 'all' ? 'true' : undefined"
            @click="selectFolder('all')">
            <IconStack2 :size="15" aria-hidden="true" />
            <span class="folderName">全部素材</span>
          </button>
          <button
            type="button"
            class="folderItem"
            :class="{ active: folderFilter === 'root' }"
            :aria-current="folderFilter === 'root' ? 'true' : undefined"
            @click="selectFolder('root')">
            <IconInbox :size="15" aria-hidden="true" />
            <span class="folderName">未分类</span>
          </button>

          <p v-if="foldersLoading && !flatFolders.length" class="folderHint">正在加载文件夹…</p>
          <p v-else-if="foldersError" class="folderHint folderHintError">{{ foldersError }}</p>

          <div
            v-for="entry in flatFolders"
            :key="entry.node.id"
            class="folderRow"
            :style="{ paddingLeft: `${entry.depth * 12}px` }">
            <button
              v-if="entry.hasChildren"
              type="button"
              class="folderCaret"
              :aria-label="entry.expanded ? `折叠 ${entry.node.name}` : `展开 ${entry.node.name}`"
              :aria-expanded="entry.expanded"
              @click="toggleFolder(entry.node.id)">
              <component :is="entry.expanded ? IconChevronDown : IconChevronRight" :size="13" />
            </button>
            <span v-else class="folderCaretSpacer" aria-hidden="true"></span>
            <button
              type="button"
              class="folderItem folderItemTree"
              :class="{ active: folderFilter === entry.node.id }"
              :aria-current="folderFilter === entry.node.id ? 'true' : undefined"
              :title="entry.node.name"
              @click="selectFolder(entry.node.id)">
              <component :is="entry.hasChildren && entry.expanded ? IconFolderOpen : IconFolder" :size="15" aria-hidden="true" />
              <span class="folderName">{{ entry.node.name }}</span>
              <span v-if="entry.node.assetCount" class="folderCount">{{ entry.node.assetCount }}</span>
            </button>
            <span class="folderActions">
              <button
                type="button"
                class="folderAction"
                :aria-label="`在 ${entry.node.name} 中新建子文件夹`"
                title="新建子文件夹"
                @click="promptCreateFolder(entry.node.id)">
                <IconFolderPlus :size="13" />
              </button>
              <button
                type="button"
                class="folderAction"
                :aria-label="`重命名文件夹 ${entry.node.name}`"
                title="重命名"
                @click="promptRenameFolder(entry.node)">
                <IconPencil :size="13" />
              </button>
              <button
                type="button"
                class="folderAction"
                :aria-label="`移动文件夹 ${entry.node.name}`"
                title="移动"
                data-testid="asset-folder-move"
                @click="promptMoveFolder(entry.node)">
                <IconFolderSymlink :size="13" />
              </button>
              <button
                type="button"
                class="folderAction folderActionDanger"
                :aria-label="`删除文件夹 ${entry.node.name}`"
                title="删除"
                @click="promptDeleteFolder(entry.node)">
                <IconTrash :size="13" />
              </button>
            </span>
          </div>
          <p v-if="!foldersLoading && !foldersError && !flatFolders.length" class="folderHint">
            还没有文件夹，点击右上角 + 新建。
          </p>
        </nav>
      </aside>

      <!-- ==================== 主内容 ==================== -->
      <div class="libraryMain">
        <div class="libraryToolbar">
          <div class="viewTabs" role="tablist" aria-label="素材视图">
            <button
              v-for="tab in viewTabs"
              :key="tab.value"
              type="button"
              role="tab"
              class="viewTab"
              :class="{ active: activeView === tab.value }"
              :aria-selected="activeView === tab.value"
              @click="activeView = tab.value">
              <component :is="tab.icon" :size="15" aria-hidden="true" />
              <span>{{ tab.label }}</span>
            </button>
          </div>
          <div class="toolbarRight">
            <div class="searchBox">
              <IconSearch class="searchIcon" :size="16" aria-hidden="true" />
              <input
                v-model="searchInput"
                class="searchInput"
                type="search"
                placeholder="搜索素材名称、标签或创作资产"
                aria-label="搜索素材或创作资产名称"
                autocomplete="off" />
              <button v-if="searchInput" type="button" class="searchClear" aria-label="清除搜索" @click="clearSearch">
                <IconX :size="13" />
              </button>
            </div>
            <select v-if="activeView !== 'recent'" v-model="sort" class="sortSelect" aria-label="排序方式">
              <option v-for="opt in sortOptions" :key="opt.value" :value="opt.value">{{ opt.label }}</option>
            </select>
          </div>
        </div>

        <div class="displayRow">
          <button
            type="button"
            class="toolbarToggle"
            data-testid="asset-category-toggle"
            :aria-expanded="!categoryCollapsed"
            aria-controls="assetFolderPanel"
            :title="categoryCollapsed ? '展开分类侧栏' : '收起分类侧栏'"
            @click="categoryCollapsed = !categoryCollapsed">
            <component :is="categoryCollapsed ? IconChevronRight : IconChevronLeft" :size="14" aria-hidden="true" />
            <span>分类</span>
          </button>
          <div class="layoutSwitch" role="group" aria-label="素材布局">
            <button
              v-for="mode in layoutModes"
              :key="mode.value"
              type="button"
              class="layoutButton"
              :class="{ active: layoutMode === mode.value }"
              :aria-pressed="layoutMode === mode.value"
              :aria-label="`${mode.label}视图`"
              :title="`${mode.label}视图`"
              :data-layout="mode.value"
              @click="setLayoutMode(mode.value)">
              <component :is="layoutIcon(mode.value)" :size="15" aria-hidden="true" />
              <span>{{ mode.label }}</span>
            </button>
          </div>
          <div v-if="supportsThumbSize(layoutMode)" class="thumbSwitch" role="group" aria-label="缩略图大小">
            <IconPhoto :size="14" class="thumbIcon" aria-hidden="true" />
            <button
              v-for="size in thumbSizeOptions"
              :key="size.value"
              type="button"
              class="thumbButton"
              :class="{ active: thumbSize === size.value }"
              :aria-pressed="thumbSize === size.value"
              :aria-label="`缩略图${size.label}`"
              :data-thumb-size="size.value"
              @click="setThumbSize(size.value)">
              {{ size.label }}
            </button>
          </div>
          <span v-else class="layoutHint">列表视图使用固定行高缩略图</span>
        </div>

        <div v-if="hasActiveFilters" class="activeFilters" role="region" aria-label="当前筛选条件">
          <span class="activeFiltersLabel">当前筛选</span>
          <button
            v-for="chip in activeFilterChips"
            :key="chip.key"
            type="button"
            class="activeFilterChip"
            :aria-label="`移除筛选 ${chip.label}`"
            :title="`移除筛选 ${chip.label}`"
            @click="removeActiveFilter(chip.key)">
            <span class="activeFilterChipText">{{ chip.label }}</span>
            <IconX :size="12" aria-hidden="true" />
          </button>
          <button type="button" class="activeFiltersClear" @click="clearFilters">清除全部筛选</button>
        </div>

        <div class="filterRow">
          <div class="filterGroup" role="group" aria-label="按类型筛选">
            <button
              v-for="type in typeFilters"
              :key="type.value"
              type="button"
              class="filterChip"
              :class="{ active: selectedTypes.includes(type.value) }"
              :aria-pressed="selectedTypes.includes(type.value)"
              @click="toggleType(type.value)">
              <component :is="type.icon" :size="14" aria-hidden="true" />
              {{ type.label }}
            </button>
          </div>
          <div class="filterGroup profileFilterGroup" role="group" aria-label="按创作资产筛选">
            <button
              v-if="creativeProfiles.length"
              type="button"
              class="filterChip profileChip"
              :class="{ active: profileFilter === '' }"
              :aria-pressed="profileFilter === ''"
              data-testid="profile-filter-all"
              @click="profileFilter = ''">
              <span>全部档案</span>
              <span class="tagCount">{{ linkedAssetCount }}</span>
            </button>
            <button
              v-for="profile in creativeProfiles"
              :key="profile.id"
              type="button"
              class="filterChip tagChip profileChip"
              :class="{ active: profileFilter === profile.id }"
              :aria-pressed="profileFilter === profile.id"
              :title="`${profile.typeName} · ${profile.name} · ${profile.assetCount} 个素材`"
              data-testid="profile-filter-chip"
              :data-profile-id="profile.id"
              @click="toggleProfileGroup(profile.id)">
              <span class="tagName">{{ profile.name }}</span>
              <span class="tagCount">{{ profile.assetCount }}</span>
            </button>
            <button
              type="button"
              class="filterChip profileManageChip"
              data-testid="profile-manager-open"
              title="管理创作资产类型、字段与档案"
              @click="profileManagerOpen = true">
              <IconStack2 :size="14" aria-hidden="true" />
              <span>管理档案</span>
            </button>
            <button
              type="button"
              class="filterChip profileManageChip"
              data-testid="curation-open"
              title="待整理候选、人工纠错与授权后模型分析"
              @click="curationOpen = true">
              <IconSparkles :size="14" aria-hidden="true" />
              <span>待整理</span>
            </button>
          </div>
          <div v-if="visibleTagCounts.length" class="filterGroup tagFilterGroup" role="group" aria-label="按标签筛选">
            <button
              v-for="tag in visibleTagCounts"
              :key="tag.name"
              type="button"
              class="filterChip tagChip"
              :class="{ active: selectedTags.includes(tag.name) }"
              :aria-pressed="selectedTags.includes(tag.name)"
              :title="`#${tag.name}`"
              @click="toggleTag(tag.name)">
              <span class="tagName">#{{ tag.name }}</span>
              <span v-if="tag.count > 0" class="tagCount">{{ tag.count }}</span>
            </button>
          </div>
        </div>

        <div v-if="activeProfile" class="profileGroupBanner" role="status" data-testid="profile-group-summary">
          <span class="profileGroupIcon" aria-hidden="true"><IconStack2 :size="16" /></span>
          <div class="profileGroupText">
            <strong>{{ activeProfile.name }}</strong>
            <span>{{ activeProfile.typeName }} · 已关联 {{ activeProfile.assetCount }} 个素材（当前筛选下共 {{ total }} 个）</span>
          </div>
          <button type="button" class="profileGroupAction" @click="profileFilter = ''">查看全部素材</button>
        </div>

        <div v-if="selectedCount > 0" class="batchBar" role="region" aria-label="批量操作" data-testid="asset-batch-bar">
          <div class="batchSummary">
            <button
              type="button"
              class="batchSelectAll"
              :aria-pressed="allLoadedSelected"
              :disabled="batchBusy || items.length === 0"
              @click="toggleSelectAllLoaded">
              {{ allLoadedSelected ? "取消全选" : "全选已显示" }}
            </button>
            <span class="batchCount" role="status" aria-live="polite">已选 {{ selectedCount }} 项</span>
            <button type="button" class="batchClear" :disabled="batchBusy" @click="clearSelection">取消选择</button>
          </div>
          <div class="batchActions">
            <button type="button" class="batchButton" :disabled="batchBusy" @click="runBatchFavorite(true)">
              <IconStar :size="14" aria-hidden="true" /><span>收藏</span>
            </button>
            <button type="button" class="batchButton" :disabled="batchBusy" @click="runBatchFavorite(false)">
              <IconStarOff :size="14" aria-hidden="true" /><span>取消收藏</span>
            </button>
            <button type="button" class="batchButton" :disabled="batchBusy" @click="openBatchMove">
              <IconFolderSymlink :size="14" aria-hidden="true" /><span>移动</span>
            </button>
            <button type="button" class="batchButton" :disabled="batchBusy" @click="openBatchTags('add')">
              <IconTag :size="14" aria-hidden="true" /><span>添加标签</span>
            </button>
            <button type="button" class="batchButton" :disabled="batchBusy" @click="openBatchTags('remove')">
              <IconTag :size="14" aria-hidden="true" /><span>移除标签</span>
            </button>
            <button type="button" class="batchButton batchButtonDanger" :disabled="batchBusy" @click="runBatchDelete">
              <IconTrash :size="14" aria-hidden="true" /><span>删除</span>
            </button>
          </div>
        </div>

        <div
          v-if="batchReport"
          class="batchReport"
          :class="{ hasFailures: batchReport.failed.length > 0 }"
          role="status"
          aria-live="polite"
          data-testid="asset-batch-result">
          <div class="batchReportHead">
            <span class="batchReportTitle">{{ batchReportTitle }}</span>
            <button type="button" class="batchReportClose" aria-label="关闭批量结果" @click="batchReport = null">
              <IconX :size="13" aria-hidden="true" />
            </button>
          </div>
          <ul v-if="batchReport.failed.length" class="batchFailureList" aria-label="失败项">
            <li
              v-for="failure in batchReport.failed"
              :key="failure.id"
              class="batchFailureItem"
              :data-failure-id="failure.id">
              <span class="batchFailureName" :title="failure.name">{{ failure.name }}</span>
              <span class="batchFailureMsg">
                {{ failure.message }}<template v-if="failure.status">（HTTP {{ failure.status }}<template v-if="failure.code"> · {{ failure.code }}</template>）</template>
              </span>
            </li>
          </ul>
        </div>

        <div v-if="operationNotice" class="operationNotice" :class="`is-${operationNotice.kind}`" role="status" data-testid="asset-copy-update-notice">
          <span class="operationNoticeText">{{ operationNotice.text }}</span>
          <button type="button" class="operationNoticeClose" aria-label="关闭操作提示" @click="operationNotice = null">
            <IconX :size="14" aria-hidden="true" />
          </button>
        </div>

        <!-- 加载失败 -->
        <div v-if="loadError" class="libraryState libraryStateError" role="alert">
          <IconAlertCircle :size="30" aria-hidden="true" />
          <p class="stateTitle">素材加载失败</p>
          <p class="stateDesc">{{ loadError }}</p>
          <liquidButton variant="glass" shape="pill" @click="fetchAssets(false)">
            <template #icon><IconRefresh :size="15" /></template>
            重试
          </liquidButton>
        </div>

        <!-- 首次加载骨架 -->
        <div v-else-if="loading && items.length === 0" class="assetGrid" aria-busy="true" aria-label="正在加载素材">
          <div v-for="n in 8" :key="n" class="assetSkeleton">
            <div class="skeletonMedia"></div>
            <div class="skeletonLine skeletonW70"></div>
            <div class="skeletonLine skeletonW45"></div>
          </div>
        </div>

        <!-- 空态 -->
        <div v-else-if="items.length === 0" class="libraryState">
          <span class="emptyArt" aria-hidden="true"><IconPhotoOff :size="34" stroke="1.3" /></span>
          <p class="stateTitle">{{ hasActiveFilters ? "没有找到匹配的素材" : "素材库还是空的" }}</p>
          <p class="stateDesc">
            {{
              hasActiveFilters
                ? "换个关键词或清除筛选条件试试。"
                : "上传第一张图片、一段音视频或文本文件，开始整理你的素材。"
            }}
          </p>
          <div class="stateActions">
            <liquidButton v-if="hasActiveFilters" variant="glass" shape="pill" @click="clearFilters">清除筛选</liquidButton>
            <liquidButton v-else variant="primary" shape="pill" @click="openUpload">
              <template #icon><IconCloudUpload :size="16" /></template>
              上传素材
            </liquidButton>
          </div>
        </div>

        <!-- 素材网格 -->
        <template v-else>
          <div
            class="assetGrid"
            :class="[`layout-${layoutMode}`, { refreshing: loading }]"
            :style="{ '--assetTileMin': `${thumbMinPx}px` }"
            :data-layout="layoutMode"
            :data-thumb-size="layoutMode === 'list' ? undefined : thumbSize">
            <assetCard
              v-for="asset in items"
              :key="asset.id"
              :asset="asset"
              :layout="layoutMode"
              :selected="selectedIds.has(asset.id)"
              :active="previewOpen && previewAsset?.id === asset.id"
              :busy="busyIds.has(asset.id)"
              :can-add="canAdd"
              :can-copy="!!canCopyToProject && asset.scope === 'personal' && asset.capabilities.canCopyToProject"
              @preview="openPreview(asset)"
              @download="downloadAsset(asset)"
              @favorite="toggleFavorite(asset)"
              @add="emit('add', $event)"
              @move="openAssetMove(asset)"
              @copy="onCardCopy(asset)"
              @updateSource="openUpdateDialog(asset)"
              @toggle-select="onToggleSelect(asset)" />
          </div>
          <div class="libraryFoot">
            <span class="footCount">共 {{ total }} 个素材 · 已显示 {{ items.length }} 个</span>
            <liquidButton
              v-if="nextCursor"
              variant="glass"
              shape="pill"
              :loading="loadingMore"
              :disabled="loadingMore"
              @click="fetchAssets(true)">
              加载更多
            </liquidButton>
          </div>
        </template>
      </div>
    </div>

    <assetUploadDialog
      v-model="uploadOpen"
      :scope="scope"
      :project-id="projectId ?? null"
      :folder-id="uploadFolderId"
      :folder-label="uploadFolderLabel"
      :project-name="projectName ?? null"
      @uploaded="onUploaded" />

    <assetPreviewDialog
      v-model="previewOpen"
      :asset="previewAsset"
      :items="items"
      :folder-label="previewFolderLabel"
      :library-label="libraryLabel"
      :scope="scope"
      @select="onPreviewSelect"
      @updated="onAssetUpdated"
      @deleted="onAssetDeleted"
      @profiles-changed="onProfileAssociationChanged" />

    <creativeProfileManager
      v-model="profileManagerOpen"
      :scope="scope"
      :project-id="projectId ?? null"
      :can-manage="!isProjectScope || canUpload"
      @changed="reloadProfiles" />

    <curationWorkbench
      v-model="curationOpen"
      :scope="scope"
      :project-id="projectId ?? null"
      :project-name="projectName ?? null"
      :profiles="creativeProfiles"
      @changed="onProfileAssociationChanged" />

    <assetMoveDialog
      v-model="moveOpen"
      :mode="moveMode"
      :target-name="moveTargetName"
      :options="moveOptions"
      :current-target-id="moveCurrentTargetId"
      :busy="moveBusy || batchBusy"
      :error="moveError"
      @confirm="confirmMove" />

    <assetTagBatchDialog
      v-model="tagBatchOpen"
      :mode="tagBatchMode"
      :count="selectedCount"
      :busy="batchBusy"
      :error="tagBatchError"
      @confirm="confirmBatchTags" />

    <assetDeleteDialog
      v-model="deleteDialogOpen"
      :assets="deleteDialogTargets"
      @deleted="onDeleteDialogDeleted" />

    <!-- 复制到项目：确认目标项目、共享范围与内容 -->
    <el-dialog
      v-model="copyOpen"
      title="复制到项目"
      width="540px"
      append-to-body
      :close-on-click-modal="false"
      :close-on-press-escape="!copySubmitting"
      :show-close="!copySubmitting"
      @closed="onCopyDialogClosed">
      <div v-if="copyAssetRef" class="copyDialogBody" data-testid="asset-copy-dialog">
        <p class="copyLead">
          将素材「<strong>{{ copyAssetRef.name }}</strong>」复制到目标项目，复制完成后得到独立的项目素材副本。
        </p>

        <div class="copyField">
          <span class="copyLabel" id="asset-copy-target-label">目标项目</span>
          <el-select
            v-model="copyTargetId"
            class="copyTargetSelect"
            data-testid="asset-copy-target"
            aria-labelledby="asset-copy-target-label"
            placeholder="选择要共享到的项目"
            :loading="copyProjectsLoading"
            :disabled="copySubmitting || copyProjectsLoading"
            filterable
            @change="onCopyTargetChange">
            <el-option
              v-for="project in copyTargets"
              :key="project.id"
              :label="project.name"
              :value="project.id" />
          </el-select>
          <p v-if="copyProjectsLoading" class="copyHint" role="status">正在加载可写入的项目…</p>
          <p v-else-if="copyProjectsError" class="copyErrorText" role="alert" data-testid="asset-copy-targets-error">
            {{ copyProjectsError }}
            <button type="button" class="copyTextBtn" @click="retryCopyProjects">重试</button>
          </p>
          <p v-else-if="!copyTargets.length" class="copyHint" data-testid="asset-copy-no-targets">
            没有可写入的目标项目。你需要拥有其他项目的编辑权限（所有者 / 管理者 / 编辑者），且不能复制到素材当前所在的项目。
          </p>
          <p v-else class="copyHint">仅列出你有写入权限的项目；复制到其他项目后，该项目成员可读取这份副本。</p>
        </div>

        <div v-if="copySummary" class="copySummary" data-testid="asset-copy-summary">
          <p class="copySummaryLine" data-testid="asset-copy-summary-content">{{ copySummary.contentLine }}</p>
          <p class="copySummaryLine" data-testid="asset-copy-share-scope">{{ copySummary.shareLine }}</p>
          <p class="copySummaryLine copySummaryMuted">{{ copySummary.independenceLine }}</p>
        </div>

        <p v-if="copyError" class="copyErrorText" role="alert" data-testid="asset-copy-error">{{ copyError }}</p>
      </div>
      <template #footer>
        <div class="copyDialogFooter">
          <liquidButton variant="glass" shape="pill" :disabled="copySubmitting" data-testid="asset-copy-cancel" @click="closeCopyDialog">
            取消
          </liquidButton>
          <liquidButton
            variant="primary"
            shape="pill"
            :loading="copySubmitting"
            :disabled="!copyCanConfirm"
            data-testid="asset-copy-confirm"
            @click="confirmCopy">
            {{ copySubmitting ? "正在复制…" : "确认复制" }}
          </liquidButton>
        </div>
      </template>
    </el-dialog>

    <!-- 从原件主动更新副本：明确选择后才更新，未选中副本保持不变 -->
    <el-dialog
      v-model="updateOpen"
      title="从原件更新副本"
      width="580px"
      append-to-body
      :close-on-click-modal="false"
      :close-on-press-escape="!updateSubmitting"
      :show-close="!updateSubmitting"
      @closed="onUpdateDialogClosed">
      <div v-if="updateCopy" class="copyDialogBody" data-testid="asset-update-dialog">
        <p class="copyLead">
          用原件的最新内容替换副本「<strong>{{ updateCopy.name }}</strong>」的内容；更新后副本素材 ID 保持不变，未选中的副本与其他项目不受影响。
        </p>

        <div v-if="updateProvenance" class="copySummary" data-testid="asset-update-provenance">
          <p class="copySummaryLine">{{ updateProvenance.short }}</p>
          <p class="copySummaryLine copySummaryMuted">{{ updateProvenance.detail }}</p>
        </div>

        <div v-if="updateSourceLoading" class="copyHint" role="status">正在检查原件的最新版本…</div>
        <template v-else>
          <div class="copyVersionGrid">
            <p class="copySummaryLine" data-testid="asset-update-copy-line">{{ updateEvaluation.copyLine }}</p>
            <p class="copySummaryLine" data-testid="asset-update-source-line">{{ updateEvaluation.sourceLine }}</p>
          </div>
          <p
            class="copyStatusLine"
            :class="`is-${updateEvaluation.state}`"
            role="status"
            data-testid="asset-update-status">
            {{ updateEvaluation.statusLine }}
          </p>
          <p class="copySummaryLine copySummaryMuted">{{ updateEvaluation.detailLine }}</p>
          <div v-if="updateSourceError" class="copyNotice copyNoticeError" role="alert" data-testid="asset-update-source-error">
            <p>{{ updateSourceError }}</p>
            <button type="button" class="copyTextBtn" @click="retryUpdateSource">重新读取原件</button>
          </div>
        </template>

        <p v-if="updateError" class="copyErrorText" role="alert" data-testid="asset-update-error">{{ updateError }}</p>
      </div>
      <template #footer>
        <div class="copyDialogFooter">
          <liquidButton variant="glass" shape="pill" :disabled="updateSubmitting" data-testid="asset-update-cancel" @click="closeUpdateDialog">
            取消
          </liquidButton>
          <liquidButton
            variant="primary"
            shape="pill"
            :loading="updateSubmitting"
            :disabled="!updateCanConfirm"
            data-testid="asset-update-confirm"
            @click="confirmUpdateSource">
            {{ updateSubmitting ? "正在更新…" : "确认更新副本" }}
          </liquidButton>
        </div>
      </template>
    </el-dialog>
  </section>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, watch, ref } from "vue";
import { ElMessage, ElMessageBox } from "element-plus";
import {
  IconAlertCircle,
  IconChevronLeft,
  IconChevronDown,
  IconChevronRight,
  IconClock,
  IconCloudUpload,
  IconColumns,
  IconFileText,
  IconFolder,
  IconFolderOpen,
  IconFolderPlus,
  IconFolderSymlink,
  IconInbox,
  IconLayoutGrid,
  IconLayoutList,
  IconMusic,
  IconPencil,
  IconPhoto,
  IconPhotoOff,
  IconRefresh,
  IconSearch,
  IconSparkles,
  IconStack2,
  IconStar,
  IconStarOff,
  IconTag,
  IconTrash,
  IconVideo,
  IconX,
} from "@tabler/icons-vue";
import liquidButton from "@/components/ui/liquidButton.vue";
import assetCard from "./assetCard.vue";
import assetUploadDialog from "./assetUploadDialog.vue";
import assetPreviewDialog from "./assetPreviewDialog.vue";
import assetMoveDialog from "./assetMoveDialog.vue";
import assetTagBatchDialog from "./assetTagBatchDialog.vue";
import assetDeleteDialog from "./assetDeleteDialog.vue";
import { deleteSuccessMessage } from "./assetDelete";
import creativeProfileManager from "./creativeProfileManager.vue";
import curationWorkbench from "./curationWorkbench.vue";
import {
  assetMoveTargets,
  folderMoveTargets,
  folderParentId,
  folderPathLabel,
  type FolderOption,
} from "./assetFolders";
import {
  batchAssets,
  copyAsset,
  createFolder,
  deleteFolder,
  getAsset,
  getFolderTree,
  listAssets,
  listCreativeProfiles,
  listCopyProjects,
  listTags,
  markAssetUsed,
  updateAsset,
  updateAssetFromSource,
  updateFolder,
} from "./api";
import type {
  AssetBatchAction,
  AssetLibraryView,
  AssetMediaType,
  AssetQuery,
  AssetScope,
  AssetSort,
  AssetView,
  BatchAssetsRequest,
  BatchResult,
  CopyProjectOption,
  CreativeProfileView,
  FolderNode,
  FolderView,
  TagCount,
} from "./types";
import { assetErrorCode, describeAssetError, isAssetConflictError } from "./assetErrors";
import { mediaTypeLabel } from "./assetFormat";
import { shouldRemoveAfterUpdate } from "./assetCuration";
import {
  beginCopyOperation,
  beginUpdateOperation,
  buildCopyRequest,
  buildUpdateRequest,
  copyErrorAction,
  copyProvenance,
  copyResultMessage,
  copyShareSummary,
  copyTargetProjects,
  evaluateUpdateSource,
  newIdempotencyKey,
  retargetCopyOperation,
  retargetUpdateOperation,
  updateErrorAction,
  updateResultMessage,
  type CopyOperation,
  type UpdateOperation,
} from "./assetCopy";
import { triggerDownload } from "./playback";
import {
  LAYOUT_MODES,
  THUMB_SIZE_OPTIONS,
  isAllSelected,
  loadViewPrefs,
  removeFromSelection,
  saveViewPrefs,
  supportsThumbSize,
  thumbMinTilePx,
  toggleSelectAll,
  toggleSelection,
  type AssetLayoutMode,
  type AssetThumbSize,
} from "./assetWorkspace";
import {
  batchActionLabel,
  buildBatchRequest,
  shouldRemoveAfterBatchItem,
  summarizeBatchResult,
  type BatchOptions,
  type BatchReport,
} from "./assetBatch";
import { reconcileProfileFilter, toggleProfileFilter } from "./creativeProfiles";

const PAGE_SIZE = 24;
const MAX_FOLDER_NAME_LENGTH = 255;
const MAX_VISIBLE_TAG_CHIPS = 16;

const props = defineProps<{
  scope: AssetScope;
  /** 项目作用域必填；个人作用域忽略。 */
  projectId?: number | null;
  /** 当前用户在当前作用域是否有上传权限；未传入时由服务端最终裁决。 */
  canUpload?: boolean;
  /** 当前项目名称，仅用于导入确认区展示目标空间。 */
  projectName?: string | null;
  /** 是否在工作台提供「加入画布」入口；真正的复制与落点由外层画布处理。 */
  canAdd?: boolean;
  /** 当前是否已打开项目且用户可上传；个人素材还需自身 capabilities.canCopyToProject。 */
  canCopyToProject?: boolean;
}>();

const emit = defineEmits<{
  add: [asset: AssetView];
  copy: [asset: AssetView];
}>();

interface FlatFolder {
  node: FolderNode;
  depth: number;
  hasChildren: boolean;
  expanded: boolean;
}

const items = ref<AssetView[]>([]);
const total = ref(0);
const nextCursor = ref<string | null>(null);
const loading = ref(false);
const loadingMore = ref(false);
const loadError = ref("");

const activeView = ref<AssetLibraryView>("library");
const folderFilter = ref<string>("all");
const selectedTypes = ref<AssetMediaType[]>([]);
const selectedTags = ref<string[]>([]);
const searchInput = ref("");
const appliedSearch = ref("");
const sort = ref<AssetSort>("updated_desc");

const folderTree = ref<FolderNode[]>([]);
const foldersLoading = ref(false);
const foldersError = ref("");
const collapsedFolderIds = ref<Set<string>>(new Set());

const tagCounts = ref<TagCount[]>([]);
const creativeProfiles = ref<CreativeProfileView[]>([]);
const linkedAssetCount = ref(0);
const profileFilter = ref("");
const profileManagerOpen = ref(false);
const curationOpen = ref(false);

const busyIds = ref<Set<string>>(new Set());
const uploadOpen = ref(false);
const uploadFolderId = ref<string | null>(null);
const previewOpen = ref(false);
const previewAsset = ref<AssetView | null>(null);
const moveOpen = ref(false);
const moveMode = ref<"folder" | "asset" | "batch">("asset");
const moveTarget = ref<FolderView | AssetView | null>(null);
const moveOptions = ref<FolderOption[]>([]);
const moveCurrentTargetId = ref<string | null>(null);
const moveBusy = ref(false);
const moveError = ref("");

const layoutModes = LAYOUT_MODES;
const thumbSizeOptions = THUMB_SIZE_OPTIONS;
const initialPrefs = loadViewPrefs(props.scope, props.projectId ?? null);
const layoutMode = ref<AssetLayoutMode>(initialPrefs.mode);
const thumbSize = ref<AssetThumbSize>(initialPrefs.thumbSize);
const categoryCollapsed = ref(false);
const selectedIds = ref<Set<string>>(new Set());
const batchBusy = ref(false);
const batchReport = ref<BatchReport | null>(null);
const tagBatchOpen = ref(false);
const tagBatchMode = ref<"add" | "remove">("add");
const tagBatchError = ref("");
const deleteDialogOpen = ref(false);
const deleteDialogTargets = ref<{ id: string; name?: string; version?: number }[]>([]);
let deleteScopeEpoch = "";

const operationNotice = ref<{ kind: "copy" | "update"; text: string } | null>(null);

const copyOpen = ref(false);
const copyAssetRef = ref<AssetView | null>(null);
const copyProjects = ref<CopyProjectOption[]>([]);
const copyProjectsLoading = ref(false);
const copyProjectsError = ref("");
const copyTargetId = ref<number | null>(null);
const copyOperation = ref<CopyOperation | null>(null);
const copySubmitting = ref(false);
const copyError = ref("");

const updateOpen = ref(false);
const updateCopy = ref<AssetView | null>(null);
const updateSource = ref<AssetView | null>(null);
const updateSourceLoading = ref(false);
const updateSourceError = ref("");
const updateOperation = ref<UpdateOperation | null>(null);
const updateSubmitting = ref(false);
const updateError = ref("");

let listSeq = 0;
let listAbort: AbortController | null = null;
let foldersSeq = 0;
let tagsSeq = 0;
let profilesSeq = 0;
let copySeq = 0;
let copyAbort: AbortController | null = null;
let updateSeq = 0;
let updateAbort: AbortController | null = null;
let searchTimer: ReturnType<typeof setTimeout> | null = null;
let refreshTimer: ReturnType<typeof setTimeout> | null = null;

const isProjectScope = computed(() => props.scope === "project");
const ready = computed(() => !isProjectScope.value || (props.projectId !== null && props.projectId !== undefined));
const canUpload = computed(() => {
  if (!isProjectScope.value) return true;
  return props.canUpload !== false;
});
const selectedFolderId = computed<string | null>(() =>
  folderFilter.value !== "all" && folderFilter.value !== "root" ? folderFilter.value : null,
);
const uploadFolderLabel = computed(() => {
  const id = uploadFolderId.value;
  if (!id) return "根目录（未分类）";
  return folderPathLabel(folderTree.value, id) || "所选文件夹";
});
const moveTargetName = computed(() => {
  if (moveMode.value === "batch") return `已选 ${selectedIds.value.size} 项素材`;
  const target = moveTarget.value;
  if (!target) return "";
  return moveMode.value === "folder" ? (target as FolderView).name : (target as AssetView).name;
});

const thumbMinPx = computed(() => thumbMinTilePx(thumbSize.value));
const selectedCount = computed(() => selectedIds.value.size);
const loadedIds = computed(() => items.value.map(item => item.id));
const allLoadedSelected = computed(() => isAllSelected(selectedIds.value, loadedIds.value));

const libraryLabel = computed(() => {
  if (!isProjectScope.value) return "个人素材库";
  const project = props.projectName ? `「${props.projectName}」` : "";
  return props.projectId !== null && props.projectId !== undefined
    ? `项目素材库${project || ` #${props.projectId}`}`
    : "项目素材库";
});

function folderNameById(id: string): string {
  return folderPathLabel(folderTree.value, id) || "所选文件夹";
}

const previewFolderLabel = computed(() => {
  const asset = previewAsset.value;
  if (!asset) return "";
  return asset.folderId ? folderNameById(asset.folderId) : "根目录（未分类）";
});

const activeProfile = computed<CreativeProfileView | null>(
  () => creativeProfiles.value.find(profile => profile.id === profileFilter.value) ?? null,
);

const activeFilterChips = computed<Array<{ key: string; label: string }>>(() => {
  const chips: Array<{ key: string; label: string }> = [];
  if (appliedSearch.value) chips.push({ key: "search", label: `搜索：${appliedSearch.value}` });
  for (const type of selectedTypes.value) {
    chips.push({ key: `type:${type}`, label: `类型：${mediaTypeLabel(type)}` });
  }
  for (const tag of selectedTags.value) chips.push({ key: `tag:${tag}`, label: `标签：#${tag}` });
  if (activeProfile.value) {
    chips.push({
      key: "profile",
      label: `创作资产：${activeProfile.value.name} · ${activeProfile.value.assetCount} 个素材`,
    });
  }
  if (folderFilter.value === "root") {
    chips.push({ key: "folder", label: "文件夹：未分类" });
  } else if (folderFilter.value !== "all") {
    chips.push({ key: "folder", label: `文件夹：${folderNameById(folderFilter.value)}` });
  }
  if (activeView.value !== "library") {
    const label = viewTabs.value.find(tab => tab.value === activeView.value)?.label ?? "视图";
    chips.push({ key: "view", label: `视图：${label}` });
  }
  return chips;
});

const batchReportTitle = computed(() => {
  const report = batchReport.value;
  if (!report) return "";
  const label = batchActionLabel(report.action);
  if (report.failed.length === 0) return `${label}完成：成功 ${report.succeeded} 项`;
  return `${label}：成功 ${report.succeeded} 项，失败 ${report.failed.length} 项`;
});

const LAYOUT_ICONS: Record<AssetLayoutMode, unknown> = {
  grid: IconLayoutGrid,
  masonry: IconColumns,
  list: IconLayoutList,
};

function layoutIcon(mode: AssetLayoutMode): unknown {
  return LAYOUT_ICONS[mode] ?? IconLayoutGrid;
}

const copyTargets = computed<CopyProjectOption[]>(() =>
  copyTargetProjects(copyProjects.value, copyAssetRef.value?.projectId ?? null),
);
const selectedCopyProject = computed<CopyProjectOption | null>(
  () => copyTargets.value.find(project => project.id === copyTargetId.value) ?? null,
);
const copySummary = computed(() =>
  copyAssetRef.value ? copyShareSummary(copyAssetRef.value, selectedCopyProject.value) : null,
);
const copyCanConfirm = computed(
  () =>
    !!selectedCopyProject.value &&
    !!copyOperation.value &&
    !!buildCopyRequest(copyOperation.value) &&
    !copySubmitting.value,
);
const updateEvaluation = computed(() => evaluateUpdateSource(updateCopy.value, updateSource.value));
const updateProvenance = computed(() => (updateCopy.value ? copyProvenance(updateCopy.value) : null));
const updateCanConfirm = computed(
  () =>
    updateEvaluation.value.canConfirm &&
    !updateSourceLoading.value &&
    !updateSubmitting.value &&
    !!updateOperation.value &&
    !!buildUpdateRequest(updateOperation.value),
);

const typeFilters: Array<{ value: AssetMediaType; label: string; icon: unknown }> = [
  { value: "image", label: "图片", icon: IconPhoto },
  { value: "video", label: "视频", icon: IconVideo },
  { value: "audio", label: "音频", icon: IconMusic },
  { value: "text", label: "文本", icon: IconFileText },
];

const sortOptions: Array<{ value: AssetSort; label: string }> = [
  { value: "updated_desc", label: "最近更新" },
  { value: "created_desc", label: "最近添加" },
  { value: "name_asc", label: "名称 A → Z" },
  { value: "size_desc", label: "大小从大到小" },
];

const viewTabs = computed<Array<{ value: AssetLibraryView; label: string; icon: unknown }>>(() => {
  const tabs: Array<{ value: AssetLibraryView; label: string; icon: unknown }> = [
    { value: "library", label: "全部素材", icon: IconLayoutGrid },
  ];
  if (isProjectScope.value) tabs.push({ value: "artifacts", label: "项目产物", icon: IconSparkles });
  tabs.push({ value: "favorites", label: "收藏", icon: IconStar });
  tabs.push({ value: "recent", label: "最近使用", icon: IconClock });
  return tabs;
});

const hasActiveFilters = computed(
  () =>
    selectedTypes.value.length > 0 ||
    selectedTags.value.length > 0 ||
    profileFilter.value.length > 0 ||
    appliedSearch.value.length > 0 ||
    (!isProjectScope.value && folderFilter.value !== "all") ||
    (isProjectScope.value && folderFilter.value !== "all") ||
    activeView.value !== "library",
);

const flatFolders = computed<FlatFolder[]>(() => {
  const out: FlatFolder[] = [];
  const walk = (nodes: FolderNode[], depth: number): void => {
    for (const node of nodes) {
      const children = Array.isArray(node.children) ? node.children : [];
      const hasChildren = children.length > 0;
      const expanded = hasChildren && !collapsedFolderIds.value.has(node.id);
      out.push({ node, depth, hasChildren, expanded });
      if (expanded) walk(children, depth + 1);
    }
  };
  walk(folderTree.value, 0);
  return out;
});

const visibleTagCounts = computed<TagCount[]>(() => {
  const all = tagCounts.value;
  const selected = selectedTags.value.map(name => all.find(tag => tag.name === name) ?? { name, count: 0 });
  const rest = all.filter(tag => !selectedTags.value.includes(tag.name));
  return [...selected, ...rest].slice(0, MAX_VISIBLE_TAG_CHIPS);
});

const queryKey = computed(() =>
  JSON.stringify([
    props.scope,
    props.projectId ?? null,
    activeView.value,
    folderFilter.value,
    [...selectedTypes.value].sort(),
    [...selectedTags.value].sort(),
    profileFilter.value,
    appliedSearch.value,
    sort.value,
  ]),
);

function currentQuery(cursor: string | null): AssetQuery {
  return {
    scope: props.scope,
    projectId: props.projectId ?? null,
    folderId: folderFilter.value === "all" ? undefined : folderFilter.value,
    view: activeView.value,
    mediaTypes: selectedTypes.value.length ? [...selectedTypes.value] : undefined,
    tags: selectedTags.value.length ? [...selectedTags.value] : undefined,
    profileId: profileFilter.value || undefined,
    q: appliedSearch.value || undefined,
    // #24 “最近使用”视图固定按真实使用时间倒序（last_used_at DESC NULLS LAST, updated_at DESC），不受排序下拉影响。
    sort: activeView.value === "recent" ? "recent" : sort.value,
    cursor: cursor ?? undefined,
    size: PAGE_SIZE,
  };
}

function folderExists(nodes: FolderNode[], id: string): boolean {
  for (const node of nodes) {
    if (node.id === id) return true;
    if (folderExists(Array.isArray(node.children) ? node.children : [], id)) return true;
  }
  return false;
}

async function fetchAssets(append = false): Promise<void> {
  if (!ready.value) {
    listAbort?.abort();
    items.value = [];
    total.value = 0;
    nextCursor.value = null;
    loadError.value = "";
    loading.value = false;
    loadingMore.value = false;
    return;
  }
  const seq = ++listSeq;
  listAbort?.abort();
  const controller = new AbortController();
  listAbort = controller;
  if (append) loadingMore.value = true;
  else loading.value = true;
  loadError.value = "";
  try {
    const result = await listAssets(currentQuery(append ? nextCursor.value : null), controller.signal);
    if (seq !== listSeq || controller.signal.aborted) return;
    if (append) {
      const existing = new Set(items.value.map(item => item.id));
      items.value = [...items.value, ...result.items.filter(item => !existing.has(item.id))];
    } else {
      items.value = result.items;
      if (selectedIds.value.size > 0) {
        const loaded = new Set(result.items.map(item => item.id));
        const kept = [...selectedIds.value].filter(id => loaded.has(id));
        if (kept.length !== selectedIds.value.size) selectedIds.value = new Set(kept);
      }
    }
    total.value = result.total;
    nextCursor.value = result.nextCursor ?? null;
  } catch (error) {
    if (seq !== listSeq || controller.signal.aborted) return;
    loadError.value = describeAssetError(error, "加载素材失败，请重试");
    if (!append) {
      items.value = [];
      total.value = 0;
      nextCursor.value = null;
    }
  } finally {
    if (seq === listSeq) {
      loading.value = false;
      loadingMore.value = false;
    }
  }
}

async function reloadTags(): Promise<void> {
  if (!ready.value) {
    tagCounts.value = [];
    return;
  }
  const seq = ++tagsSeq;
  try {
    const result = await listTags(props.scope, props.projectId ?? null);
    if (seq !== tagsSeq) return;
    tagCounts.value = result.items;
    const known = new Set(result.items.map(tag => tag.name));
    const pruned = selectedTags.value.filter(tag => known.has(tag));
    if (pruned.length !== selectedTags.value.length) selectedTags.value = pruned;
  } catch {
    // 标签筛选是辅助能力：加载失败不清空已选标签，也不阻塞素材列表。
  }
}

async function reloadProfiles(): Promise<void> {
  if (!ready.value) {
    profilesSeq += 1;
    creativeProfiles.value = [];
    linkedAssetCount.value = 0;
    profileFilter.value = "";
    return;
  }
  const seq = ++profilesSeq;
  try {
    const result = await listCreativeProfiles(props.scope, props.projectId ?? null);
    if (seq !== profilesSeq) return;
    creativeProfiles.value = Array.isArray(result.items) ? result.items : [];
    linkedAssetCount.value = result.linkedAssetCount ?? 0;
    const kept = reconcileProfileFilter(creativeProfiles.value, profileFilter.value);
    if (kept !== profileFilter.value) profileFilter.value = kept;
  } catch {
    // 档案筛选是辅助能力：读取失败时不破坏现有列表与筛选。
  }
}

function toggleProfileGroup(id: string): void {
  profileFilter.value = toggleProfileFilter(profileFilter.value, id);
}

async function reloadFolders(): Promise<void> {
  if (!ready.value) {
    folderTree.value = [];
    foldersError.value = "";
    foldersLoading.value = false;
    return;
  }
  const seq = ++foldersSeq;
  foldersLoading.value = true;
  foldersError.value = "";
  try {
    const tree = await getFolderTree(props.scope, props.projectId ?? null);
    if (seq !== foldersSeq) return;
    const nextTree = Array.isArray(tree.items) ? tree.items : [];
    folderTree.value = nextTree;
    if (selectedFolderId.value && !folderExists(nextTree, selectedFolderId.value)) {
      folderFilter.value = "all";
    }
  } catch (error) {
    if (seq !== foldersSeq) return;
    foldersError.value = describeAssetError(error, "加载文件夹失败");
  } finally {
    if (seq === foldersSeq) foldersLoading.value = false;
  }
}

function toggleFolder(id: string): void {
  const next = new Set(collapsedFolderIds.value);
  if (next.has(id)) next.delete(id);
  else next.add(id);
  collapsedFolderIds.value = next;
}

function selectFolder(filter: string): void {
  folderFilter.value = filter;
}

function toggleType(type: AssetMediaType): void {
  selectedTypes.value = selectedTypes.value.includes(type)
    ? selectedTypes.value.filter(item => item !== type)
    : [...selectedTypes.value, type];
}

function toggleTag(tag: string): void {
  selectedTags.value = selectedTags.value.includes(tag)
    ? selectedTags.value.filter(item => item !== tag)
    : [...selectedTags.value, tag];
}

function clearSearch(): void {
  if (searchTimer) {
    clearTimeout(searchTimer);
    searchTimer = null;
  }
  searchInput.value = "";
  appliedSearch.value = "";
}

function clearFilters(): void {
  clearSearch();
  selectedTypes.value = [];
  selectedTags.value = [];
  profileFilter.value = "";
  folderFilter.value = "all";
  activeView.value = "library";
  sort.value = "updated_desc";
}

function persistViewPrefs(): void {
  saveViewPrefs(props.scope, props.projectId ?? null, { mode: layoutMode.value, thumbSize: thumbSize.value });
}

function setLayoutMode(mode: AssetLayoutMode): void {
  if (layoutMode.value === mode) return;
  layoutMode.value = mode;
  persistViewPrefs();
}

function setThumbSize(size: AssetThumbSize): void {
  if (thumbSize.value === size) return;
  thumbSize.value = size;
  persistViewPrefs();
}

function removeActiveFilter(key: string): void {
  if (key === "search") {
    clearSearch();
    return;
  }
  if (key === "folder") {
    folderFilter.value = "all";
    return;
  }
  if (key === "profile") {
    profileFilter.value = "";
    return;
  }
  if (key === "view") {
    activeView.value = "library";
    return;
  }
  if (key.startsWith("type:")) {
    const type = key.slice(5);
    selectedTypes.value = selectedTypes.value.filter(item => item !== type);
    return;
  }
  if (key.startsWith("tag:")) {
    const tag = key.slice(4);
    selectedTags.value = selectedTags.value.filter(item => item !== tag);
  }
}

function onPreviewSelect(id: string): void {
  const found = items.value.find(item => item.id === id);
  if (found) previewAsset.value = found;
}

function openUpload(): void {
  if (!ready.value || !canUpload.value) return;
  uploadFolderId.value = selectedFolderId.value;
  uploadOpen.value = true;
}

function openPreview(asset: AssetView): void {
  previewAsset.value = asset;
  previewOpen.value = true;
  // #24 打开预览是真实使用事件；记录失败不阻断预览，也不打扰用户。
  void markAssetUsed(asset.id).catch(() => undefined);
}

function downloadAsset(asset: AssetView): void {
  triggerDownload(asset);
}

function removeFromItems(id: string): void {
  const index = items.value.findIndex(item => item.id === id);
  if (index < 0) return;
  items.value = items.value.filter(item => item.id !== id);
  total.value = Math.max(0, total.value - 1);
}

function applyAssetUpdate(updated: AssetView): void {
  // 取消收藏离开收藏视图；取消精选离开常规素材库；候选稿仍留在全部产物/最近视图。
  if (shouldRemoveAfterUpdate(activeView.value, updated)) {
    removeFromItems(updated.id);
    if (previewAsset.value?.id === updated.id) previewAsset.value = updated;
    void reloadTags();
    return;
  }
  const index = items.value.findIndex(item => item.id === updated.id);
  if (index >= 0) {
    const next = [...items.value];
    next[index] = updated;
    items.value = next;
  }
  if (previewAsset.value?.id === updated.id) previewAsset.value = updated;
  void reloadTags();
}

async function toggleFavorite(asset: AssetView): Promise<void> {
  if (!asset.capabilities.canEdit || busyIds.value.has(asset.id)) return;
  busyIds.value = new Set(busyIds.value).add(asset.id);
  try {
    const updated = await updateAsset(asset.id, { expectedVersion: asset.version, favorite: !asset.favorite });
    applyAssetUpdate(updated);
    ElMessage.success(updated.favorite ? "已加入收藏" : "已取消收藏");
  } catch (error) {
    if (isAssetConflictError(error)) {
      ElMessage.warning("素材已被其他操作更新，已为你刷新列表");
      void fetchAssets(false);
    } else {
      ElMessage.error(describeAssetError(error, "更新收藏失败，请重试"));
    }
  } finally {
    const next = new Set(busyIds.value);
    next.delete(asset.id);
    busyIds.value = next;
  }
}

function onAssetUpdated(updated: AssetView): void {
  applyAssetUpdate(updated);
}

function onAssetDeleted(asset: AssetView): void {
  selectedIds.value = removeFromSelection(selectedIds.value, asset.id);
  removeFromItems(asset.id);
  void reloadFolders();
  void reloadTags();
  void reloadProfiles();
}

function onProfileAssociationChanged(): void {
  void reloadProfiles();
  // 分组结果与档案计数随关联实时变化：关联后加入当前组、解绑后从当前组移除。
  void fetchAssets(false);
}

function onUploaded(): void {
  if (activeView.value !== "library") activeView.value = "library";
  if (refreshTimer) clearTimeout(refreshTimer);
  refreshTimer = setTimeout(() => {
    refreshTimer = null;
    void fetchAssets(false);
    void reloadFolders();
    void reloadTags();
    void reloadProfiles();
  }, 120);
}

// ------------------------------------------------------------------ 复制到项目 / 从原件主动更新

function isRequestCanceled(error: unknown): boolean {
  const maybe = error as { code?: unknown; name?: unknown } | null;
  return (
    !!maybe &&
    (maybe.code === "ERR_CANCELED" || maybe.name === "CanceledError" || maybe.name === "AbortError")
  );
}

async function fetchCopyProjects(seq: number): Promise<void> {
  copyProjectsLoading.value = true;
  copyProjectsError.value = "";
  copyAbort?.abort();
  const controller = new AbortController();
  copyAbort = controller;
  try {
    const list = await listCopyProjects(controller.signal);
    if (seq !== copySeq) return;
    copyProjects.value = list;
    if (copyTargetId.value !== null && !copyTargets.value.some(project => project.id === copyTargetId.value)) {
      copyTargetId.value = null;
      const asset = copyAssetRef.value;
      copyOperation.value = asset ? beginCopyOperation({ sourceAssetId: asset.id, targetProjectId: null }) : null;
    }
  } catch (error) {
    if (seq !== copySeq || isRequestCanceled(error)) return;
    copyProjects.value = [];
    copyProjectsError.value = describeAssetError(error, "可写入的项目加载失败，请重试");
  } finally {
    if (seq === copySeq) copyProjectsLoading.value = false;
  }
}

/** 工作台提供当前项目复制流程时，个人素材复制交由外层确认并写入当前项目；其余场景走「复制到项目」对话。 */
function onCardCopy(asset: AssetView): void {
  if (asset.scope === "personal" && props.canCopyToProject) {
    emit("copy", asset);
    return;
  }
  openCopyDialog(asset);
}

function openCopyDialog(asset: AssetView): void {
  if (!asset.capabilities.canCopyToProject && asset.scope !== "project") return;
  copySeq += 1;
  const seq = copySeq;
  copyAbort?.abort();
  copyAbort = null;
  copyAssetRef.value = asset;
  copyProjects.value = [];
  copyProjectsLoading.value = true;
  copyProjectsError.value = "";
  copyTargetId.value = null;
  copyOperation.value = beginCopyOperation({ sourceAssetId: asset.id, targetProjectId: null });
  copySubmitting.value = false;
  copyError.value = "";
  copyOpen.value = true;
  void fetchCopyProjects(seq);
}

function retryCopyProjects(): void {
  if (copyProjectsLoading.value) return;
  copySeq += 1;
  void fetchCopyProjects(copySeq);
}

function onCopyTargetChange(value: unknown): void {
  const asset = copyAssetRef.value;
  if (!asset || copySubmitting.value) return;
  const targetId = typeof value === "number" && Number.isSafeInteger(value) && value > 0 ? value : null;
  const previous = copyOperation.value;
  copyOperation.value =
    previous && previous.sourceAssetId === asset.id
      ? retargetCopyOperation(previous, targetId)
      : beginCopyOperation({ sourceAssetId: asset.id, targetProjectId: targetId });
  copyError.value = "";
}

function closeCopyDialog(): void {
  if (copySubmitting.value) return;
  copyOpen.value = false;
}

function clearCopyState(): void {
  copySeq += 1;
  copyAbort?.abort();
  copyAbort = null;
  copyAssetRef.value = null;
  copyProjects.value = [];
  copyProjectsLoading.value = false;
  copyProjectsError.value = "";
  copyTargetId.value = null;
  copyOperation.value = null;
  copySubmitting.value = false;
  copyError.value = "";
}

function onCopyDialogClosed(): void {
  if (copyOpen.value) return;
  clearCopyState();
}

async function confirmCopy(): Promise<void> {
  const asset = copyAssetRef.value;
  const op = copyOperation.value;
  const target = selectedCopyProject.value;
  const payload = buildCopyRequest(op);
  if (!asset || !op || !target || !payload || copySubmitting.value) return;
  copySubmitting.value = true;
  copyError.value = "";
  const seq = copySeq;
  try {
    const created = await copyAsset(asset.id, payload);
    if (seq !== copySeq) return;
    operationNotice.value = { kind: "copy", text: copyResultMessage(created, target) };
    ElMessage.success("已复制到项目");
    copyOpen.value = false;
    void fetchAssets(false);
    void reloadTags();
  } catch (error) {
    if (seq !== copySeq || isRequestCanceled(error)) return;
    copyError.value = describeAssetError(error, "复制失败，未创建任何项目副本，请重试");
    if (copyErrorAction(assetErrorCode(error)) === "renew") {
      // 幂等键失效/冲突时，视为一次新的复制操作。
      copyOperation.value = beginCopyOperation({ sourceAssetId: asset.id, targetProjectId: target.id });
    }
  } finally {
    if (seq === copySeq) copySubmitting.value = false;
  }
}

async function loadUpdateSource(seq: number): Promise<void> {
  const copy = updateCopy.value;
  const sourceAssetId = copy?.sourceAssetId;
  if (!copy || !sourceAssetId) return;
  updateAbort?.abort();
  const controller = new AbortController();
  updateAbort = controller;
  updateSourceLoading.value = true;
  updateSourceError.value = "";
  try {
    const source = await getAsset(sourceAssetId, controller.signal);
    if (seq !== updateSeq || updateCopy.value?.id !== copy.id) return;
    updateSource.value = source;
    const current = updateOperation.value;
    updateOperation.value =
      current && current.assetId === copy.id
        ? retargetUpdateOperation(current, source.version)
        : beginUpdateOperation(copy, source.version);
  } catch (error) {
    if (seq !== updateSeq) return;
    if (isRequestCanceled(error)) return;
    if (updateCopy.value?.id !== copy.id) return;
    updateSource.value = null;
    updateSourceError.value = describeAssetError(error, "原件暂不可用或你无权读取原件，当前副本保持不变");
  } finally {
    if (seq === updateSeq) updateSourceLoading.value = false;
  }
}

function openUpdateDialog(asset: AssetView): void {
  if (!asset.capabilities.canUpdateFromSource || !asset.sourceAssetId) return;
  updateSeq += 1;
  const seq = updateSeq;
  updateAbort?.abort();
  updateAbort = null;
  updateCopy.value = asset;
  updateSource.value = null;
  updateSourceLoading.value = true;
  updateSourceError.value = "";
  updateOperation.value = beginUpdateOperation(asset, null);
  updateSubmitting.value = false;
  updateError.value = "";
  updateOpen.value = true;
  void loadUpdateSource(seq);
}

function retryUpdateSource(): void {
  if (updateSourceLoading.value || updateSubmitting.value) return;
  updateSeq += 1;
  const seq = updateSeq;
  updateSource.value = null;
  updateSourceError.value = "";
  updateError.value = "";
  updateSourceLoading.value = true;
  void loadUpdateSource(seq);
}

function closeUpdateDialog(): void {
  if (updateSubmitting.value) return;
  updateOpen.value = false;
}

function clearUpdateState(): void {
  updateSeq += 1;
  updateAbort?.abort();
  updateAbort = null;
  updateCopy.value = null;
  updateSource.value = null;
  updateSourceLoading.value = false;
  updateSourceError.value = "";
  updateOperation.value = null;
  updateSubmitting.value = false;
  updateError.value = "";
}

function onUpdateDialogClosed(): void {
  if (updateOpen.value) return;
  clearUpdateState();
}

async function confirmUpdateSource(): Promise<void> {
  const copy = updateCopy.value;
  const op = updateOperation.value;
  const evaluation = updateEvaluation.value;
  const payload = buildUpdateRequest(op);
  if (!copy || !op || !payload || !evaluation.canConfirm || updateSubmitting.value || updateSourceLoading.value) {
    return;
  }
  updateSubmitting.value = true;
  updateError.value = "";
  const seq = updateSeq;
  try {
    const updated = await updateAssetFromSource(copy.id, payload);
    if (seq !== updateSeq || updateCopy.value?.id !== copy.id) return;
    applyAssetUpdate(updated);
    operationNotice.value = { kind: "update", text: updateResultMessage(updated) };
    ElMessage.success("已从原件更新副本");
    updateOpen.value = false;
  } catch (error) {
    if (seq !== updateSeq || isRequestCanceled(error)) return;
    updateError.value = describeAssetError(error, "更新失败，当前副本保持不变，请重试");
    const action = updateErrorAction(assetErrorCode(error));
    if (action === "reload-copy") {
      void fetchAssets(false);
      try {
        const fresh = await getAsset(copy.id);
        if (seq !== updateSeq) return;
        applyAssetUpdate(fresh);
        updateCopy.value = fresh;
        updateOperation.value = beginUpdateOperation(fresh, updateSource.value?.version ?? null);
      } catch {
        if (seq !== updateSeq) return;
        ElMessage.warning(updateError.value);
        updateOpen.value = false;
      }
    } else if (action === "reload-source") {
      updateSource.value = null;
      void loadUpdateSource(seq);
    }
  } finally {
    if (seq === updateSeq) updateSubmitting.value = false;
  }
}

function validateFolderName(raw: string): string | true {
  const name = raw.trim();
  if (!name) return "文件夹名称不能为空";
  if (name.length > MAX_FOLDER_NAME_LENGTH) return `文件夹名称不能超过 ${MAX_FOLDER_NAME_LENGTH} 个字符`;
  if (/[\\/:*?"<>|\u0000-\u001f]/.test(name)) return "文件夹名称不能包含 \\ / : * ? \" < > | 等字符";
  return true;
}

async function promptCreateFolder(parentId: string | null): Promise<void> {
  let name = "";
  try {
    const result = await ElMessageBox.prompt(
      parentId ? "输入子文件夹名称" : "输入新文件夹名称",
      parentId ? "新建子文件夹" : "新建文件夹",
      {
        confirmButtonText: "创建",
        cancelButtonText: "取消",
        inputPlaceholder: "文件夹名称",
        inputValidator: validateFolderName,
      },
    );
    name = String(result.value ?? "").trim();
  } catch {
    return;
  }
  try {
    const created = await createFolder({
      scope: props.scope,
      projectId: props.projectId ?? undefined,
      parentId,
      name,
    });
    if (parentId) {
      const next = new Set(collapsedFolderIds.value);
      next.delete(parentId);
      collapsedFolderIds.value = next;
    }
    ElMessage.success("文件夹已创建");
    await reloadFolders();
    folderFilter.value = created.id;
  } catch (error) {
    ElMessage.error(describeAssetError(error, "创建文件夹失败，请重试"));
  }
}

async function promptRenameFolder(node: FolderView): Promise<void> {
  let name = "";
  try {
    const result = await ElMessageBox.prompt("输入新的文件夹名称", "重命名文件夹", {
      confirmButtonText: "保存",
      cancelButtonText: "取消",
      inputValue: node.name,
      inputValidator: validateFolderName,
    });
    name = String(result.value ?? "").trim();
  } catch {
    return;
  }
  if (name === node.name) return;
  try {
    await updateFolder(node.id, { name });
    ElMessage.success("文件夹已重命名");
    await reloadFolders();
  } catch (error) {
    ElMessage.error(describeAssetError(error, "重命名文件夹失败，请重试"));
  }
}

async function promptDeleteFolder(node: FolderView): Promise<void> {
  try {
    await ElMessageBox.confirm(
      `确定删除文件夹「${node.name}」？仅空文件夹可以删除，非空时请先移除其中的素材与子文件夹。`,
      "删除文件夹",
      { type: "warning", confirmButtonText: "删除", cancelButtonText: "取消" },
    );
  } catch {
    return;
  }
  try {
    await deleteFolder(node.id);
    ElMessage.success("文件夹已删除");
    if (folderFilter.value === node.id) folderFilter.value = "all";
    await reloadFolders();
    await reloadTags();
  } catch (error) {
    ElMessage.error(describeAssetError(error, "删除文件夹失败，请重试"));
  }
}

function promptMoveFolder(node: FolderView): void {
  moveMode.value = "folder";
  moveTarget.value = node;
  moveCurrentTargetId.value = folderParentId(folderTree.value, node.id);
  moveOptions.value = folderMoveTargets(folderTree.value, node.id);
  moveError.value = "";
  moveOpen.value = true;
}

function openAssetMove(asset: AssetView): void {
  if (!asset.capabilities.canEdit) return;
  moveMode.value = "asset";
  moveTarget.value = asset;
  moveCurrentTargetId.value = asset.folderId ?? null;
  moveOptions.value = assetMoveTargets(folderTree.value);
  moveError.value = "";
  moveOpen.value = true;
}

async function confirmMove(targetId: string | null): Promise<void> {
  if (moveMode.value === "batch") {
    await confirmBatchMove(targetId);
    return;
  }
  const target = moveTarget.value;
  if (!target || moveBusy.value) return;
  const scopeEpoch = `${props.scope}:${props.projectId ?? ""}`;
  const stillCurrent = () => scopeEpoch === `${props.scope}:${props.projectId ?? ""}`;
  moveBusy.value = true;
  moveError.value = "";
  try {
    if (moveMode.value === "folder") {
      const node = target as FolderView;
      await updateFolder(node.id, { parentId: targetId });
      if (!stillCurrent()) return;
      ElMessage.success("文件夹已移动");
      moveOpen.value = false;
      await reloadFolders();
      return;
    }
    const asset = target as AssetView;
    const previousFolder = asset.folderId ?? null;
    const updated = await updateAsset(asset.id, {
      expectedVersion: asset.version,
      folderId: targetId,
    });
    if (!stillCurrent()) return;
    ElMessage.success("素材已移动");
    moveOpen.value = false;
    // 正按原文件夹（或根级）筛选时，移动后的素材不再属于当前列表。
    const inFilteredFolder =
      folderFilter.value !== "all" &&
      (folderFilter.value === "root" ? previousFolder === null : folderFilter.value === previousFolder);
    if (inFilteredFolder && targetId !== previousFolder) {
      removeFromItems(asset.id);
      if (previewAsset.value?.id === asset.id) {
        previewOpen.value = false;
        previewAsset.value = null;
      }
    } else {
      applyAssetUpdate(updated);
    }
    void reloadFolders();
  } catch (error) {
    if (!stillCurrent()) return;
    moveError.value = describeAssetError(
      error,
      moveMode.value === "folder" ? "移动文件夹失败，请重试" : "移动素材失败，请重试",
    );
    if (isAssetConflictError(error)) void reloadFolders();
  } finally {
    moveBusy.value = false;
  }
}

// ------------------------------------------------------------------ 批量操作（#24）

function namesFor(ids: ReadonlyArray<string>): Record<string, string> {
  const names: Record<string, string> = {};
  for (const item of items.value) names[item.id] = item.name;
  for (const id of ids) {
    if (!(id in names)) names[id] = id;
  }
  return names;
}

function onToggleSelect(asset: AssetView): void {
  if (batchBusy.value) return;
  selectedIds.value = toggleSelection(selectedIds.value, asset.id);
}

function toggleSelectAllLoaded(): void {
  if (batchBusy.value) return;
  selectedIds.value = toggleSelectAll(selectedIds.value, loadedIds.value);
}

function clearSelection(): void {
  if (batchBusy.value) return;
  selectedIds.value = new Set();
}

function currentScopeKey(): string {
  return `${props.scope}:${props.projectId ?? ""}`;
}

async function applyBatchOutcome(
  action: AssetBatchAction,
  result: BatchResult,
  names: Record<string, string>,
): Promise<void> {
  const report = summarizeBatchResult(action, result, names);
  const failedIds = new Set(report.failed.map(failure => failure.id));
  const removedIds = new Set<string>();
  for (const entry of result.results ?? []) {
    if (!entry?.ok) continue;
    if (action === "delete") {
      removedIds.add(entry.id);
      continue;
    }
    const updated = entry.asset ?? null;
    if (!updated) {
      if (action === "unfavorite" && activeView.value === "favorites") removedIds.add(entry.id);
      continue;
    }
    const remove = shouldRemoveAfterBatchItem(updated, action, true, {
      activeView: activeView.value,
      folderFilter: folderFilter.value,
    });
    if (remove) {
      removedIds.add(entry.id);
      continue;
    }
    if (previewAsset.value?.id === updated.id) previewAsset.value = updated;
    const index = items.value.findIndex(item => item.id === updated.id);
    if (index >= 0) {
      const next = [...items.value];
      next[index] = updated;
      items.value = next;
    }
  }
  for (const id of removedIds) removeFromItems(id);
  // 只保留失败且仍在当前列表中的素材为选中项，便于用户直接重试。
  const remaining = new Set(items.value.map(item => item.id));
  selectedIds.value = new Set([...selectedIds.value].filter(id => failedIds.has(id) && remaining.has(id)));
  batchReport.value = report;
  const label = batchActionLabel(action);
  if (report.succeeded > 0) {
    ElMessage.success(
      report.failed.length > 0
        ? `${label}：成功 ${report.succeeded} 项，失败 ${report.failed.length} 项`
        : `${label}完成：成功 ${report.succeeded} 项`,
    );
  } else if (report.failed.length > 0) {
    ElMessage.warning(`${label}未完成，请检查下方失败原因`);
  }
  void reloadFolders();
  if (action === "addTags" || action === "removeTags" || action === "delete") void reloadTags();
  if (report.failed.length > 0) void fetchAssets(false);
}

async function executeBatch(action: AssetBatchAction, options?: BatchOptions): Promise<void> {
  if (batchBusy.value) return;
  const ids = [...selectedIds.value];
  const names = namesFor(ids);
  let request: BatchAssetsRequest;
  try {
    request = buildBatchRequest(action, ids, { scope: props.scope, projectId: props.projectId ?? null }, options);
  } catch (error) {
    ElMessage.warning(error instanceof Error ? error.message : "批量操作参数无效");
    return;
  }
  const scopeEpoch = currentScopeKey();
  batchBusy.value = true;
  try {
    const result = await batchAssets(request);
    if (scopeEpoch !== currentScopeKey()) return;
    await applyBatchOutcome(action, result, names);
  } catch (error) {
    if (scopeEpoch !== currentScopeKey()) return;
    ElMessage.error(describeAssetError(error, `批量${batchActionLabel(action)}失败，请重试`));
  } finally {
    batchBusy.value = false;
  }
}

function runBatchFavorite(favorite: boolean): void {
  void executeBatch(favorite ? "favorite" : "unfavorite");
}

function openBatchMove(): void {
  if (batchBusy.value || selectedIds.value.size === 0) return;
  moveMode.value = "batch";
  moveTarget.value = null;
  moveCurrentTargetId.value = null;
  moveOptions.value = assetMoveTargets(folderTree.value);
  moveError.value = "";
  moveOpen.value = true;
}

async function confirmBatchMove(targetId: string | null): Promise<void> {
  if (batchBusy.value || moveBusy.value) return;
  const ids = [...selectedIds.value];
  const names = namesFor(ids);
  let request: BatchAssetsRequest;
  try {
    request = buildBatchRequest("move", ids, { scope: props.scope, projectId: props.projectId ?? null }, { folderId: targetId });
  } catch (error) {
    moveError.value = error instanceof Error ? error.message : "请选择目标文件夹";
    return;
  }
  const scopeEpoch = currentScopeKey();
  moveBusy.value = true;
  batchBusy.value = true;
  moveError.value = "";
  try {
    const result = await batchAssets(request);
    if (scopeEpoch !== currentScopeKey()) return;
    moveOpen.value = false;
    await applyBatchOutcome("move", result, names);
  } catch (error) {
    if (scopeEpoch !== currentScopeKey()) return;
    moveError.value = describeAssetError(error, "批量移动失败，请重试");
  } finally {
    moveBusy.value = false;
    batchBusy.value = false;
  }
}

function openBatchTags(mode: "add" | "remove"): void {
  if (batchBusy.value || selectedIds.value.size === 0) return;
  tagBatchMode.value = mode;
  tagBatchError.value = "";
  tagBatchOpen.value = true;
}

async function confirmBatchTags(raw: string): Promise<void> {
  if (batchBusy.value) return;
  const action: AssetBatchAction = tagBatchMode.value === "add" ? "addTags" : "removeTags";
  const ids = [...selectedIds.value];
  const names = namesFor(ids);
  let request: BatchAssetsRequest;
  try {
    request = buildBatchRequest(action, ids, { scope: props.scope, projectId: props.projectId ?? null }, { tags: raw });
  } catch (error) {
    tagBatchError.value = error instanceof Error ? error.message : "标签格式不正确";
    return;
  }
  const scopeEpoch = currentScopeKey();
  tagBatchError.value = "";
  batchBusy.value = true;
  try {
    const result = await batchAssets(request);
    if (scopeEpoch !== currentScopeKey()) return;
    tagBatchOpen.value = false;
    await applyBatchOutcome(action, result, names);
  } catch (error) {
    if (scopeEpoch !== currentScopeKey()) return;
    tagBatchError.value = describeAssetError(error, "批量更新标签失败，请重试");
  } finally {
    batchBusy.value = false;
  }
}

/**
 * 批量删除同样先展示影响说明（#39）：逐个素材调用 preflight，不泄露他人的私有引用详情；
 * 真正删除由弹窗携带各自的一次性确认令牌完成，失败项保留并刷新影响。
 */
function runBatchDelete(): void {
  if (batchBusy.value || selectedIds.value.size === 0) return;
  const targets = [...selectedIds.value].map(id => {
    const item = items.value.find(entry => entry.id === id);
    return { id, name: item?.name, version: item?.version };
  });
  deleteScopeEpoch = currentScopeKey();
  deleteDialogTargets.value = targets;
  deleteDialogOpen.value = true;
}

function onDeleteDialogDeleted(ids: string[]): void {
  if (ids.length === 0) return;
  if (deleteScopeEpoch !== currentScopeKey()) {
    void reloadFolders();
    void reloadTags();
    return;
  }
  for (const id of ids) {
    selectedIds.value = removeFromSelection(selectedIds.value, id);
    removeFromItems(id);
  }
  if (previewAsset.value && ids.includes(previewAsset.value.id)) {
    previewOpen.value = false;
    previewAsset.value = null;
  }
  ElMessage.success(deleteSuccessMessage(ids.length));
  void reloadFolders();
  void reloadTags();
  void reloadProfiles();
}

function closeTransient(): void {
  previewOpen.value = false;
  if (!moveBusy.value) moveOpen.value = false;
  if (!batchBusy.value) tagBatchOpen.value = false;
  if (!batchBusy.value) deleteDialogOpen.value = false;
}

// ------------------------------------------------------------------ 响应式数据加载

/**
 * 作用域切换时同步清空全部属于旧空间的状态（列表、分页游标、筛选、文件夹、标签、选中、预览、
 * 待上传会话与在途请求），并递增各请求序号，使切换前发出的慢响应即使返回也会被丢弃。
 */
function resetScopeState(): void {
  listSeq += 1;
  foldersSeq += 1;
  tagsSeq += 1;
  profilesSeq += 1;
  listAbort?.abort();
  listAbort = null;
  if (refreshTimer) {
    clearTimeout(refreshTimer);
    refreshTimer = null;
  }
  if (searchTimer) {
    clearTimeout(searchTimer);
    searchTimer = null;
  }
  previewOpen.value = false;
  previewAsset.value = null;
  uploadOpen.value = false;
  uploadFolderId.value = null;
  moveOpen.value = false;
  moveTarget.value = null;
  moveOptions.value = [];
  moveCurrentTargetId.value = null;
  moveBusy.value = false;
  moveError.value = "";
  selectedIds.value = new Set();
  batchBusy.value = false;
  batchReport.value = null;
  tagBatchOpen.value = false;
  tagBatchError.value = "";
  deleteDialogOpen.value = false;
  deleteDialogTargets.value = [];
  deleteScopeEpoch = "";
  profileManagerOpen.value = false;
  curationOpen.value = false;
  categoryCollapsed.value = false;
  const prefs = loadViewPrefs(props.scope, props.projectId ?? null);
  layoutMode.value = prefs.mode;
  thumbSize.value = prefs.thumbSize;
  copyOpen.value = false;
  updateOpen.value = false;
  clearCopyState();
  clearUpdateState();
  operationNotice.value = null;
  searchInput.value = "";
  appliedSearch.value = "";
  selectedTypes.value = [];
  selectedTags.value = [];
  creativeProfiles.value = [];
  linkedAssetCount.value = 0;
  profileFilter.value = "";
  activeView.value = "library";
  folderFilter.value = "all";
  sort.value = "updated_desc";
  collapsedFolderIds.value = new Set();
  items.value = [];
  total.value = 0;
  nextCursor.value = null;
  loadError.value = "";
  loading.value = false;
  loadingMore.value = false;
  busyIds.value = new Set();
  folderTree.value = [];
  foldersLoading.value = false;
  foldersError.value = "";
  tagCounts.value = [];
  // queryKey 包含作用域与项目 ID：其 watcher 会紧接着以新作用域发起首屏查询。
  void reloadFolders();
  void reloadTags();
  void reloadProfiles();
}

watch(
  () => [props.scope, props.projectId ?? null] as const,
  () => {
    resetScopeState();
  },
);

watch(
  queryKey,
  () => {
    if (selectedIds.value.size > 0) selectedIds.value = new Set();
    void fetchAssets(false);
  },
  { immediate: true },
);

watch(searchInput, value => {
  if (searchTimer) clearTimeout(searchTimer);
  searchTimer = setTimeout(() => {
    searchTimer = null;
    appliedSearch.value = value.trim();
  }, 280);
});

watch(previewOpen, open => {
  if (!open) previewAsset.value = null;
});

onBeforeUnmount(() => {
  if (searchTimer) clearTimeout(searchTimer);
  if (refreshTimer) clearTimeout(refreshTimer);
  profilesSeq += 1;
  listAbort?.abort();
  copySeq += 1;
  updateSeq += 1;
  copyAbort?.abort();
  copyAbort = null;
  updateAbort?.abort();
  updateAbort = null;
});

void reloadFolders();
void reloadTags();
void reloadProfiles();

defineExpose({
  /** 供外层在工作台素材库重新显示或保存产物后强制刷新当前作用域。 */
  refresh(): void {
    if (activeView.value !== "library") activeView.value = "library";
    void fetchAssets(false);
    void reloadFolders();
    void reloadTags();
    void reloadProfiles();
  },
  /** 浮窗收起时只关闭临时弹层（预览/移动/标签），保留筛选、布局与多选，供再次打开时恢复。 */
  closeTransient,
});
</script>

<style scoped lang="scss">
.assetLibrary {
  width: 100%;
  display: flex;
  flex-direction: column;
  gap: 18px;
  color: var(--tf-text);
}

/* ==================== 页头 ==================== */

.libraryHero {
  display: flex;
  align-items: flex-end;
  justify-content: space-between;
  gap: 24px;
  padding: 4px 2px 2px;
}

.heroText {
  min-width: 0;
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.heroEyebrow {
  display: inline-flex;
  align-items: center;
  gap: 7px;
  font-size: 11.5px;
  font-weight: 600;
  letter-spacing: 0.08em;
  text-transform: uppercase;
  color: var(--tf-text-3);
}

.eyebrowDot {
  width: 6px;
  height: 6px;
  border-radius: 999px;
  background: var(--tf-accent);
  box-shadow: 0 0 0 3px color-mix(in srgb, var(--tf-accent) 18%, transparent);
}

.heroTitle {
  margin: 0;
  font-size: clamp(22px, 1.4vw + 12px, 30px);
  font-weight: 680;
  letter-spacing: -0.02em;
  line-height: 1.2;
  color: var(--tf-text);
}

.heroSubtitle {
  margin: 0;
  font-size: 13px;
  line-height: 1.55;
  color: var(--tf-text-2);
}

/* ==================== 布局 ==================== */

.libraryWorkspace {
  display: grid;
  grid-template-columns: 224px minmax(0, 1fr);
  gap: 18px;
  align-items: start;
}

.libraryWorkspace.categoryCollapsed {
  grid-template-columns: minmax(0, 1fr);
}

/* ==================== 文件夹侧栏 ==================== */

.folderPanel {
  position: sticky;
  top: 0;
  display: flex;
  flex-direction: column;
  gap: 8px;
  padding: 14px 10px 12px;
  border-radius: var(--tf-r-card, 20px);
  border: 1px solid var(--tf-line);
  background: var(--tf-glass-card);
  box-shadow:
    inset 0 1px 0 var(--tf-specular-top),
    var(--tf-shadow-card);
  backdrop-filter: blur(20px) saturate(1.15);
  -webkit-backdrop-filter: blur(20px) saturate(1.15);
}

.folderHead {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 0 6px 2px 8px;
}

.folderTitle {
  margin: 0;
  font-size: 12px;
  font-weight: 600;
  letter-spacing: 0.04em;
  color: var(--tf-text-3);
}

.folderAdd {
  width: 26px;
  height: 26px;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  border-radius: 8px;
  border: 1px solid transparent;
  background: transparent;
  color: var(--tf-text-2);
  cursor: pointer;
  transition:
    color 140ms ease,
    background-color 140ms ease,
    border-color 140ms ease;
}

.folderAdd:hover {
  color: var(--tf-text);
  background: var(--tf-glass-inset);
  border-color: var(--tf-line);
}

.folderNav {
  display: flex;
  flex-direction: column;
  gap: 2px;
  max-height: min(58vh, 560px);
  overflow-y: auto;
  padding-right: 2px;
}

.folderItem {
  display: flex;
  align-items: center;
  gap: 8px;
  width: 100%;
  min-height: 32px;
  padding: 0 9px;
  border-radius: 10px;
  border: 1px solid transparent;
  background: transparent;
  color: var(--tf-text-2);
  font-size: 13px;
  text-align: left;
  cursor: pointer;
  transition:
    color 140ms ease,
    background-color 140ms ease;
}

.folderItem:hover {
  color: var(--tf-text);
  background: var(--tf-glass-inset);
}

.folderItem.active {
  color: var(--tf-accent);
  background: var(--tf-accent-soft);
}

.folderName {
  flex: 1;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.folderCount {
  flex: none;
  font-size: 11px;
  color: var(--tf-text-3);
  font-variant-numeric: tabular-nums;
}

.folderRow {
  display: flex;
  align-items: center;
  gap: 1px;
  min-width: 0;
  border-radius: 10px;
}

.folderRow:hover {
  background: var(--tf-glass-inset);
}

.folderRow .folderItemTree {
  flex: 1;
  min-width: 0;
  width: auto;
  padding-left: 3px;
}

.folderRow .folderItemTree:hover,
.folderRow .folderItemTree.active {
  background: transparent;
}

.folderRow .folderItemTree.active {
  color: var(--tf-accent);
}

.folderCaret,
.folderCaretSpacer {
  flex: none;
  width: 18px;
  height: 26px;
}

.folderCaret {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  border: none;
  border-radius: 6px;
  background: transparent;
  color: var(--tf-text-3);
  cursor: pointer;
}

.folderCaret:hover {
  color: var(--tf-text);
  background: var(--tf-glass-card);
}

.folderActions {
  flex: none;
  display: inline-flex;
  align-items: center;
  gap: 1px;
  padding-right: 3px;
  opacity: 0;
  transition: opacity 140ms ease;
}

.folderRow:hover .folderActions,
.folderRow:focus-within .folderActions {
  opacity: 1;
}

.folderAction {
  width: 22px;
  height: 22px;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  border: none;
  border-radius: 6px;
  background: transparent;
  color: var(--tf-text-3);
  cursor: pointer;
}

.folderAction:hover {
  color: var(--tf-text);
  background: var(--tf-glass-card);
}

.folderActionDanger:hover {
  color: var(--tf-danger);
  background: color-mix(in srgb, var(--tf-danger) 10%, transparent);
}

.folderHint {
  margin: 6px 8px 2px;
  font-size: 12px;
  line-height: 1.5;
  color: var(--tf-text-3);
}

.folderHintError {
  color: var(--tf-danger);
}

/* ==================== 主区域 ==================== */

.libraryMain {
  min-width: 0;
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.libraryToolbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
}

.viewTabs {
  display: inline-flex;
  align-items: center;
  gap: 2px;
  padding: 3px;
  border-radius: 999px;
  border: 1px solid var(--tf-line);
  background: var(--tf-glass-card);
  box-shadow: inset 0 1px 0 var(--tf-specular-top);
}

.viewTab {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  height: 30px;
  padding: 0 12px;
  border-radius: 999px;
  border: none;
  background: transparent;
  color: var(--tf-text-2);
  font-size: 12.5px;
  font-weight: 500;
  white-space: nowrap;
  cursor: pointer;
  transition:
    color 150ms ease,
    background-color 150ms ease,
    box-shadow 150ms ease;
}

.viewTab:hover {
  color: var(--tf-text);
}

.viewTab.active {
  color: var(--tf-text);
  background: var(--tf-accent-soft);
  box-shadow: inset 0 0 0 1px color-mix(in srgb, var(--tf-accent) 34%, transparent);
}

.viewTab.active :deep(svg),
.viewTab.active svg {
  color: var(--tf-accent);
}

.toolbarRight {
  display: flex;
  align-items: center;
  gap: 8px;
  flex: 1;
  justify-content: flex-end;
  min-width: 0;
}

.searchBox {
  position: relative;
  display: flex;
  align-items: center;
  flex: 0 1 280px;
  min-width: 170px;
}

.searchIcon {
  position: absolute;
  left: 11px;
  color: var(--tf-text-3);
  pointer-events: none;
}

.searchInput {
  width: 100%;
  height: 34px;
  padding: 0 30px 0 33px;
  border-radius: 999px;
  border: 1px solid var(--tf-line);
  background: var(--tf-glass-card);
  color: var(--tf-text);
  font-size: 12.5px;
  outline: none;
  transition: border-color 140ms ease;
  appearance: none;
}

.searchInput::-webkit-search-cancel-button {
  display: none;
}

.searchInput::placeholder {
  color: var(--tf-text-3);
}

.searchInput:focus {
  border-color: color-mix(in srgb, var(--tf-accent) 55%, transparent);
}

.searchClear {
  position: absolute;
  right: 6px;
  width: 22px;
  height: 22px;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  border: none;
  border-radius: 999px;
  background: transparent;
  color: var(--tf-text-3);
  cursor: pointer;
}

.searchClear:hover {
  color: var(--tf-text);
  background: var(--tf-glass-inset);
}

.sortSelect {
  height: 34px;
  padding: 0 26px 0 12px;
  border-radius: 999px;
  border: 1px solid var(--tf-line);
  background: var(--tf-glass-card);
  color: var(--tf-text-2);
  font-size: 12.5px;
  cursor: pointer;
  outline: none;
  appearance: none;
  background-image:
    linear-gradient(45deg, transparent 50%, var(--tf-text-3) 50%),
    linear-gradient(135deg, var(--tf-text-3) 50%, transparent 50%);
  background-position:
    calc(100% - 15px) 15px,
    calc(100% - 11px) 15px;
  background-size:
    4px 4px,
    4px 4px;
  background-repeat: no-repeat;
}

.sortSelect:hover,
.sortSelect:focus {
  border-color: color-mix(in srgb, var(--tf-accent) 45%, var(--tf-line));
  color: var(--tf-text);
}

.sortSelect option {
  background: var(--tf-panel);
  color: var(--tf-text);
}

/* ==================== 布局与缩略图控制 ==================== */

.displayRow {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}

.toolbarToggle {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  height: 30px;
  padding: 0 10px;
  border-radius: 999px;
  border: 1px solid var(--tf-line);
  background: var(--tf-glass-card);
  color: var(--tf-text-2);
  font-size: 12px;
  cursor: pointer;
  transition:
    color 140ms ease,
    border-color 140ms ease,
    background-color 140ms ease;
}

.toolbarToggle:hover {
  color: var(--tf-text);
  border-color: color-mix(in srgb, var(--tf-accent) 34%, var(--tf-line));
}

.layoutSwitch {
  display: inline-flex;
  align-items: center;
  gap: 2px;
  padding: 3px;
  border-radius: 999px;
  border: 1px solid var(--tf-line);
  background: var(--tf-glass-card);
}

.layoutButton {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  height: 26px;
  padding: 0 10px;
  border-radius: 999px;
  border: none;
  background: transparent;
  color: var(--tf-text-2);
  font-size: 12px;
  cursor: pointer;
  transition:
    color 140ms ease,
    background-color 140ms ease;
}

.layoutButton:hover {
  color: var(--tf-text);
}

.layoutButton.active {
  color: var(--tf-text);
  background: var(--tf-accent-soft);
  box-shadow: inset 0 0 0 1px color-mix(in srgb, var(--tf-accent) 34%, transparent);
}

.layoutButton.active svg {
  color: var(--tf-accent);
}

.thumbSwitch {
  display: inline-flex;
  align-items: center;
  gap: 2px;
  height: 32px;
  padding: 0 4px 0 8px;
  border-radius: 999px;
  border: 1px solid var(--tf-line);
  background: var(--tf-glass-card);
  color: var(--tf-text-3);
}

.thumbIcon {
  margin-right: 2px;
}

.thumbButton {
  min-width: 28px;
  height: 24px;
  padding: 0 7px;
  border-radius: 999px;
  border: none;
  background: transparent;
  color: var(--tf-text-2);
  font-size: 11.5px;
  cursor: pointer;
  transition:
    color 140ms ease,
    background-color 140ms ease;
}

.thumbButton:hover {
  color: var(--tf-text);
}

.thumbButton.active {
  color: var(--tf-text);
  background: var(--tf-accent-soft);
  box-shadow: inset 0 0 0 1px color-mix(in srgb, var(--tf-accent) 34%, transparent);
}

.layoutHint {
  font-size: 11.5px;
  color: var(--tf-text-3);
}

/* ==================== 已应用筛选 ==================== */

.activeFilters {
  display: flex;
  align-items: center;
  gap: 6px 8px;
  flex-wrap: wrap;
  padding: 8px 10px;
  border-radius: 14px;
  border: 1px dashed color-mix(in srgb, var(--tf-accent) 30%, var(--tf-line));
  background: color-mix(in srgb, var(--tf-glass-card) 72%, transparent);
}

.activeFiltersLabel {
  font-size: 11.5px;
  font-weight: 600;
  letter-spacing: 0.03em;
  color: var(--tf-text-3);
}

.activeFilterChip {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  max-width: 260px;
  height: 24px;
  padding: 0 8px 0 10px;
  border-radius: 999px;
  border: 1px solid color-mix(in srgb, var(--tf-accent) 40%, transparent);
  background: var(--tf-accent-soft);
  color: var(--tf-text);
  font-size: 11.5px;
  cursor: pointer;
  transition: border-color 140ms ease;
}

.activeFilterChip:hover {
  border-color: color-mix(in srgb, var(--tf-accent) 70%, transparent);
}

.activeFilterChipText {
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.activeFiltersClear {
  height: 24px;
  padding: 0 9px;
  border-radius: 999px;
  border: 1px solid transparent;
  background: transparent;
  color: var(--tf-accent);
  font-size: 11.5px;
  cursor: pointer;
}

.activeFiltersClear:hover {
  background: var(--tf-glass-inset);
}

/* ==================== 批量操作 ==================== */

.batchBar {
  position: sticky;
  top: 6px;
  z-index: 5;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px 14px;
  flex-wrap: wrap;
  padding: 9px 12px;
  border-radius: 16px;
  border: 1px solid color-mix(in srgb, var(--tf-accent) 34%, var(--tf-line));
  background: var(--tf-glass-elevated, var(--tf-glass-card));
  box-shadow:
    inset 0 1px 0 var(--tf-specular-top),
    var(--tf-shadow-card);
  backdrop-filter: blur(20px) saturate(1.15);
  -webkit-backdrop-filter: blur(20px) saturate(1.15);
}

.batchSummary {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.batchSelectAll,
.batchClear {
  height: 28px;
  padding: 0 10px;
  border-radius: 999px;
  border: 1px solid var(--tf-line);
  background: var(--tf-glass-card);
  color: var(--tf-text-2);
  font-size: 12px;
  cursor: pointer;
}

.batchSelectAll:hover:not(:disabled),
.batchClear:hover:not(:disabled) {
  color: var(--tf-text);
  border-color: color-mix(in srgb, var(--tf-accent) 34%, var(--tf-line));
}

.batchCount {
  font-size: 12.5px;
  font-weight: 600;
  color: var(--tf-text);
  font-variant-numeric: tabular-nums;
}

.batchActions {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}

.batchButton {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  height: 28px;
  padding: 0 10px;
  border-radius: 999px;
  border: 1px solid var(--tf-line);
  background: var(--tf-glass-card);
  color: var(--tf-text-2);
  font-size: 12px;
  cursor: pointer;
  transition:
    color 140ms ease,
    border-color 140ms ease,
    background-color 140ms ease;
}

.batchButton:hover:not(:disabled) {
  color: var(--tf-text);
  border-color: color-mix(in srgb, var(--tf-accent) 40%, var(--tf-line));
  background: var(--tf-accent-soft);
}

.batchButton:disabled,
.batchSelectAll:disabled,
.batchClear:disabled {
  opacity: 0.5;
  cursor: not-allowed;
}

.batchButtonDanger:hover:not(:disabled) {
  color: var(--tf-danger);
  border-color: color-mix(in srgb, var(--tf-danger) 45%, transparent);
  background: color-mix(in srgb, var(--tf-danger) 10%, transparent);
}

.batchReport {
  display: flex;
  flex-direction: column;
  gap: 6px;
  padding: 10px 12px;
  border-radius: 14px;
  border: 1px solid color-mix(in srgb, var(--tf-accent) 34%, var(--tf-line));
  background: color-mix(in srgb, var(--tf-glass-card) 82%, transparent);
  color: var(--tf-text);
  font-size: 12.5px;
}

.batchReport.hasFailures {
  border-color: color-mix(in srgb, var(--tf-danger) 45%, var(--tf-line));
}

.batchReportHead {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
}

.batchReportTitle {
  font-weight: 600;
}

.batchReportClose {
  width: 24px;
  height: 24px;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  border: none;
  border-radius: 999px;
  background: transparent;
  color: var(--tf-text-3);
  cursor: pointer;
}

.batchReportClose:hover {
  color: var(--tf-text);
  background: var(--tf-glass-inset);
}

.batchFailureList {
  margin: 0;
  padding: 0;
  list-style: none;
  display: flex;
  flex-direction: column;
  gap: 4px;
  max-height: 180px;
  overflow-y: auto;
}

.batchFailureItem {
  display: flex;
  align-items: baseline;
  gap: 8px;
  min-width: 0;
  padding: 5px 8px;
  border-radius: 8px;
  background: color-mix(in srgb, var(--tf-danger) 8%, transparent);
}

.batchFailureName {
  flex: 0 1 auto;
  max-width: 45%;
  font-weight: 600;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.batchFailureMsg {
  flex: 1 1 auto;
  min-width: 0;
  color: color-mix(in srgb, var(--tf-danger) 72%, var(--tf-text));
  word-break: break-word;
}

/* ==================== 筛选行 ==================== */

.filterRow {
  display: flex;
  align-items: center;
  gap: 10px 14px;
  flex-wrap: wrap;
}

.filterGroup {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}

.tagFilterGroup {
  flex: 1;
  min-width: 0;
  flex-wrap: nowrap;
  overflow-x: auto;
  padding-bottom: 2px;
  scrollbar-width: thin;
}

.filterChip {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  height: 28px;
  padding: 0 11px;
  border-radius: 999px;
  border: 1px solid var(--tf-line);
  background: var(--tf-glass-card);
  color: var(--tf-text-2);
  font-size: 12px;
  white-space: nowrap;
  cursor: pointer;
  transition:
    color 140ms ease,
    background-color 140ms ease,
    border-color 140ms ease;
}

.filterChip:hover {
  color: var(--tf-text);
  border-color: color-mix(in srgb, var(--tf-accent) 34%, var(--tf-line));
}

.filterChip.active {
  color: var(--tf-accent);
  border-color: color-mix(in srgb, var(--tf-accent) 50%, transparent);
  background: var(--tf-accent-soft);
}

.tagChip {
  max-width: 180px;
}

.tagName {
  overflow: hidden;
  text-overflow: ellipsis;
}

.tagCount {
  font-size: 10.5px;
  color: var(--tf-text-3);
  font-variant-numeric: tabular-nums;
}

.filterChip.active .tagCount {
  color: var(--tf-accent);
}

/* ==================== 状态 ==================== */

.libraryState {
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 8px;
  min-height: 320px;
  padding: 44px 24px;
  border-radius: var(--tf-r-card, 20px);
  border: 1px dashed var(--tf-line);
  background: color-mix(in srgb, var(--tf-glass-card) 70%, transparent);
  text-align: center;
}

.libraryStateCompact {
  min-height: 220px;
}

.stateTitle {
  margin: 6px 0 0;
  font-size: 15px;
  font-weight: 600;
  color: var(--tf-text);
}

.stateDesc {
  margin: 0;
  max-width: 420px;
  font-size: 12.5px;
  line-height: 1.6;
  color: var(--tf-text-2);
  word-break: break-word;
}

.stateActions {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-top: 10px;
}

.emptyArt {
  width: 72px;
  height: 72px;
  display: grid;
  place-items: center;
  border-radius: 24px;
  background: var(--tf-glass-inset);
  color: var(--tf-text-3);
  box-shadow: inset 0 1px 0 var(--tf-specular-top);
}

.libraryStateError {
  border-style: solid;
  color: var(--tf-danger);
}

/* ==================== 网格 ==================== */

.assetGrid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(var(--assetTileMin, 196px), 1fr));
  gap: 14px;
  transition: opacity 160ms ease;
}

.assetGrid.layout-masonry {
  display: block;
  columns: var(--assetTileMin, 196px);
  column-gap: 14px;
}

.assetGrid.layout-masonry :deep(.assetCard) {
  width: 100%;
  break-inside: avoid;
  margin: 0 0 14px;
}

.assetGrid.layout-list {
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.assetGrid.refreshing {
  opacity: 0.55;
}

.assetSkeleton {
  display: flex;
  flex-direction: column;
  gap: 8px;
  padding: 8px 8px 12px;
  border-radius: var(--tf-r-card, 20px);
  border: 1px solid var(--tf-line);
  background: var(--tf-glass-card);
}

.skeletonMedia {
  aspect-ratio: 4 / 3;
  border-radius: 14px;
  background: linear-gradient(
    100deg,
    var(--tf-glass-inset) 30%,
    color-mix(in srgb, var(--tf-glass-card) 86%, var(--tf-text) 8%) 50%,
    var(--tf-glass-inset) 70%
  );
  background-size: 220% 100%;
  animation: skeletonShimmer 1.4s ease-in-out infinite;
}

.skeletonLine {
  height: 10px;
  margin-left: 4px;
  border-radius: 999px;
  background: var(--tf-glass-inset);
}

.skeletonW70 {
  width: 70%;
}

.skeletonW45 {
  width: 45%;
}

@keyframes skeletonShimmer {
  0% {
    background-position: 100% 0;
  }
  100% {
    background-position: -100% 0;
  }
}

.libraryFoot {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 6px 2px 4px;
}

.footCount {
  font-size: 12px;
  color: var(--tf-text-3);
  font-variant-numeric: tabular-nums;
}

/* ==================== 复制到项目 / 主动更新 ==================== */

.operationNotice {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 10px 12px 10px 14px;
  border-radius: 14px;
  border: 1px solid color-mix(in srgb, var(--tf-accent) 34%, var(--tf-line));
  background: color-mix(in srgb, var(--tf-accent) 10%, var(--tf-glass-card));
  color: var(--tf-text);
  font-size: 12.5px;
  line-height: 1.55;
}

.operationNoticeText {
  min-width: 0;
  word-break: break-word;
}

.operationNoticeClose {
  flex: none;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 24px;
  height: 24px;
  padding: 0;
  border: none;
  border-radius: 999px;
  background: transparent;
  color: var(--tf-text-2);
  cursor: pointer;
  transition: background 140ms ease, color 140ms ease;
}

.operationNoticeClose:hover {
  background: var(--tf-glass-inset);
  color: var(--tf-text);
}

.operationNoticeClose:focus-visible {
  outline: 2px solid var(--tf-accent);
  outline-offset: 1px;
}

.copyDialogBody {
  display: flex;
  flex-direction: column;
  gap: 14px;
  color: var(--tf-text);
  font-size: 13px;
  line-height: 1.6;
}

.copyLead {
  margin: 0;
  color: var(--tf-text-2);
}

.copyLead strong {
  color: var(--tf-text);
  font-weight: 600;
}

.copyField {
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.copyLabel {
  font-size: 12px;
  font-weight: 600;
  color: var(--tf-text-2);
}

.copyTargetSelect {
  width: 100%;
}

.copyHint {
  margin: 0;
  font-size: 12px;
  line-height: 1.6;
  color: var(--tf-text-3);
}

.copySummary {
  display: flex;
  flex-direction: column;
  gap: 6px;
  padding: 12px 14px;
  border-radius: 14px;
  border: 1px solid var(--tf-line);
  background: var(--tf-glass-inset);
}

.copyVersionGrid {
  display: flex;
  flex-direction: column;
  gap: 6px;
  padding: 12px 14px;
  border-radius: 14px;
  border: 1px solid var(--tf-line);
  background: var(--tf-glass-inset);
}

.copySummaryLine {
  margin: 0;
  font-size: 12.5px;
  line-height: 1.6;
  color: var(--tf-text);
  word-break: break-word;
}

.copySummaryMuted {
  color: var(--tf-text-2);
}

.copyStatusLine {
  margin: 0;
  padding: 10px 12px;
  border-radius: 12px;
  border: 1px solid var(--tf-line);
  background: var(--tf-glass-card);
  font-size: 12.5px;
  font-weight: 600;
  line-height: 1.55;
  color: var(--tf-text);
}

.copyStatusLine.is-source-newer {
  border-color: color-mix(in srgb, var(--tf-accent) 42%, var(--tf-line));
  background: color-mix(in srgb, var(--tf-accent) 10%, var(--tf-glass-card));
}

.copyStatusLine.is-up-to-date {
  border-color: color-mix(in srgb, var(--tf-text-3) 30%, var(--tf-line));
  color: var(--tf-text-2);
}

.copyStatusLine.is-source-unavailable,
.copyStatusLine.is-not-copy {
  border-color: color-mix(in srgb, var(--tf-danger) 36%, var(--tf-line));
  background: color-mix(in srgb, var(--tf-danger) 8%, var(--tf-glass-card));
}

.copyNotice {
  display: flex;
  flex-direction: column;
  gap: 6px;
  padding: 10px 12px;
  border-radius: 12px;
  border: 1px solid var(--tf-line);
  background: var(--tf-glass-inset);
  font-size: 12.5px;
  line-height: 1.55;
}

.copyNotice p {
  margin: 0;
  word-break: break-word;
}

.copyNoticeError {
  border-color: color-mix(in srgb, var(--tf-danger) 36%, var(--tf-line));
  background: color-mix(in srgb, var(--tf-danger) 8%, var(--tf-glass-card));
  color: var(--tf-text);
}

.copyErrorText {
  margin: 0;
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
  padding: 10px 12px;
  border-radius: 12px;
  border: 1px solid color-mix(in srgb, var(--tf-danger) 36%, var(--tf-line));
  background: color-mix(in srgb, var(--tf-danger) 8%, var(--tf-glass-card));
  color: var(--tf-text);
  font-size: 12.5px;
  line-height: 1.55;
  word-break: break-word;
}

.copyTextBtn {
  padding: 2px 8px;
  border: 1px solid var(--tf-line);
  border-radius: 999px;
  background: var(--tf-glass-card);
  color: var(--tf-accent);
  font-size: 12px;
  cursor: pointer;
  transition: background 140ms ease;
}

.copyTextBtn:hover {
  background: var(--tf-accent-soft);
}

.copyTextBtn:focus-visible {
  outline: 2px solid var(--tf-accent);
  outline-offset: 1px;
}

.copyDialogFooter {
  display: flex;
  justify-content: flex-end;
  align-items: center;
  gap: 10px;
}

.profileFilterGroup {
  padding-left: 10px;
  border-left: 1px solid var(--tf-line);
}

.profileChip .tagName {
  max-width: 150px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.profileManageChip {
  border-style: dashed;
  color: var(--tf-text-2);
}

.profileGroupBanner {
  display: flex;
  align-items: center;
  gap: 11px;
  padding: 10px 13px;
  border-radius: 14px;
  border: 1px solid color-mix(in srgb, var(--tf-accent) 34%, var(--tf-line));
  background: color-mix(in srgb, var(--tf-accent) 8%, var(--tf-glass-card));
}

.profileGroupIcon {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 30px;
  height: 30px;
  flex-shrink: 0;
  border-radius: 10px;
  color: var(--tf-accent);
  background: color-mix(in srgb, var(--tf-accent) 16%, transparent);
}

.profileGroupText {
  min-width: 0;
  flex: 1;
  display: flex;
  flex-direction: column;
  gap: 2px;
}

.profileGroupText strong {
  font-size: 13px;
}

.profileGroupText span {
  font-size: 11.5px;
  color: var(--tf-text-2);
}

.profileGroupAction {
  flex-shrink: 0;
  padding: 6px 10px;
  border-radius: 9px;
  border: 1px solid var(--tf-line);
  background: transparent;
  color: var(--tf-text);
  font: inherit;
  font-size: 12px;
  cursor: pointer;
}

@media (prefers-reduced-motion: reduce) {
  .skeletonMedia {
    animation: none;
  }

  .folderAction,
  .filterChip,
  .viewTab,
  .folderItem,
  .layoutButton,
  .thumbButton,
  .toolbarToggle,
  .batchButton,
  .operationNoticeClose,
  .copyTextBtn {
    transition-duration: 0.01ms !important;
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
