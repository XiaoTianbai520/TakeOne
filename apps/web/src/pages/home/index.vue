<template>
  <div class="home" :class="{ sidebarCollapsed }">
    <!-- macOS Ambient Depth Backdrop + Pointer Glow + Subtle Clapperboard Dot Watermark -->
    <div class="ambientStage" aria-hidden="true">
      <div class="ambientDots" />
      <canvas ref="watermarkCanvas" class="watermarkCanvas" width="560" height="560" />
      <pointerGlow class="homePointerGlow" :gridSize="24" :radius="740" :dotRadius="380" :restX="60" :restY="16" />
    </div>

    <!-- Collapsible Frosted Left Sidebar -->
    <aside class="homeSidebar" aria-label="主导航">
      <div class="sidebarHeader">
        <div class="brand">
          <span class="brandMark"><img class="brandLogo" :src="logoUrl" alt="" /></span>
          <span class="brandWord" :aria-hidden="sidebarCollapsed || undefined">TakeOne</span>
        </div>
        <button
          class="sidebarToggleButton"
          type="button"
          title="收起侧栏"
          aria-label="收起侧栏"
          :disabled="sidebarCollapsed"
          :aria-hidden="sidebarCollapsed || undefined"
          @click="sidebarCollapsed = true">
          <icon-layout-sidebar-left-collapse :size="16" aria-hidden="true" />
        </button>
      </div>

      <nav class="sidebarNav" aria-label="视图切换">
        <springSegmented
          v-model="activeView"
          orientation="vertical"
          :collapsed="sidebarCollapsed"
          :options="sidebarNavOptions"
          :iconSize="17"
          ariaLabel="首页视图" />
        <button
          class="sidebarActionItem"
          type="button"
          aria-label="设置"
          :title="sidebarCollapsed ? '设置' : undefined"
          @click="openSettings()">
          <span class="navIconSlot" aria-hidden="true"><icon-settings :size="17" /></span>
          <span class="navLabel" :aria-hidden="sidebarCollapsed || undefined">设置</span>
        </button>
      </nav>

      <div class="sidebarFooter">
        <accountMenu sidebar :compact="sidebarCollapsed" @logout="leaveAfterLogout" @openAdmin="openSettings('admin')" />
      </div>
    </aside>

    <!-- Main Scrollable Stage -->
    <div class="mainColumn">
      <header class="utilityBar">
        <div class="utilityLeft">
          <span class="sidebarExpandSlot" :class="{ open: sidebarCollapsed }" :aria-hidden="!sidebarCollapsed || undefined">
            <liquidButton
              variant="icon"
              title="展开侧栏"
              aria-label="展开侧栏"
              :disabled="!sidebarCollapsed"
              @click="sidebarCollapsed = false">
              <template #icon><icon-layout-sidebar-left-expand :size="16" /></template>
            </liquidButton>
          </span>
          <span class="pageCrumb">{{ pageCrumb }}</span>
        </div>

        <div class="utilityRight">
          <liquidButton
            variant="glass"
            shape="pill"
            tag="a"
            href="https://github.com/XiaoTianbai520/TakeOne"
            target="_blank"
            rel="noopener noreferrer">
            <template #icon><icon-brand-github :size="15" /></template>
            GitHub
          </liquidButton>
          <liquidButton
            variant="glass"
            shape="pill"
            :aria-label="isDarkTheme ? '切换为浅色主题' : '切换为深色主题'"
            @click="toggleTheme">
            <template #icon>
              <icon-moon v-if="isDarkTheme" :size="15" />
              <icon-sun v-else :size="15" />
            </template>
            {{ isDarkTheme ? "深色" : "浅色" }}
          </liquidButton>
        </div>
      </header>

      <main class="stageScroll">
        <!-- ==================== VIEW 1: HOME OVERVIEW ==================== -->
        <div
          v-if="activeView === 'home'"
          key="home"
          class="homeCanvas viewEnter">
            <section class="creationPanel" aria-label="创建项目">
              <div class="compactGreeting">
                <span class="greetingMark" aria-hidden="true"><img class="greetingLogo" :src="logoUrl" alt="" /></span>
                <h1>今天要做点什么？</h1>
              </div>

              <div
                ref="promptCardRef"
                class="promptCard"
                :class="{ draggingAttachments }"
                @dragenter.capture="dragEnterAttachments"
                @dragover.capture="dragOverAttachments"
                @dragleave.capture="dragLeaveAttachments"
                @drop.capture="dropAttachments">
                <div v-if="draggingAttachments" class="attachmentDropOverlay" role="status" aria-live="polite">
                  <icon-paperclip :size="22" aria-hidden="true" />
                  <strong>松开添加参考素材</strong>
                  <span>图片、视频、文档或代码文件</span>
                </div>
                <input
                  ref="attachmentInput"
                  type="file"
                  :accept="attachmentAccept"
                  multiple
                  hidden
                  :disabled="creating || opening"
                  @change="selectAttachments" />
                <attachmentList
                  v-if="promptAttachments.length"
                  class="promptAttachments"
                  :attachments="promptAttachments"
                  removable
                  restorable
                  :disabled="creating || opening"
                  @remove="promptAttachments.splice($event, 1)"
                  @restore="restoreAttachment" />
                <textarea
                  ref="promptInput"
                  v-model="prompt"
                  class="promptTextarea"
                  rows="3"
                  :disabled="creating || opening"
                  :placeholder="promptPlaceholder"
                  aria-label="创作描述"
                  @paste.capture="pasteAttachments"
                  @keydown.ctrl.enter.prevent="createProject()"
                  @keydown.meta.enter.prevent="createProject()" />
                <div class="composerFooter">
                  <liquidButton
                    class="attachmentButton"
                    variant="icon"
                    shape="circle"
                    iconMotion="spark"
                    :disabled="creating || opening"
                    aria-label="添加附件"
                    title="添加附件"
                    @click="attachmentInput?.click()">
                    <template #icon><icon-paperclip :size="15" /></template>
                  </liquidButton>

                  <span class="composerModeHint">
                    <icon-sparkles :size="13" aria-hidden="true" />
                    <span>新建项目并在画布启动助手</span>
                  </span>

                  <modelPopover
                    v-model="selectedModel"
                    v-model:reasoningEffort="reasoningEffort"
                    class="modelSelect"
                    :disabled="creating || opening" />

                  <liquidButton
                    class="sendButton"
                    variant="primary"
                    shape="circle"
                    iconMotion="send"
                    magnetic
                    :loading="creating"
                    :disabled="creating || opening"
                    aria-label="新建项目并开始创作"
                    title="开始创作 (Ctrl/⌘ + Enter)"
                    @click="createProject()">
                    <template #icon><icon-arrow-up :size="16" /></template>
                  </liquidButton>
                </div>
              </div>
            </section>

            <!-- Recent Projects Block (First Card = + 新建项目) -->
            <section class="homeBlock" aria-labelledby="homeRecentTitle">
              <div class="blockHeader">
                <h2 id="homeRecentTitle">项目</h2>
                <liquidButton variant="subtle" shape="pill" @click="activeView = 'projects'">
                  <span>更多</span>
                  <icon-chevron-right :size="14" aria-hidden="true" />
                </liquidButton>
              </div>

              <div class="recentGrid">
                <button
                  class="createProjectCard"
                  type="button"
                  :disabled="creating || opening"
                  aria-label="新建项目"
                  @click="createProject(false)">
                  <span class="createPlusOrb" aria-hidden="true">
                    <icon-plus :size="20" stroke="2.2" />
                  </span>
                  <strong>新建项目</strong>
                  <span>创建空白画布与剧本空间</span>
                </button>

                <article
                  v-for="(project, index) in recentProjects"
                  :key="project.id"
                  class="projectCard glassSurface">
                  <button
                    class="projectEntry"
                    type="button"
                    :disabled="creating || opening"
                    :aria-label="`打开项目 ${project.name}`"
                    @click="openProject(project)">
                    <span class="projectTray" aria-hidden="true">
                      <span class="trayGlow" />
                      <span class="trayWireframe">
                        <span
                          v-for="(nodeKind, nodeIndex) in wireframeKinds(index)"
                          :key="nodeIndex"
                          class="wireCluster">
                          <span class="wireNode" :class="{ tall: nodeIndex === 1 }">
                            <i class="wireDot" :class="`type-${nodeKind}`" />
                            <i class="wireBar" />
                          </span>
                          <span v-if="nodeIndex < 2" class="wireLink" />
                        </span>
                      </span>
                    </span>
                    <span class="projectInfo">
                      <span class="projectName" :title="project.name">{{ project.name }}</span>
                      <span class="projectTags">
                        <span class="roleBadge" :class="`role-${project.role}`">{{ roleLabels[project.role] }}</span>
                        <span class="memberCount" :title="`${project.memberCount} 名成员`">
                          <icon-users :size="11" aria-hidden="true" />{{ project.memberCount }}
                        </span>
                      </span>
                      <span class="projectTime">最近打开 {{ formatOpened(project.lastOpenedAt) }}</span>
                    </span>
                  </button>
                  <div class="projectActions">
                    <button
                      class="actionMini"
                      type="button"
                      :disabled="creating || opening"
                      :aria-label="`管理项目成员 ${project.name}`"
                      title="成员管理"
                      @click.stop="openMembers(project)">
                      <icon-users :size="14" />
                    </button>
                    <button
                      v-if="project.role !== 'editor'"
                      class="actionMini"
                      type="button"
                      :disabled="creating || opening"
                      :aria-label="`重命名项目 ${project.name}`"
                      title="重命名"
                      @click.stop="renameProject(project)">
                      <icon-edit :size="14" />
                    </button>
                    <button
                      v-if="project.role === 'owner'"
                      class="actionMini danger"
                      type="button"
                      :disabled="creating || opening"
                      :aria-label="`删除项目 ${project.name}`"
                      title="删除项目"
                      @click.stop="removeProject(project)">
                      <icon-trash :size="14" />
                    </button>
                  </div>
                </article>

                <div v-if="!recentProjects.length" class="recentEmptyGuide glassSurface">
                  <icon-folder-plus :size="24" stroke="1.4" aria-hidden="true" />
                  <strong>从第一个项目开始</strong>
                  <span>点击“新建项目”，或在上方直接输入创意开启你的第一条创作工作流。</span>
                </div>
              </div>
            </section>

            <!-- Quick Creation Templates -->
            <section class="homeBlock" aria-label="快捷创作模板">
              <div class="blockHeader">
                <h2>快捷创作模板</h2>
              </div>
              <div class="templateGrid">
                <button
                  v-for="item in creationTemplates"
                  :key="item.title"
                  class="templateCard glassSurface"
                  type="button"
                  :disabled="creating || opening"
                  @click="applyTemplate(item.prompt)">
                  <span class="templateTop">
                    <span class="templateIconBox" aria-hidden="true">
                      <component :is="item.icon" :size="19" stroke="1.65" />
                    </span>
                    <icon-arrow-up-right class="templateArrow" :size="16" aria-hidden="true" />
                  </span>
                  <span class="templateInfo">
                    <strong>{{ item.title }}</strong>
                    <span>{{ item.description }}</span>
                  </span>
                </button>
              </div>
            </section>

            <footer class="homeFoot">
              <icon-lock :size="13" />
              <span>画布与素材保存在你的账号空间 · 模型 Key 与个人记忆按账号隔离</span>
            </footer>
          </div>

        <!-- ==================== VIEW 2: FULL PROJECTS LIST ==================== -->
        <div
          v-else-if="activeView === 'projects'"
          key="projects"
          class="projectsCanvas viewEnter">
            <section class="projectList" aria-labelledby="projectListTitle">
              <div class="sectionHeader">
                <h2 id="projectListTitle">
                  项目列表
                  <span class="countPill">{{ filteredProjects.length }}</span>
                </h2>

                <springSegmented
                  v-model="scope"
                  :options="scopeTabOptions"
                  ariaLabel="项目归属筛选" />

                <div class="projectTools">
                  <liquidButton
                    variant="primary"
                    iconMotion="rotate"
                    magnetic
                    :disabled="creating || opening"
                    aria-label="新建项目"
                    @click="createProject(false)">
                    <template #icon><icon-plus :size="15" /></template>
                    新建项目
                  </liquidButton>

                  <liquidButton
                    variant="icon"
                    magnetic
                    :aria-label="sortDescending ? '按时间降序' : '按时间升序'"
                    :title="sortDescending ? '按时间降序' : '按时间升序'"
                    @click="sortDescending = !sortDescending">
                    <template #icon>
                      <icon-sort-descending v-if="sortDescending" :size="16" />
                      <icon-sort-ascending v-else :size="16" />
                    </template>
                  </liquidButton>

                  <springSegmented
                    v-model="viewMode"
                    compact
                    :options="viewModeOptions"
                    :iconSize="15"
                    ariaLabel="项目视图" />
                </div>
              </div>

              <div ref="projectItemsViewportRef" class="projectItemsViewport" @transitionend="onProjectHeightEnd">
                <div v-if="filteredProjects.length" class="projectItems" :class="{ listView: viewMode === 'list', settling: projectListSettling }">
                  <article
                    v-for="(project, index) in filteredProjects"
                    :key="project.id"
                    class="projectCard glassSurface">
                    <button
                      class="projectEntry"
                      type="button"
                      :disabled="creating || opening"
                      :aria-label="`打开项目 ${project.name}`"
                      @click="openProject(project)">
                      <span class="projectTray" aria-hidden="true">
                        <span class="trayGlow" />
                        <span class="trayWireframe">
                          <span
                            v-for="(nodeKind, nodeIndex) in wireframeKinds(index)"
                            :key="nodeIndex"
                            class="wireCluster">
                            <span class="wireNode" :class="{ tall: nodeIndex === 1 }">
                              <i class="wireDot" :class="`type-${nodeKind}`" />
                              <i class="wireBar" />
                            </span>
                            <span v-if="nodeIndex < 2" class="wireLink" />
                          </span>
                        </span>
                      </span>
                      <span class="projectInfo">
                        <span class="projectName" :title="project.name">{{ project.name }}</span>
                        <span class="projectTags">
                          <span class="roleBadge" :class="`role-${project.role}`">{{ roleLabels[project.role] }}</span>
                          <span class="memberCount" :title="`${project.memberCount} 名成员`">
                            <icon-users :size="11" aria-hidden="true" />{{ project.memberCount }}
                          </span>
                        </span>
                        <span class="projectTime">最近打开 {{ formatOpened(project.lastOpenedAt) }}</span>
                      </span>
                    </button>
                    <div class="projectActions">
                      <button
                        class="actionMini"
                        type="button"
                        :disabled="creating || opening"
                        :aria-label="`管理项目成员 ${project.name}`"
                        title="成员管理"
                        @click.stop="openMembers(project)">
                        <icon-users :size="14" />
                      </button>
                      <button
                        v-if="project.role !== 'editor'"
                        class="actionMini"
                        type="button"
                        :disabled="creating || opening"
                        :aria-label="`重命名项目 ${project.name}`"
                        title="重命名"
                        @click.stop="renameProject(project)">
                        <icon-edit :size="14" />
                      </button>
                      <button
                        v-if="project.role === 'owner'"
                        class="actionMini danger"
                        type="button"
                        :disabled="creating || opening"
                        :aria-label="`删除项目 ${project.name}`"
                        title="删除项目"
                        @click.stop="removeProject(project)">
                        <icon-trash :size="14" />
                      </button>
                    </div>
                </article>
              </div>

                <div v-else class="emptyProjects glassSurface">
                  <icon-folder-plus :size="28" stroke="1.4" />
                  <template v-if="scope === 'shared'">
                    <strong>还没有共享给你的项目</strong>
                    <span>项目所有者或管理员按用户名把你添加为协作成员后，会显示在这里。</span>
                  </template>
                  <template v-else>
                    <strong>从第一个项目开始</strong>
                    <span>点击“新建项目”，或切回首页描述你的故事创意。</span>
                  </template>
                </div>
              </div>
            </section>
        </div>

        <!-- ==================== VIEW 3: PERSONAL ASSET LIBRARY ==================== -->
        <div
          v-else-if="activeView === 'library'"
          key="library"
          class="libraryCanvas viewEnter">
          <assetLibraryView :key="`user:${currentUser?.id ?? 'anon'}`" scope="personal" />
        </div>
      </main>
    </div>

    <settings v-model="settingsVisible" v-model:panel="settingsPanel" />
    <projectMembers v-model="membersVisible" :project="membersProject" @leave="onMemberLeft" @changed="refreshProjects" />
  </div>
</template>

<script setup lang="ts">
import { v4 } from "uuid";
import axios from "axios";
import { storeToRefs } from "pinia";
import { computed, nextTick, onMounted, onUnmounted, ref, watch } from "vue";
import { useRouter } from "vue-router";
import { ElMessage, ElMessageBox } from "element-plus";
import { getReadableFileMimeType, readableFileAccept } from "@/extensions/documentFormats";
import {
  IconSettings, IconBrandGithub, IconLayoutGrid, IconList, IconPhoto,
  IconSortDescending, IconSortAscending, IconEdit, IconTrash,
  IconFolderPlus, IconPaperclip, IconSparkles, IconMovie,
  IconLock, IconUsers, IconVideo, IconHome, IconFolder,
  IconPlus, IconArrowUp, IconArrowUpRight, IconChevronRight,
  IconMoon, IconSun, IconLayoutSidebarLeftCollapse, IconLayoutSidebarLeftExpand,
} from "@tabler/icons-vue";
import modelPopover from "@/components/modelPopover.vue";
import attachmentList from "@/components/agent/attachmentList.vue";
import accountMenu from "@/components/accountMenu.vue";
import pointerGlow from "@/components/pointerGlow.vue";
import liquidButton from "@/components/ui/liquidButton.vue";
import springSegmented, { type SpringSegmentOption } from "@/components/ui/springSegmented.vue";
import { prefersReducedMotion } from "@/components/ui/motionTokens";
import { createPastedTextFile, readTextAttachment } from "@/components/agent/textAttachments";
import type { AgentAttachment } from "@/components/agent/types";
import logoUrl from "@toonflow/assets/logo.svg";
import { useWorkspaceStore, type Project, type ProjectRole, type ProjectScope } from "@/stores/workspace";
import useWorkspaceFiles from "@/lib/workspaceFiles";
import { currentUser } from "@/stores/auth";
import { uiSettings, updateUiSettings } from "@/stores/settings";
import settings from "@/components/settings/index.vue";
import projectMembers from "./projectMembers.vue";
import assetLibraryView from "@/components/assetLibrary/assetLibraryView.vue";

const router = useRouter();
const workspaceStore = useWorkspaceStore();
const { projectList } = storeToRefs(workspaceStore);

const activeView = ref<"home" | "projects" | "library">("home");
const sidebarCollapsed = ref(false);
const settingsVisible = ref(false);
const settingsPanel = ref("");
const membersVisible = ref(false);
const membersProject = ref<Project | null>(null);
const creating = ref(false);
const opening = ref(false);
const prompt = ref("");
const promptInput = ref<HTMLTextAreaElement>();
const promptCardRef = ref<HTMLElement>();
const promptAttachments = ref<AgentAttachment[]>([]);
const attachmentInput = ref<HTMLInputElement>();
const watermarkCanvas = ref<HTMLCanvasElement>();
const attachmentAccept = `image/*,video/*,${readableFileAccept}`;
const draggingAttachments = ref(false);
let attachmentDragDepth = 0;

const selectedModel = ref("");
const reasoningEffort = ref("");
const sortDescending = ref(true);
const viewMode = ref<"grid" | "list">("grid");
const scope = ref<ProjectScope>("all");
const projectItemsViewportRef = ref<HTMLElement>();
const projectListSettling = ref(false);
let projectHeightTimer = 0;
let projectSettleTimer = 0;

function clearProjectHeightTransition() {
  if (projectHeightTimer) {
    window.clearTimeout(projectHeightTimer);
    projectHeightTimer = 0;
  }
  const el = projectItemsViewportRef.value;
  if (!el) return;
  el.classList.remove("animatingHeight");
  el.style.height = "";
}

function onProjectHeightEnd(event: TransitionEvent) {
  if (event.target !== event.currentTarget || event.propertyName !== "height") return;
  clearProjectHeightTransition();
}

watch([scope, viewMode, sortDescending], () => {
  const el = projectItemsViewportRef.value;
  if (!el || activeView.value !== "projects" || prefersReducedMotion()) return;
  const fromHeight = el.getBoundingClientRect().height;
  if (projectHeightTimer) {
    window.clearTimeout(projectHeightTimer);
    projectHeightTimer = 0;
  }
  if (projectSettleTimer) {
    window.clearTimeout(projectSettleTimer);
    projectSettleTimer = 0;
  }
  el.classList.remove("animatingHeight");
  el.style.height = `${fromHeight}px`;
  projectListSettling.value = false;

  void nextTick(() => {
    const target = projectItemsViewportRef.value;
    if (!target) return;
    target.style.height = "auto";
    const toHeight = target.getBoundingClientRect().height;
    if (Math.abs(toHeight - fromHeight) > 1) {
      target.style.height = `${fromHeight}px`;
      void target.offsetHeight;
      target.classList.add("animatingHeight");
      target.style.height = `${toHeight}px`;
      projectHeightTimer = window.setTimeout(clearProjectHeightTransition, 360);
    } else {
      target.style.height = "";
    }
    projectListSettling.value = true;
    projectSettleTimer = window.setTimeout(() => {
      projectListSettling.value = false;
      projectSettleTimer = 0;
    }, 200);
  });
}, { flush: "pre" });

const isDarkTheme = computed(() => {
  if (uiSettings.value.theme === "dark") return true;
  if (uiSettings.value.theme === "light") return false;
  return typeof window !== "undefined" && window.matchMedia("(prefers-color-scheme: dark)").matches;
});

const sidebarNavOptions = computed<SpringSegmentOption[]>(() => [
  { value: "home", label: "首页", icon: IconHome },
  { value: "projects", label: "项目", icon: IconFolder, badge: projectList.value.length || undefined },
  { value: "library", label: "素材库", icon: IconPhoto },
]);

const pageCrumb = computed(() => {
  if (activeView.value === "home") return "首页 · 创意与最近项目";
  if (activeView.value === "projects") return "项目 · 全部与协作项目";
  return "素材 · 个人素材库";
});

const scopeTabOptions: SpringSegmentOption[] = [
  { value: "all", label: "全部" },
  { value: "owned", label: "我拥有的" },
  { value: "shared", label: "共享给我的" },
];

const viewModeOptions: SpringSegmentOption[] = [
  { value: "grid", ariaLabel: "网格视图", title: "网格视图", icon: IconLayoutGrid },
  { value: "list", ariaLabel: "列表视图", title: "列表视图", icon: IconList },
];

const roleLabels: Record<ProjectRole, string> = { owner: "所有者", manager: "项目管理员", editor: "编辑者" };

const placeholderPhrases = [
  "把这段文字拆解成连贯的分镜画面…",
  "描述你想创作的内容，让灵感从这里开始…",
  "把一个故事灵感，变成一段精彩的短片…",
  "为你的主角设计独特的外形和性格…",
  "创作一段雨夜街头的电影感镜头…",
  "为一场奇幻冒险生成场景和角色…",
  "为你的画面配上一段合适的音乐…",
  "写一段温暖的旁白，讲述这个故事…",
  "设计一支富有想象力的产品宣传片…",
  "从一句话开始，搭建你的创作工作流…",
];
const promptPlaceholder = ref(placeholderPhrases[0]!);

const creationTemplates = [
  { title: "短剧分镜", description: "从小说章节拆解为分镜脚本与画面", icon: IconMovie, prompt: "把这段故事拆成 6 个连贯分镜，补充景别、运镜、画面描述与时长。" },
  { title: "角色设定", description: "生成三视图，锁定全剧一致形象", icon: IconUsers, prompt: "为故事主角生成角色设定与三视图，保持后续所有镜头中的形象一致。" },
  { title: "产品宣传片", description: "一句话生成 30 秒产品短片", icon: IconVideo, prompt: "创作一支 30 秒产品宣传片，拆成 5 个镜头，风格简洁、现代、有质感。" },
];

const wireframePatterns: ("text" | "image" | "video" | "audio")[][] = [
  ["text", "image", "video"],
  ["text", "image", "audio"],
  ["image", "video", "audio"],
  ["text", "video", "audio"],
];

function wireframeKinds(index: number) {
  return wireframePatterns[index % wireframePatterns.length]!;
}

const sortedProjects = computed(() =>
  [...projectList.value].sort((left, right) => right.lastOpenedAt - left.lastOpenedAt),
);

// 首页展示最近打开的 3 个项目（与“+ 新建项目”组成首屏 1 行 4 卡，完整列表见「项目」视图）。
const recentProjects = computed(() => sortedProjects.value.slice(0, 3));

const filteredProjects = computed(() => {
  const userId = currentUser.value?.id;
  const list = projectList.value.filter(project =>
    scope.value === "all" || (scope.value === "owned" ? project.ownerUserId === userId : project.ownerUserId !== userId),
  );
  return list.sort((left, right) =>
    sortDescending.value ? right.lastOpenedAt - left.lastOpenedAt : left.lastOpenedAt - right.lastOpenedAt,
  );
});

function drawDotWatermark() {
  const canvas = watermarkCanvas.value;
  if (!canvas) return;
  const ctx = canvas.getContext("2d");
  if (!ctx) return;
  const w = canvas.width;
  const h = canvas.height;
  ctx.clearRect(0, 0, w, h);

  const off = document.createElement("canvas");
  off.width = w;
  off.height = h;
  const octx = off.getContext("2d");
  if (!octx) return;
  octx.save();
  octx.translate(w * 0.56, h * 0.56);
  octx.rotate(-0.18);
  octx.fillStyle = "#fff";
  octx.save();
  octx.rotate(-0.18);
  octx.beginPath();
  octx.roundRect(-140, -142, 280, 40, 10);
  octx.fill();
  octx.restore();
  octx.beginPath();
  octx.roundRect(-140, -84, 280, 200, 18);
  octx.fill();
  octx.globalCompositeOperation = "destination-out";
  octx.beginPath();
  octx.roundRect(-100, -40, 200, 120, 10);
  octx.fill();
  octx.restore();

  const pixels = octx.getImageData(0, 0, w, h).data;
  const dark = isDarkTheme.value;
  const step = 10;
  for (let y = 0; y < h; y += step) {
    for (let x = 0; x < w; x += step) {
      const alpha = pixels[(y * w + x) * 4 + 3] ?? 0;
      if (alpha > 40) {
        const dx = (x - w * 0.55) / (w * 0.55);
        const dy = (y - h * 0.55) / (h * 0.55);
        const fade = Math.max(0.18, 1 - Math.hypot(dx, dy) * 0.82);
        ctx.fillStyle = dark
          ? `rgba(210, 224, 255, ${(fade * 0.13).toFixed(3)})`
          : `rgba(20, 35, 65, ${(fade * 0.11).toFixed(3)})`;
        ctx.beginPath();
        ctx.arc(x, y, 1.35, 0, Math.PI * 2);
        ctx.fill();
      }
    }
  }
}

watch(isDarkTheme, () => { void nextTick(drawDotWatermark); });

function toggleTheme(event: MouseEvent) {
  const nextTheme = isDarkTheme.value ? "light" : "dark";
  const x = event.clientX || window.innerWidth / 2;
  const y = event.clientY || window.innerHeight / 2;
  const root = document.documentElement;
  root.style.setProperty("--themeX", `${x}px`);
  root.style.setProperty("--themeY", `${y}px`);
  root.style.setProperty("--themeR", `${Math.hypot(Math.max(x, window.innerWidth - x), Math.max(y, window.innerHeight - y))}px`);
  if (!document.startViewTransition || window.matchMedia("(prefers-reduced-motion: reduce)").matches) {
    updateUiSettings({ theme: nextTheme });
    return;
  }
  document.startViewTransition(async () => {
    updateUiSettings({ theme: nextTheme });
    await nextTick();
  });
}

onMounted(() => {
  drawDotWatermark();
  void workspaceStore.loadProjects().catch(error => ElMessage.error(axios.isAxiosError<{ message?: string }>(error)
    ? error.response?.data?.message || "读取项目列表失败" : "读取项目列表失败"));
  window.addEventListener("dragend", clearAttachmentDrag, true);
  window.addEventListener("drop", clearAttachmentDrag, true);
  window.addEventListener("blur", clearAttachmentDrag);
  const reduceMotion = window.matchMedia("(prefers-reduced-motion: reduce)").matches;
  let phraseIndex = 0;
  watch(() => !!prompt.value, (hasInput, _previous, onCleanup) => {
    if (reduceMotion) {
      promptPlaceholder.value = placeholderPhrases[0]!;
      return;
    }
    if (hasInput) return;
    const segmenter = new Intl.Segmenter("zh-CN", { granularity: "grapheme" });
    const phrases = placeholderPhrases.map(phrase => [...segmenter.segment(phrase)].map(part => part.segment));
    let characterCount = 0;
    let deleting = false;
    let timer: ReturnType<typeof setTimeout>;
    promptPlaceholder.value = "";

    function typePlaceholder() {
      const phrase = phrases[phraseIndex]!;
      characterCount += deleting ? -1 : 1;
      promptPlaceholder.value = phrase.slice(0, characterCount).join("");
      let delay = deleting ? 35 : 85;
      if (characterCount === phrase.length) {
        deleting = true;
        delay = 1800;
      } else if (characterCount === 0) {
        deleting = false;
        phraseIndex = (phraseIndex + 1) % placeholderPhrases.length;
        delay = 300;
      }
      timer = setTimeout(typePlaceholder, delay);
    }

    timer = setTimeout(typePlaceholder, 300);
    onCleanup(() => clearTimeout(timer));
  }, { immediate: true });
});

onUnmounted(() => {
  clearProjectHeightTransition();
  if (projectSettleTimer) {
    window.clearTimeout(projectSettleTimer);
    projectSettleTimer = 0;
  }
  window.removeEventListener("dragend", clearAttachmentDrag, true);
  window.removeEventListener("drop", clearAttachmentDrag, true);
  window.removeEventListener("blur", clearAttachmentDrag);
});

watch([creating, opening], ([isCreating, isOpening]) => {
  if (isCreating || isOpening) clearAttachmentDrag();
}, { flush: "sync" });

function openSettings(panel = "") {
  settingsPanel.value = panel;
  settingsVisible.value = true;
}

function leaveAfterLogout() {
  void router.replace("/login");
}

function formatOpened(time: number) {
  return time ? new Date(time).toLocaleString("zh-CN", { hour12: false }) : "尚未打开";
}

function openMembers(project: Project) {
  membersProject.value = project;
  membersVisible.value = true;
}

async function onMemberLeft() {
  membersProject.value = null;
  await refreshProjects();
}

async function refreshProjects() {
  await workspaceStore.loadProjects().catch(() => undefined);
  const current = workspaceStore.projectList.find(item => item.id === membersProject.value?.id);
  if (current) membersProject.value = current;
}

function applyTemplate(value: string) {
  prompt.value = value;
  void nextTick(() => {
    promptInput.value?.focus();
    const card = promptCardRef.value;
    if (card && !window.matchMedia("(prefers-reduced-motion: reduce)").matches) {
      card.classList.remove("promptPulse");
      void card.offsetWidth;
      card.classList.add("promptPulse");
    }
  });
}

function pasteAttachments(event: ClipboardEvent) {
  if (creating.value || opening.value) return;
  try {
    const files = Array.from(event.clipboardData?.files ?? []);
    if (!files.length) {
      const file = createPastedTextFile(event.clipboardData?.getData("text/plain") ?? "");
      if (file) files.push(file);
    }
    if (!files.length) return;
    event.preventDefault();
    event.stopImmediatePropagation();
    addAttachments(files);
  } catch (error) {
    event.preventDefault();
    event.stopImmediatePropagation();
    ElMessage.error(error instanceof Error ? error.message : "添加附件失败，请重试");
  }
}

function selectAttachments(event: Event) {
  const input = event.target as HTMLInputElement;
  addAttachments(Array.from(input.files ?? []));
  input.value = "";
}

function clearAttachmentDrag() {
  attachmentDragDepth = 0;
  draggingAttachments.value = false;
}

function dragEnterAttachments(event: DragEvent) {
  if (!event.dataTransfer?.types.includes("Files")) return;
  event.preventDefault();
  event.stopPropagation();
  if (creating.value || opening.value) return clearAttachmentDrag();
  attachmentDragDepth++;
  draggingAttachments.value = true;
}

function dragOverAttachments(event: DragEvent) {
  if (!event.dataTransfer?.types.includes("Files")) return;
  event.preventDefault();
  event.stopPropagation();
  event.dataTransfer.dropEffect = creating.value || opening.value ? "none" : "copy";
  if (creating.value || opening.value) return clearAttachmentDrag();
  attachmentDragDepth = Math.max(1, attachmentDragDepth);
  draggingAttachments.value = true;
}

function dragLeaveAttachments(event: DragEvent) {
  if (!draggingAttachments.value) return;
  attachmentDragDepth = Math.max(0, attachmentDragDepth - 1);
  const target = event.currentTarget;
  if (!attachmentDragDepth || (target instanceof Node && event.relatedTarget instanceof Node && !target.contains(event.relatedTarget))) clearAttachmentDrag();
}

function dropAttachments(event: DragEvent) {
  if (!event.dataTransfer?.types.includes("Files")) return;
  event.preventDefault();
  event.stopPropagation();
  clearAttachmentDrag();
  addAttachments(Array.from(event.dataTransfer.files));
}

function addAttachments(files: File[]) {
  if (creating.value || opening.value) return;
  for (const file of files) {
    const readableMimeType = getReadableFileMimeType(file.name, file.type);
    const mimeType = readableMimeType ?? file.type.split(";")[0]!.trim().toLowerCase();
    if (!readableMimeType && !/^(image|video)\//.test(mimeType)) {
      ElMessage.warning("只支持图片、视频和受支持的文本或文档文件");
      continue;
    }
    if (!file.size || file.size > 100 * 1024 * 1024) {
      ElMessage.warning("附件不能为空且不能超过 100 MB");
      continue;
    }
    if (mimeType === "text/plain" && file.size > 400000) {
      ElMessage.warning("文本附件不能超过 400000 字节");
      continue;
    }
    if (promptAttachments.value.length >= 20) {
      ElMessage.warning("每条消息最多添加 20 个附件");
      break;
    }
    promptAttachments.value.push({ name: file.name, path: "", mimeType, file });
  }
}

async function restoreAttachment(index: number) {
  const attachment = promptAttachments.value[index];
  if (attachment?.mimeType !== "text/plain" || creating.value || opening.value) return;
  try {
    const text = await readTextAttachment(attachment);
    const currentIndex = promptAttachments.value.indexOf(attachment);
    if (currentIndex < 0 || creating.value || opening.value) return;
    prompt.value += `${prompt.value ? "\n" : ""}${text}`;
    promptAttachments.value.splice(currentIndex, 1);
    await nextTick();
    promptInput.value?.focus();
    promptInput.value?.setSelectionRange(prompt.value.length, prompt.value.length);
  } catch (error) {
    ElMessage.error(error instanceof Error ? error.message : "取回文本失败，请重试");
  }
}

async function openProject(project: Project) {
  if (creating.value || opening.value) return;
  opening.value = true;
  try {
    await workspaceStore.openProject(project.id);
    await router.push("/workspace");
  } catch (err) {
    ElMessage.error(axios.isAxiosError<{ message?: string }>(err)
      ? err.response?.data.message || "无法打开项目，请重试"
      : err instanceof Error ? err.message : "无法打开项目，请重试");
  } finally { opening.value = false; }
}

async function renameProject(project: Project) {
  const result = await ElMessageBox.prompt("请输入新的项目名称", "重命名项目", {
    inputValue: project.name, confirmButtonText: "保存", cancelButtonText: "取消",
    inputValidator: value => !!value?.trim() || "项目名称不能为空",
  }).catch(() => null);
  if (!result) return;
  try { await workspaceStore.renameProject(project.id, result.value); }
  catch (err) {
    ElMessage.error(axios.isAxiosError<{ message?: string }>(err)
      ? err.response?.data?.message || "重命名失败，请重试" : "重命名失败，请重试");
  }
}

async function removeProject(project: Project) {
  const confirmed = await ElMessageBox.confirm(`将永久删除服务器上的项目目录「${project.name}」及其中的全部画布、素材与所有成员的项目数据，且不可恢复。`, "删除项目", {
    confirmButtonText: "确认删除", cancelButtonText: "取消", type: "warning",
  }).then(() => true).catch(() => false);
  if (!confirmed) return;
  try {
    await workspaceStore.removeProject(project.id);
    await workspaceStore.loadProjects();
  } catch (err) {
    ElMessage.error(axios.isAxiosError<{ message?: string }>(err)
      ? err.response?.data?.message || "删除项目失败，请重试" : err instanceof Error ? err.message : "删除项目失败，请重试");
  }
}

async function createProject(fromPrompt = true) {
  if (creating.value || opening.value) return;
  // 项目目录由服务端在 data/workspaces 下创建，用户只提供项目名称。
  const input = await ElMessageBox.prompt("项目会创建在服务器工作区，画布和素材都保存在其中。", "新建项目", {
    inputValue: prompt.value.trim().split("\n")[0]?.slice(0, 24) ?? "",
    confirmButtonText: "创建", cancelButtonText: "取消",
    inputValidator: value => {
      const name = value?.trim();
      return (!!name && name.length <= 56) || "请输入 1..56 个字符的项目名称";
    },
  }).catch(() => null);
  if (!input) return;
  creating.value = true;
  const message = { prompt: prompt.value, attachments: promptAttachments.value.map(item => ({ ...item })), model: selectedModel.value, reasoningEffort: reasoningEffort.value };
  let files: ReturnType<typeof useWorkspaceFiles> | undefined;
  const createdPaths: string[] = [];
  let projectReady = false;
  try {
    const created = await workspaceStore.createProject(input.value.trim());
    const projectId = created.id;
    const directory = created.directory;
    files = useWorkspaceFiles(projectId);
    await files.writeJson("画布1.json", { toonflowCanvas: true, nodes: [], edges: [], viewport: { x: 0, y: 0, zoom: 1 } }, true);
    createdPaths.push("画布1.json");
    if (fromPrompt && message.attachments.some(item => item.file)) {
      for (const path of ["assets", "assets/chat"]) {
        await files.mkdir(path);
        createdPaths.push(path);
      }
      for (const attachment of message.attachments) {
        if (!attachment.file) continue;
        const extension = attachment.name.match(/\.[a-zA-Z0-9]{1,10}$/)?.[0].toLowerCase() ?? "";
        const path = `assets/chat/${v4()}${extension}`;
        await files.write(path, attachment.file, true);
        createdPaths.push(path);
        attachment.path = path;
        attachment.file = undefined;
      }
    }
    await workspaceStore.openProject(projectId);
    projectReady = true;
    if (fromPrompt && (message.prompt.trim() || message.attachments.length)) {
      workspaceStore.pendingAgentMessage = { projectId, directory, ...message };
    }
    await router.push("/workspace");
  } catch (err) {
    const rollbackErrors: string[] = [];
    // 只回滚本次独占创建的文件与空目录，不递归删除服务端已建好的项目目录。
    if (files && !projectReady) for (const path of createdPaths.reverse()) {
      try { await files.remove(path); }
      catch { rollbackErrors.push(path); }
    }
    const errorMessage = axios.isAxiosError<{ message?: string }>(err)
      ? err.response?.data?.message || "创建项目失败，请重试"
      : err instanceof Error ? err.message : "创建项目失败，请重试";
    ElMessage.error(rollbackErrors.length ? `${errorMessage}；部分新建文件未清理，请检查：${rollbackErrors.join("、")}` : errorMessage);
  } finally {
    creating.value = false;
  }
}
</script>

<style lang="scss" scoped>
.home {
  --sidebarWidth: 224px;
  position: relative;
  isolation: isolate;
  display: flex;
  height: 100dvh;
  width: 100%;
  overflow: hidden;
  background: var(--tf-bg);
  color: var(--tf-text);

  &.sidebarCollapsed {
    --sidebarWidth: 68px;
  }

  .ambientStage {
    position: fixed;
    inset: 0;
    z-index: -1;
    pointer-events: none;
    overflow: hidden;
    background:
      radial-gradient(900px 480px at 60% -10%, var(--tf-ambient-1), transparent 72%),
      radial-gradient(640px 420px at 22% 76%, var(--tf-ambient-2), transparent 72%),
      radial-gradient(720px 480px at 88% 24%, var(--tf-ambient-3), transparent 74%),
      var(--tf-bg);

    .ambientDots {
      position: absolute;
      inset: 0;
      background-image: radial-gradient(var(--tf-dot-color) 1px, transparent 1px);
      background-size: 24px 24px;
      mask-image: radial-gradient(96% 88% at 56% 42%, #000 0%, rgba(0, 0, 0, 0.45) 60%, transparent 100%);
      -webkit-mask-image: radial-gradient(96% 88% at 56% 42%, #000 0%, rgba(0, 0, 0, 0.45) 60%, transparent 100%);
    }

    .watermarkCanvas {
      position: absolute;
      right: -20px;
      bottom: 4%;
      width: 560px;
      height: 560px;
      opacity: 0.72;
    }

    .homePointerGlow {
      z-index: 1;
    }
  }

  .glassSurface {
    background: var(--tf-glass-card);
    backdrop-filter: var(--tf-blur-card);
    -webkit-backdrop-filter: var(--tf-blur-card);
    border: 1px solid var(--tf-line);
    box-shadow:
      inset 0 1px 0 var(--tf-specular-top),
      inset 0 0 0 1px var(--tf-specular-ring),
      var(--tf-shadow-card);
  }

  .homeSidebar {
    position: relative;
    z-index: 20;
    display: flex;
    flex-direction: column;
    flex: 0 0 var(--sidebarWidth);
    width: var(--sidebarWidth);
    height: 100%;
    padding: 14px 12px;
    background: var(--tf-sidebar-bg);
    backdrop-filter: var(--tf-blur-bar);
    -webkit-backdrop-filter: var(--tf-blur-bar);
    border-right: 1px solid var(--tf-line-soft);
    transition:
      width var(--tf-dur-layout) var(--tf-ease-layout),
      flex-basis var(--tf-dur-layout) var(--tf-ease-layout),
      padding var(--tf-dur-layout) var(--tf-ease-layout);

    .sidebarHeader {
      display: flex;
      align-items: center;
      justify-content: space-between;
      height: 40px;
      padding: 0 4px 0 8px;
      margin-bottom: 14px;
    }

    .brand {
      display: inline-flex;
      align-items: center;
      gap: 10px;
      font-size: 16.5px;
      font-weight: 600;
      letter-spacing: -0.025em;
      overflow: hidden;
      transition: gap var(--tf-dur-layout) var(--tf-ease-layout);
    }

    .brandMark {
      display: grid;
      place-items: center;
      flex: none;
      width: 28px;
      height: 28px;
      border-radius: calc(var(--ui-radius) - 2px);
      background: var(--tf-brand-gradient);
      border: 1px solid rgba(255, 255, 255, 0.16);
      box-shadow: inset 0 1px 0 rgba(255, 255, 255, 0.24), 0 4px 14px rgba(10, 20, 45, 0.36);
    }

    .brandLogo {
      width: 17px;
      height: 17px;
      display: block;
    }

    .brandWord {
      display: inline-block;
      flex: none;
      max-width: 88px;
      overflow: hidden;
      opacity: 1;
      white-space: nowrap;
      transition:
        max-width var(--tf-dur-layout) var(--tf-ease-layout),
        opacity var(--tf-dur-layout) var(--tf-ease-layout);
    }

    .sidebarToggleButton {
      display: grid;
      place-items: center;
      flex: 0 0 auto;
      width: 28px;
      height: 28px;
      padding: 0;
      border: 1px solid transparent;
      border-radius: var(--tf-r-chip);
      background: transparent;
      color: var(--tf-text-3);
      cursor: pointer;
      overflow: hidden;
      transition:
        background-color var(--tf-dur-fast) ease,
        border-color var(--tf-dur-fast) ease,
        color var(--tf-dur-fast) ease,
        width var(--tf-dur-layout) var(--tf-ease-layout),
        opacity var(--tf-dur-fast) var(--tf-ease-layout),
        border-width var(--tf-dur-layout) var(--tf-ease-layout);

      &:hover {
        border-color: var(--tf-line-soft);
        background: var(--tf-glass-pill-track);
        color: var(--tf-text);
      }

      &:focus-visible {
        outline: 2px solid var(--tf-accent);
        outline-offset: 2px;
      }
    }

    .sidebarNav {
      display: flex;
      flex-direction: column;
      gap: 4px;
    }

    .sidebarActionItem {
      display: flex;
      align-items: center;
      justify-content: flex-start;
      gap: 10px;
      width: 100%;
      height: 38px;
      padding: 0 7px;
      border: 1px solid transparent;
      border-radius: var(--tf-r-control);
      background: transparent;
      color: var(--tf-text-2);
      font: inherit;
      font-size: 13px;
      font-weight: 500;
      text-align: left;
      white-space: nowrap;
      overflow: hidden;
      cursor: pointer;
      transition:
        background-color var(--tf-dur-fast) ease,
        border-color var(--tf-dur-fast) ease,
        color var(--tf-dur-fast) ease,
        gap var(--tf-dur-layout) var(--tf-ease-layout);

      .navIconSlot {
        display: inline-grid;
        place-items: center;
        flex: 0 0 28px;
        width: 28px;
        height: 28px;
        transition: transform var(--tf-dur-spring) var(--tf-ease-bouncy);
      }

      .navLabel {
        display: inline-block;
        min-width: 0;
        max-width: 120px;
        overflow: hidden;
        opacity: 1;
        transition:
          max-width var(--tf-dur-layout) var(--tf-ease-layout),
          opacity var(--tf-dur-layout) var(--tf-ease-layout);
      }

      &:hover {
        border-color: var(--tf-line-soft);
        background: var(--tf-glass-pill-track);
        color: var(--tf-text);

        .navIconSlot {
          transform: scale(1.08);
        }
      }

      &:focus-visible {
        outline: 2px solid var(--tf-accent);
        outline-offset: 1px;
      }

    }

    .sidebarFooter {
      margin-top: auto;
      padding-top: 12px;
      border-top: 1px solid var(--tf-line-soft);
    }
  }

  &.sidebarCollapsed .homeSidebar {
    padding: 14px 11px 14px 12px;

    .brand {
      gap: 0;
    }

    .brandWord {
      max-width: 0;
      opacity: 0;
    }

    .sidebarToggleButton {
      width: 0;
      border-width: 0;
      opacity: 0;
      pointer-events: none;
    }

    .sidebarActionItem {
      gap: 0;

      .navLabel {
        max-width: 0;
        opacity: 0;
      }
    }
  }

  .mainColumn {
    flex: 1;
    min-width: 0;
    height: 100%;
    display: flex;
    flex-direction: column;
    overflow: hidden;

    .utilityBar {
      flex: 0 0 54px;
      height: 54px;
      padding: 0 28px;
      display: flex;
      align-items: center;
      justify-content: space-between;
      gap: 14px;
      border-bottom: 1px solid var(--tf-line-soft);
      background: color-mix(in srgb, var(--tf-glass-bar) 72%, transparent);
      backdrop-filter: var(--tf-blur-bar);
      -webkit-backdrop-filter: var(--tf-blur-bar);

      .utilityLeft,
      .utilityRight {
        display: flex;
        align-items: center;
        gap: 10px;
      }

      .sidebarExpandSlot {
        display: inline-flex;
        align-items: center;
        flex: none;
        box-sizing: border-box;
        width: 0;
        padding: 6px 0;
        margin: -6px -10px -6px 0;
        opacity: 0;
        overflow: hidden;
        pointer-events: none;
        transition:
          width var(--tf-dur-layout) var(--tf-ease-layout),
          padding var(--tf-dur-layout) var(--tf-ease-layout),
          margin var(--tf-dur-layout) var(--tf-ease-layout),
          opacity var(--tf-dur-fast) var(--tf-ease-layout);

        &.open {
          width: 46px;
          padding: 6px;
          margin: -6px;
          opacity: 1;
          pointer-events: auto;
        }
      }

      .pageCrumb {
        color: var(--tf-text-2);
        font-size: 13px;
        font-weight: 500;
      }
    }

    .stageScroll {
      flex: 1;
      overflow-y: auto;
      padding: 36px 40px 56px;

      .viewEnter {
        animation: viewEnter var(--tf-dur-fast) var(--tf-ease-standard) both;
      }
    }
  }

  .homeCanvas {
    max-width: clamp(860px, 46vw + 120px, 1080px);
    margin: 0 auto;
  }

  .projectsCanvas {
    max-width: clamp(1040px, 54vw + 120px, 1340px);
    margin: 0 auto;
  }

  .libraryCanvas {
    width: 100%;
    max-width: clamp(1080px, 60vw + 140px, 1420px);
    margin: 0 auto;
    padding-bottom: 32px;
  }

  .compactGreeting {
    display: flex;
    align-items: center;
    gap: 12px;
    margin-bottom: 18px;

    .greetingMark {
      display: grid;
      place-items: center;
      width: 32px;
      height: 32px;
      border-radius: var(--tf-r-control);
      background: var(--tf-brand-gradient);
      border: 1px solid rgba(255, 255, 255, 0.16);
      box-shadow: inset 0 1px 0 rgba(255, 255, 255, 0.24);
    }

    .greetingLogo {
      width: 19px;
      height: 19px;
      display: block;
    }

    h1 {
      margin: 0;
      font-size: 24px;
      font-weight: 600;
      letter-spacing: -0.025em;
    }
  }

  .promptCard {
    position: relative;
    padding: 14px 14px 12px;
    border: 1px solid var(--tf-line-strong);
    border-radius: var(--tf-r-dialog);
    background: var(--tf-glass-elevated);
    backdrop-filter: var(--tf-blur-popover);
    -webkit-backdrop-filter: var(--tf-blur-popover);
    box-shadow: inset 0 1px 0 var(--tf-specular-top), var(--tf-shadow-float);
    transition: border-color 220ms ease, box-shadow 300ms var(--tf-ease-standard);

    &:focus-within,
    &.draggingAttachments {
      border-color: color-mix(in srgb, var(--tf-accent) 76%, var(--tf-line-strong));
      box-shadow:
        inset 0 1px 0 var(--tf-specular-top),
        0 0 0 4px var(--tf-accent-soft),
        var(--tf-shadow-float);
    }

    &.promptPulse {
      animation: promptCardPulse 360ms var(--tf-ease-bouncy);
    }

    .attachmentDropOverlay {
      position: absolute;
      inset: 6px;
      z-index: 4;
      display: flex;
      flex-direction: column;
      align-items: center;
      justify-content: center;
      gap: 6px;
      border: 1.5px dashed var(--tf-accent);
      border-radius: calc(var(--tf-r-dialog) - 6px);
      background: color-mix(in srgb, var(--tf-glass-elevated) 92%, var(--tf-accent) 8%);
      backdrop-filter: var(--tf-blur-bar);
      -webkit-backdrop-filter: var(--tf-blur-bar);
      pointer-events: none;

      > svg { color: var(--tf-accent); }
      strong { font-size: 14px; font-weight: 600; }
      span { color: var(--tf-text-2); font-size: 12px; }
    }

    .promptAttachments {
      margin-bottom: 10px;
    }

    .promptTextarea {
      display: block;
      width: 100%;
      min-height: 82px;
      padding: 4px 6px;
      border: 0;
      outline: none;
      resize: none;
      background: transparent;
      color: var(--tf-text);
      font: inherit;
      font-size: 14.5px;
      line-height: 1.72;

      &::placeholder { color: var(--tf-text-3); }
      &:disabled { opacity: 0.6; cursor: wait; }
    }

    .composerFooter {
      display: flex;
      align-items: center;
      gap: 10px;
      margin-top: 8px;
      padding-top: 10px;
      border-top: 1px solid var(--tf-line-soft);

      .composerModeHint {
        display: inline-flex;
        align-items: center;
        gap: 6px;
        height: 30px;
        padding: 0 10px;
        border: 1px solid var(--tf-line-soft);
        border-radius: var(--tf-r-pill);
        background: var(--tf-glass-pill-track);
        color: var(--tf-text-3);
        font-size: 12px;
        white-space: nowrap;
      }

      .modelSelect {
        margin-left: auto;
      }
    }
  }

  .homeBlock {
    margin-top: 32px;

    .blockHeader {
      display: flex;
      align-items: center;
      justify-content: space-between;
      margin-bottom: 14px;

      h2 {
        margin: 0;
        font-size: 15px;
        font-weight: 600;
        letter-spacing: -0.01em;
      }
    }
  }

  .recentGrid {
    display: grid;
    grid-template-columns: repeat(4, minmax(0, 1fr));
    gap: 14px;
  }

  .recentEmptyGuide {
    grid-column: 2 / -1;
    display: flex;
    flex-direction: column;
    align-items: center;
    justify-content: center;
    gap: 8px;
    min-height: 186px;
    padding: 20px 24px;
    border-radius: var(--tf-r-panel);
    color: var(--tf-text-2);
    text-align: center;

    strong {
      color: var(--tf-text);
      font-size: 13.5px;
      font-weight: 500;
    }

    span {
      color: var(--tf-text-3);
      font-size: 12px;
      line-height: 1.6;
    }
  }

  .createProjectCard {
    display: flex;
    flex-direction: column;
    align-items: center;
    justify-content: center;
    gap: 10px;
    min-height: 186px;
    padding: 18px;
    border: 1px dashed var(--tf-line-strong);
    border-radius: var(--tf-r-panel);
    background: color-mix(in srgb, var(--tf-glass-card) 72%, transparent);
    backdrop-filter: var(--tf-blur-card);
    -webkit-backdrop-filter: var(--tf-blur-card);
    color: var(--tf-text);
    font: inherit;
    text-align: center;
    cursor: pointer;
    transition:
      border-color 200ms ease,
      background-color 200ms ease,
      box-shadow 260ms ease,
      transform var(--tf-dur-spring) var(--tf-ease-bouncy);

    .createPlusOrb {
      display: grid;
      place-items: center;
      width: 42px;
      height: 42px;
      border-radius: 50%;
      background: linear-gradient(180deg, color-mix(in srgb, var(--tf-cta) 88%, #fff 12%) 0%, var(--tf-cta) 100%);
      color: var(--tf-cta-text);
      box-shadow: inset 0 1px 0 rgba(255, 255, 255, 0.36), var(--tf-shadow-cta);
      transition: transform 420ms var(--tf-ease-bouncy), box-shadow 260ms ease;
    }

    strong {
      font-size: 13.5px;
      font-weight: 500;
    }

    span {
      color: var(--tf-text-3);
      font-size: 11.5px;
    }

    &:hover:not(:disabled) {
      transform: translateY(-2px);
      border-color: color-mix(in srgb, var(--tf-accent) 70%, var(--tf-line-strong));
      background: var(--tf-glass-card-hover);
      box-shadow: inset 0 1px 0 var(--tf-specular-top), var(--tf-shadow-float);

      .createPlusOrb {
        transform: scale(1.12) rotate(90deg);
        box-shadow: inset 0 1px 0 rgba(255, 255, 255, 0.44), 0 12px 28px var(--tf-accent-glow);
      }
    }

    &:active:not(:disabled) {
      transform: scale(0.96);
    }

    &:focus-visible {
      outline: 2px solid var(--tf-accent);
      outline-offset: 2px;
    }

    &:disabled {
      opacity: 0.55;
      cursor: wait;
    }
  }

  .projectCard {
    position: relative;
    padding: 8px;
    border-radius: var(--tf-r-panel);
    transition: border-color 180ms ease, background-color 180ms ease, box-shadow 260ms ease;

    &:hover {
      border-color: var(--tf-line-strong);
      background: var(--tf-glass-card-hover);
      box-shadow: inset 0 1px 0 var(--tf-specular-top), var(--tf-shadow-float);
    }

    .projectEntry {
      display: flex;
      flex-direction: column;
      gap: 10px;
      width: 100%;
      padding: 0;
      border: 0;
      background: transparent;
      color: inherit;
      font: inherit;
      text-align: left;
      cursor: pointer;

      &:focus-visible {
        outline: 2px solid var(--tf-accent);
        outline-offset: 2px;
        border-radius: var(--tf-r-inner);
      }

      &:disabled {
        opacity: 0.6;
        cursor: wait;
      }
    }

    .projectTray {
      position: relative;
      display: grid;
      place-items: center;
      height: 100px;
      overflow: hidden;
      border: 1px solid var(--tf-line-soft);
      border-radius: var(--tf-r-inner);
      background: var(--tf-glass-inset);

      .trayGlow {
        position: absolute;
        inset: 0;
        background: radial-gradient(140px 80px at 50% 0%, rgba(255, 255, 255, 0.065), transparent 72%);
      }

      .trayWireframe {
        position: relative;
        z-index: 1;
        display: flex;
        align-items: center;
        opacity: 0.65;
        transition: transform 400ms var(--tf-ease-bouncy), opacity 220ms ease;
      }

      .wireCluster {
        display: inline-flex;
        align-items: center;
      }

      .wireNode {
        display: flex;
        flex-direction: column;
        justify-content: space-between;
        width: 30px;
        height: 22px;
        padding: 4px 5px;
        border: 1px solid var(--tf-line-strong);
        border-radius: 6px;
        background: var(--tf-glass-card);
        box-shadow: inset 0 1px 0 var(--tf-specular-top);

        &.tall {
          width: 38px;
          height: 28px;
        }
      }

      .wireDot {
        display: block;
        width: 4px;
        height: 4px;
        border-radius: 50%;

        &.type-text { background: var(--tf-type-text); }
        &.type-image { background: var(--tf-type-image); }
        &.type-video { background: var(--tf-type-video); }
        &.type-audio { background: var(--tf-type-audio); }
      }

      .wireBar {
        display: block;
        width: 70%;
        height: 2px;
        border-radius: 2px;
        background: var(--tf-line-strong);
      }

      .wireLink {
        display: inline-block;
        width: 11px;
        height: 1.5px;
        margin: 0 3px;
        border-radius: 2px;
        background: var(--tf-line-strong);
      }
    }

    &:hover .trayWireframe {
      opacity: 0.96;
      transform: scale(1.06);
    }

    .projectInfo {
      display: flex;
      flex-direction: column;
      min-width: 0;
      padding: 2px 6px 4px;
    }

    .projectName {
      overflow: hidden;
      font-size: 13px;
      font-weight: 500;
      text-overflow: ellipsis;
      white-space: nowrap;
    }

    .projectTags {
      display: flex;
      align-items: center;
      gap: 6px;
      margin-top: 6px;

      .roleBadge {
        display: inline-flex;
        align-items: center;
        height: 19px;
        padding: 0 7px;
        border: 1px solid var(--tf-line);
        border-radius: var(--tf-r-pill);
        background: var(--tf-glass-pill-track);
        color: var(--tf-text-2);
        font-size: 10.5px;
        white-space: nowrap;

        &.role-owner {
          border-color: color-mix(in srgb, var(--tf-accent) 36%, var(--tf-line));
          background: var(--tf-accent-soft);
          color: var(--tf-accent);
        }

        &.role-manager {
          border-color: color-mix(in srgb, var(--tf-type-text) 40%, var(--tf-line));
          color: var(--tf-type-text);
        }
      }

      .memberCount {
        display: inline-flex;
        align-items: center;
        gap: 3px;
        color: var(--tf-text-3);
        font-size: 11px;
        font-variant-numeric: tabular-nums;
      }
    }

    .projectTime {
      margin-top: 6px;
      overflow: hidden;
      color: var(--tf-text-3);
      font-size: 11px;
      font-variant-numeric: tabular-nums;
      text-overflow: ellipsis;
      white-space: nowrap;
    }

    .projectActions {
      position: absolute;
      top: 13px;
      right: 13px;
      display: inline-flex;
      gap: 2px;
      padding: 3px;
      border: 1px solid var(--tf-line-strong);
      border-radius: var(--tf-r-control);
      background: var(--tf-glass-elevated);
      backdrop-filter: var(--tf-blur-bar);
      -webkit-backdrop-filter: var(--tf-blur-bar);
      box-shadow: inset 0 1px 0 var(--tf-specular-top), var(--tf-shadow-pill);
      opacity: 0;
      transform: translateY(6px) scale(0.9);
      pointer-events: none;
      transition: opacity 180ms ease, transform 360ms var(--tf-ease-bouncy);

      .actionMini {
        display: grid;
        place-items: center;
        width: 26px;
        height: 26px;
        padding: 0;
        border: 0;
        border-radius: var(--tf-r-chip);
        background: transparent;
        color: var(--tf-text-2);
        cursor: pointer;
        transition: background-color 140ms ease, color 140ms ease;

        &:hover {
          background: var(--tf-glass-pill-active);
          color: var(--tf-text);
        }

        &.danger:hover {
          background: var(--tf-danger-soft);
          color: var(--tf-danger);
        }

        &:focus-visible {
          outline: 2px solid var(--tf-accent);
          outline-offset: 1px;
        }
      }
    }

    &:hover .projectActions,
    &:focus-within .projectActions {
      opacity: 1;
      transform: translateY(0) scale(1);
      pointer-events: auto;
    }
  }

  .templateGrid {
    display: grid;
    grid-template-columns: repeat(3, minmax(0, 1fr));
    gap: 14px;

    .templateCard {
      display: flex;
      flex-direction: column;
      justify-content: space-between;
      min-height: 120px;
      padding: 16px;
      border-radius: var(--tf-r-panel);
      color: var(--tf-text);
      font: inherit;
      text-align: left;
      cursor: pointer;
      transition:
        transform var(--tf-dur-spring) var(--tf-ease-bouncy),
        border-color 180ms ease,
        background-color 180ms ease,
        box-shadow 260ms ease;

      .templateTop {
        display: flex;
        align-items: center;
        justify-content: space-between;
      }

      .templateIconBox {
        display: grid;
        place-items: center;
        width: 38px;
        height: 38px;
        border: 1px solid var(--tf-line);
        border-radius: var(--tf-r-control);
        background: var(--tf-glass-inset);
        color: var(--tf-text);
        box-shadow: inset 0 1px 0 var(--tf-specular-top);
        transition: transform 400ms var(--tf-ease-bouncy), color 180ms ease, border-color 180ms ease;
      }

      .templateArrow {
        color: var(--tf-text-3);
        transition: transform 360ms var(--tf-ease-bouncy), color 180ms ease;
      }

      .templateInfo {
        display: flex;
        flex-direction: column;
        gap: 3px;
        margin-top: 14px;

        strong { font-size: 13.5px; font-weight: 500; }
        span { color: var(--tf-text-3); font-size: 11.5px; line-height: 1.5; }
      }

      &:hover:not(:disabled) {
        transform: translateY(-2px);
        border-color: var(--tf-line-strong);
        background: var(--tf-glass-card-hover);
        box-shadow: inset 0 1px 0 var(--tf-specular-top), var(--tf-shadow-float);

        .templateIconBox {
          transform: scale(1.08) rotate(-4deg);
          border-color: color-mix(in srgb, var(--tf-accent) 46%, var(--tf-line));
          color: var(--tf-accent);
        }

        .templateArrow {
          color: var(--tf-accent);
          transform: translate(3px, -3px);
        }
      }

      &:active:not(:disabled) {
        transform: scale(0.97);
      }

      &:focus-visible {
        outline: 2px solid var(--tf-accent);
        outline-offset: 2px;
      }

      &:disabled {
        opacity: 0.55;
        cursor: wait;
      }
    }
  }

  .projectList {
    .sectionHeader {
      display: flex;
      align-items: center;
      gap: 14px;
      padding-bottom: 16px;
      border-bottom: 1px solid var(--tf-line-soft);

      h2 {
        display: inline-flex;
        align-items: center;
        gap: 8px;
        margin: 0;
        font-size: 17px;
        font-weight: 600;
      }

      .countPill {
        padding: 1px 8px;
        border: 1px solid var(--tf-line-soft);
        border-radius: var(--tf-r-pill);
        background: var(--tf-glass-pill-track);
        color: var(--tf-text-2);
        font-size: 11px;
        font-weight: 500;
        font-variant-numeric: tabular-nums;
      }

      .projectTools {
        display: flex;
        align-items: center;
        gap: 8px;
        margin-left: auto;
      }
    }

    .projectItemsViewport {
      margin-top: 18px;

      &.animatingHeight {
        overflow: hidden;
        transition: height var(--tf-dur-base) var(--tf-ease-layout);
      }
    }

    .projectItems {
      display: grid;
      grid-template-columns: repeat(auto-fill, minmax(248px, 1fr));
      gap: 14px;

      &.settling {
        animation: projectItemsSettle var(--tf-dur-fast) var(--tf-ease-standard) both;
      }

      &.listView {
        grid-template-columns: 1fr;
        gap: 10px;

        .projectEntry {
          flex-direction: row;
          align-items: center;
          gap: 14px;
        }

        .projectTray {
          flex: 0 0 146px;
          height: 74px;
        }

        .projectInfo {
          flex: 1;
          flex-direction: row;
          align-items: center;
          gap: 16px;
          padding: 0 88px 0 0;
        }

        .projectTags {
          margin-top: 0;
        }

        .projectTime {
          margin-top: 0;
          margin-left: auto;
        }

        .projectActions {
          top: 50%;
          transform: translateY(calc(-50% + 4px)) scale(0.92);
        }

        .projectCard:hover .projectActions,
        .projectCard:focus-within .projectActions {
          transform: translateY(-50%) scale(1);
        }
      }
    }

    .emptyProjects {
      display: flex;
      flex-direction: column;
      align-items: center;
      gap: 8px;
      padding: 40px;
      border-style: dashed;
      border-radius: var(--tf-r-panel);
      color: var(--tf-text-3);

      strong { color: var(--tf-text-2); font-size: 13.5px; font-weight: 500; }
      span { font-size: 12px; }
    }
  }

  .homeFoot {
    display: flex;
    align-items: center;
    justify-content: center;
    gap: 7px;
    margin-top: 38px;
    color: var(--tf-text-3);
    font-size: 12px;
  }

  @media (max-width: 1100px) {
    .mainColumn .stageScroll {
      padding: 28px 24px 44px;
    }

    .recentGrid,
    .templateGrid {
      grid-template-columns: repeat(2, minmax(0, 1fr));
    }
  }
}

@keyframes promptCardPulse {
  0% { transform: scale(0.986); }
  55% { transform: scale(1.008); }
  100% { transform: scale(1); }
}

@keyframes projectItemsSettle {
  from { opacity: 0.28; }
  to { opacity: 1; }
}

@keyframes viewEnter {
  from { opacity: 0; transform: translateY(6px); }
  to { opacity: 1; transform: translateY(0); }
}
</style>
