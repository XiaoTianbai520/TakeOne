<!-- 可丢弃原型。在同一个素材库浮窗内切换网格、资产分组和大图选片，/workspace?variant=A/B/C。 -->
<template>
  <div v-if="visible" id="workspaceAssets" ref="surface" class="prototype" :class="{ moved: position }" :style="position" tabindex="-1"
    role="dialog" aria-label="素材库" @dragover.prevent @drop.prevent.stop="receive($event.dataTransfer?.files)"
    @pointerdown="dismissPopovers" @keydown.stop="keydown">
    <section class="catalog" :style="{ '--tile': size + 'px' }">
      <div class="row header" @pointerdown="startMove" @pointermove="moveWindow" @lostpointercapture="origin = undefined">
        <icon-grip-vertical class="grip" />
        <h2>素材库</h2>
        <springSegmented v-model="scope" :options="scopes" ariaLabel="素材归属" :iconSize="14" />
        <div class="grow"></div>
        <label class="search row"><icon-search /><input v-model="query" type="search" placeholder="搜索素材或标签" aria-label="搜索素材"></label>
        <liquidButton variant="primary" aria-label="上传素材" @click="upload = true">
          <template #icon><icon-upload :size="15" /></template>上传
        </liquidButton>
        <button aria-label="关闭素材库" title="关闭素材库 (Esc)" @click="closeLibrary"><icon-x /></button>
      </div>
      <div v-if="navOpen" class="navigation" @pointerdown.stop>
        <section v-for="part in menu" :key="part.title">
          <div v-if="part.title" class="row heading"><span class="grow">{{ part.title }}</span>
            <button v-if="part.title === '文件夹'" title="新建文件夹" @click="newFolder"><icon-plus /></button>
          </div>
          <button v-for="entry in part.entries" :key="entry.id" class="navItem" :class="{ selected: section === entry.id }" @click="browse(entry.id)">
            <component :is="entry.icon" /><span class="grow">{{ entry.label }}</span><small>{{ subset(entry.id).length }}</small>
          </button>
        </section>
      </div>
      <div class="row filters">
        <template v-if="batch">
          <span>已选 {{ picked.length }}</span>
          <button @click="picked = items.map(item => item.id)">全选</button>
          <button @click="favoriteSelected">收藏</button>
          <button @click="moving = true" :disabled="!picked.length">移动</button>
        </template>
        <template v-else>
          <button class="category" :aria-expanded="navOpen" aria-label="选择分类" @pointerdown.stop @click="infoOpen = false; navOpen = !navOpen">
            <span class="grow">{{ section.replace(/^\//, '') }}</span><small>{{ items.length }}</small><icon-chevron-down />
          </button>
          <span class="divider" />
          <button v-for="kind in kinds" :key="kind" :class="{ selected: filter === kind }" @click="filter = kind">{{ kind }}</button>
        </template>
        <template v-if="variant !== 'C'">
          <div class="grow"></div>
          <button :title="batch ? '退出多选' : '批量选择'" @click="batch = !batch; picked = []"><icon-x v-if="batch" /><icon-select-all v-else /></button>
          <input v-if="layout !== '列表'" v-model.number="size" aria-label="缩略图大小" type="range" min="108" max="260">
          <springSegmented v-model="layout" :options="views" compact ariaLabel="浏览方式" :iconSize="15" />
        </template>
      </div>
      <div v-if="!items.length" class="empty">
        <icon-inbox :size="36" /><b>暂无匹配素材</b>
        <small>试试其他关键词，或在分类菜单中选择「全部素材」</small>
      </div>
      <div v-else-if="variant === 'C' && current" class="screening">
        <div class="stage" draggable="true" @dragstart="drag($event, current)" @click="preview = true"><artwork :item="current" /></div>
        <div class="row">
          <button title="上一份" @click="step(-1)"><icon-chevron-left /></button>
          <b class="grow">{{ current.name }}</b>
          {{ items.indexOf(current) + 1 }} / {{ items.length }}
          <button title="下一份" @click="step(1)"><icon-chevron-right /></button>
        </div>
        <div class="strip row">
          <button v-for="item in items" :key="item.id" :title="item.name" :class="{ chosen: item === current }" @click="select(item)">
            <artwork :item="item" />
          </button>
        </div>
      </div>
      <div v-else class="scroll">
        <div v-for="group in bands" :key="group.name" class="band">
          <div v-if="group.name" class="row bandTitle">
            <artwork :item="group.rows[0]" /><b>{{ group.name }}</b><small>{{ group.rows.length }} 份素材</small>
            <div class="grow"></div><button @click="browse(group.name)">单独查看 <icon-chevron-right /></button>
          </div>
          <div class="items" :class="{ masonry: layout === '瀑布流', list: layout === '列表' }">
            <article v-for="item in group.rows" :key="item.id" class="tile"
              :class="{ chosen: batch ? picked.includes(item.id) : current === item }"
              :title="item.name + ' · 双击预览，拖入画布'" tabindex="0"
              :draggable="!batch" @dragstart="drag($event, item)" @click="select(item)" @keydown.enter.self="select(item)"
              @dblclick="!batch && (preview = true)">
              <artwork :item="item" class="cover" :style="{ '--ratio': item.pic != null && [0,2,5,8,11].includes(item.pic) ? '1' : '1.6' }">
                <span v-if="batch" class="check"><icon-check v-if="picked.includes(item.id)" /></span>
                <button v-else-if="variant === 'A'" class="star" :class="{ saved: item.star }" :title="'收藏 ' + item.name" @click.stop="item.star = !item.star"><icon-star /></button>
              </artwork>
              <div class="row caption">
                <component :is="mediaIcons[item.type]" /><span class="grow">{{ item.name }}</span>
                <small>{{ extension(item) }}</small>
              </div>
              <small v-if="layout === '列表'">{{ item.links.join(' · ') || '待整理' }}</small>
            </article>
          </div>
        </div>
      </div>
      <footer class="row">
        <button v-if="current && !batch" class="inspect" title="素材详情" @pointerdown.stop @click="navOpen = false; infoOpen = !infoOpen">
          <icon-info-circle /><span class="grow">{{ current.name }}</span>
        </button>
        <div class="grow"></div>
        <template v-if="current && !batch">
          <button title="预览" @click="preview = true"><icon-maximize /></button>
          <liquidButton v-if="current.raw" variant="primary" @click="current.raw = false; browse('全部素材')">选入项目素材库</liquidButton>
          <liquidButton v-else-if="scope === '个人'" variant="primary" @click="copyToProject(current)">复制到项目素材库</liquidButton>
          <liquidButton v-else variant="primary" :disabled="!ready" @click="insert(current)">
            <template #icon><icon-plus :size="16" /></template>加入画布
          </liquidButton>
        </template>
      </footer>
    </section>
    <section v-if="infoOpen && current" class="detail" aria-label="素材详情" @pointerdown.stop>
      <div class="row"><b class="grow">素材详情</b><button title="关闭详情" @click="infoOpen = false"><icon-x /></button></div>
      <artwork v-if="variant !== 'C'" class="hero" :item="current" />
      <div>
        <div class="row"><h3 class="grow">{{ current.name }}</h3>
          <button v-if="variant !== 'A'" :class="{ saved: current.star }" title="收藏素材" @click="current.star = !current.star"><icon-star /></button>
          <button title="编辑素材" @click="edit"><icon-pencil /></button>
        </div>
        <small>{{ extension(current) }}　{{ current.file ? Math.ceil(current.file.size / 1024) + ' KB' : '示例素材' }}</small>
      </div>
      <div class="row chips">
        <button v-for="tag in current.tags" :key="tag" @click="browse('全部素材'); query = tag">{{ tag }}</button>
        <small v-if="!current.tags.length">暂无标签</small>
      </div>
      <section><h4>关联资产</h4>
        <div class="row chips">
          <button v-for="link in current.links" :key="link" @click="browse(link)">
            <artwork :item="pool.find(m => m.links[0] === link) || current" />{{ link }}
          </button>
          <small v-if="!current.links.length">暂无关联</small>
        </div>
      </section>
      <section class="metadata"><h4>素材信息</h4>
        <p>文件夹 <span>{{ current.folder || '根目录' }}</span></p>
        <p>归属 <span>{{ scope === '个人' ? '仅自己可见' : projectName }}</span></p>
        <p v-if="current.source">来源 <span>{{ current.source }}</span></p>
        <p v-if="current.flow">工作流 <span>已勾选保留（演示）</span></p>
        <details v-if="!current.file && !current.source"><summary>生成参数</summary>{{ current.tags.join('，') }}，夏日校园，手绘动画质感。<p>种子　{{ 943051 + current.id }}</p></details>
      </section>
    </section>
    <div class="switcher row">
      <button title="上一版" @click="cycle(-1)"><icon-chevron-left /></button>
      <small>原型</small><b>{{ variant }}　{{ variants[variant] }}</b>
      <button title="下一版" @click="cycle(1)"><icon-chevron-right /></button>
      <button title="切换主题" @click="theme"><icon-sun v-if="uiSettings.theme === 'dark'" /><icon-moon v-else /></button>
    </div>
  </div>
  <input ref="fileInput" hidden type="file" multiple @change="choose">
  <input ref="folderInput" hidden type="file" multiple webkitdirectory @change="choose">
  <el-dialog v-model="saving" width="430px" title="保存到个人素材库" appendToBody>
    <div class="editor">
      <label>素材名称<input v-model="saveName"></label>
      <label v-if="outputs.length > 1">节点输出<select v-model="outputIndex">
        <option v-for="(opt,i) in outputs" :key="i" :value="i">{{ opt.label }}</option>
      </select></label>
      <label><input type="checkbox" checked disabled> 保留生成参数（如有）</label>
      <label><input v-model="keepFlow" type="checkbox"> 同时保存完整工作流（演示）</label>
    </div>
    <template #footer><liquidButton variant="primary" :disabled="!saveName.trim()" @click="saveNode">保存到个人素材库</liquidButton></template>
  </el-dialog>
  <el-dialog v-model="upload" width="460px" :title="'上传到' + scope + '素材库'" appendToBody @close="pending = []">
    <div class="uploadArea" @dragover.prevent @drop.prevent="receive($event.dataTransfer?.files)">
      <icon-cloud-upload :size="36" />
      <p>拖入文件，或粘贴剪贴板中的图片</p>
      <liquidButton @click="fileInput?.click()">选择文件</liquidButton>
      <liquidButton @click="folderInput?.click()">选择文件夹</liquidButton>
      <p>{{ pending.length ? '已选 ' + pending.length + ' 个文件' : '仅在本机演示，不保存到真实项目' }}</p>
    </div>
    <label><input v-model="autoLink" type="checkbox"> 根据文件名关联已有资产，其余放入待整理</label>
    <template #footer><liquidButton variant="primary" :disabled="!pending.length" @click="ingest()">确认导入</liquidButton></template>
  </el-dialog>
  <el-dialog v-model="preview" width="min(72vh,78vw)" :title="current?.name" appendToBody destroyOnClose>
    <artwork v-if="current" :item="current" class="large" play />
    <template #footer><liquidButton @click="step(-1)">上一份</liquidButton> <liquidButton @click="step(1)">下一份</liquidButton></template>
  </el-dialog>
  <el-dialog v-model="editing" title="编辑素材" width="420px" appendToBody>
    <div class="editor">
      <label>名称<input v-model="draft.name"></label>
      <label>标签<input v-model="draft.tags" placeholder="使用空格分隔"></label>
      <label>文件夹<select v-model="draft.folder"><option value="">根目录</option><option v-for="folder in folders" :key="folder">{{ folder }}</option></select></label>
      <b>关联资产</b>
      <div><label v-for="link in allLinks" :key="link"><input v-model="draft.links" type="checkbox" :value="link">{{ link }}</label></div>
    </div>
    <template #footer><liquidButton variant="primary" @click="saveEdit">保存</liquidButton></template>
  </el-dialog>
  <el-dialog v-model="moving" title="移动所选素材" width="360px" appendToBody>
    <div class="editor"><select v-model="destination"><option value="">根目录</option><option v-for="folder in folders" :key="folder">{{ folder }}</option></select></div>
    <template #footer><liquidButton variant="primary" @click="move">确认移动</liquidButton></template>
  </el-dialog>
</template>

<script setup lang="ts">
import { computed, ref, watch, nextTick, onMounted, onUnmounted, type Component } from "vue";
import { useRouter, useRoute } from "vue-router";
import { ElMessage, ElMessageBox } from "element-plus";
import { IconVideo, IconMusic, IconFileText, IconPhoto, IconLayoutGrid, IconLayoutBoard, IconList, IconUser, IconUsers, IconBox, IconMountain, IconPalette, IconStar, IconClock, IconInbox, IconFolder, IconStack2 } from "@tabler/icons-vue";
import { IconGripVertical, IconCheck, IconChevronLeft, IconChevronRight, IconCloudUpload, IconChevronDown, IconInfoCircle, IconMaximize, IconMoon, IconPencil, IconPlus, IconSearch, IconSelectAll, IconSun, IconUpload, IconX } from "@tabler/icons-vue";
import liquidButton from "@/components/ui/liquidButton.vue";
import springSegmented from "@/components/ui/springSegmented.vue";
import { uiSettings, updateUiSettings } from "@/stores/settings";
import type { NodeOutput } from "@/nodes/nodeCore/values";
import useWorkspaceFiles from "@/lib/workspaceFiles";
import artwork from "./artwork.vue";
import { samples, groups, asFile, type Material } from "./samples";

const props = defineProps<{ ready: boolean; projectName: string; activateCanvas: () => Promise<boolean> }>();
const visible = defineModel<boolean>("visible", { required: true });
const route = useRoute(), router = useRouter();
const variants = { A: "素材网格", B: "资产分组", C: "大图选片" };
const variant = computed(() => route.query.variant === "C" ? "C" : route.query.variant === "B" ? "B" : "A");
const scopes = [{ value: "项目", label: "项目", icon: IconUsers }, { value: "个人", label: "个人", icon: IconUser }];
const views = [IconLayoutGrid, IconLayoutBoard, IconList].map((icon, i) => ({ value: ["网格","瀑布流","列表"][i], icon, label: ["网格","瀑布流","列表"][i], title: ["网格","瀑布流","列表"][i] }));
const mediaIcons: Record<string, Component> = { 图片: IconPhoto, 视频: IconVideo, 音频: IconMusic, 文本: IconFileText };
const kinds = ["全部", ...Object.keys(mediaIcons)];
const scope = ref<string>(route.query.scope === "personal" ? "个人" : "项目");
const data = ref(samples()), selected = ref(0), recent = ref([0,1,2,4,6,19,20]);
const pool = computed(() => data.value.filter(m => m.scope === scope.value));
const section = ref("全部素材"), filter = ref("全部"), query = ref(""), layout = ref("网格"), size = ref(148);
const navOpen = ref(false), infoOpen = ref(false), preview = ref(false), upload = ref(false), editing = ref(false);
const surface = ref<HTMLElement>();
const position = ref<{ left: string; top: string }>();
let origin: { x: number; y: number } | undefined;
function startMove(e: PointerEvent) {
  if (e.button || !surface.value || !(e.target instanceof Element) || e.target.closest("button, label, [role=tablist]")) return;
  const box = surface.value.getBoundingClientRect();
  origin = { x: e.clientX - box.left, y: e.clientY - box.top };
  (e.currentTarget as HTMLElement).setPointerCapture(e.pointerId);
}
function moveWindow(e: PointerEvent) {
  if (!origin || !surface.value) return;
  const parent = surface.value.parentElement!.getBoundingClientRect();
  const x = Math.min(parent.width - surface.value.offsetWidth - 10, Math.max(10, e.clientX - origin.x - parent.left));
  const y = Math.min(parent.height - surface.value.offsetHeight - 82, Math.max(10, e.clientY - origin.y - parent.top));
  position.value = { left: x + "px", top: y + "px" };
}
function centerWindow() { position.value = undefined; }
function dismissPopovers() { navOpen.value = infoOpen.value = false; }
function closeLibrary() { visible.value = false; }
function outside(e: PointerEvent) {
  if (!visible.value || !(e.target instanceof Element) || e.target.closest("#workspaceAssets, .libraryButton, .el-overlay, .el-popper")) return;
  closeLibrary();
}
watch(surface, element => {
  if (element) element.focus({ preventScroll: true });
  else {
    dismissPopovers();
    origin = undefined;
    if (document.activeElement === document.body) document.querySelector<HTMLElement>(".libraryButton")?.focus({ preventScroll: true });
  }
}, { flush: "post" });
const allLinks = Object.values(groups).flat();
const batch = ref(false), picked = ref<number[]>([]), moving = ref(false), destination = ref("");
const added = ref<Record<string, string[]>>({ 个人: [], 项目: [] });
const folders = computed(() => [...new Set([...added.value[scope.value], ...pool.value.flatMap(m =>
  m.folder.split("/").map((_, i, parts) => parts.slice(0,i+1).join("/")))])].filter(Boolean).sort());
const menu = computed(() => [
  { title: "", entries: ["全部素材","最近使用","我的收藏","待整理","全部产物"].slice(0,scope.value === "个人" ? 4 : 5)
    .map((id,i) => ({ id, label: id, icon: [IconLayoutGrid,IconClock,IconStar,IconInbox,IconStack2][i] })) },
  { title: "创作资产", entries: Object.keys(groups).map((id,i) => ({ id, label: id, icon: [IconUsers,IconMountain,IconBox,IconPalette][i] })) },
  { title: "文件夹", entries: folders.value.map(label => ({ id: "/" + label, label, icon: IconFolder })) },
]);
function subset(id: string) {
  if (id === "全部产物") return pool.value.filter(m => !m.file && !m.source);
  const base = pool.value.filter(m => !m.raw);
  if (id === "最近使用") return recent.value.flatMap(key => base.filter(m => m.id === key));
  return base.filter(m => id === "全部素材" || (id === "我的收藏" && m.star) || (id === "待整理" && !m.links.length)
    || m.links.includes(id) || groups[id]?.some(g => m.links.includes(g))
    || (id.startsWith("/") && (m.folder === id.slice(1) || m.folder.startsWith(id.slice(1) + "/"))));
}
const items = computed(() => subset(section.value).filter(m => (filter.value === "全部" || filter.value === m.type)
  && [m.name, ...m.tags, ...m.links, m.folder].join(" ").toLowerCase().includes(query.value.trim().toLowerCase())));
const current = computed(() => items.value.find(m => m.id === selected.value) ?? items.value[0]);
const bands = computed(() => {
  if (variant.value !== "B") return [{ name: "", rows: items.value }];
  const names = new Set(items.value.flatMap(m => m.links.length ? m.links : ["待整理"]));
  return [...names].map(name => ({ name, rows: items.value.filter(m => m.links.includes(name) || (!m.links.length && name === "待整理")) }));
});
function theme() { updateUiSettings({ theme: uiSettings.value.theme === "dark" ? "light" : "dark" }); }
function extension(m: Material) { return m.file?.name.split(".").pop()?.toUpperCase() ?? (m.type === "视频" ? "WEBM" : m.type === "音频" ? "MP3" : m.text ? "TXT" : "PNG"); }
function browse(id: string) { dismissPopovers(); section.value = id; query.value = ""; filter.value = "全部"; batch.value = false; picked.value = []; }
watch(scope, () => {
  browse("全部素材");
  void router.replace({ query: { ...route.query, scope: scope.value === "个人" ? "personal" : undefined } });
}, { flush: "sync" });
watch([query,filter], () => picked.value = []);
watch([variant, visible], () => { batch.value = false; picked.value = []; });
function cycle(step: number) {
  const keys = Object.keys(variants);
  void router.replace({ query: { ...route.query, variant: keys[(keys.indexOf(variant.value) + step + 3) % 3] } });
}
function step(n: number) {
  const list = items.value;
  if (list.length) selected.value = list[(list.indexOf(current.value) + n + list.length) % list.length].id;
}
watch([current, variant], () => { if (variant.value === "C") document.querySelector(".prototype .strip .chosen")?.scrollIntoView({ block: "nearest", inline: "nearest" }); }, { flush: "post" });
function keydown(e: KeyboardEvent) {
  if (!visible.value || e.defaultPrevented || e.altKey || e.ctrlKey || e.metaKey || e.shiftKey || e.isComposing
    || document.querySelector(".el-overlay:not([style*='display: none']) [role=dialog]")
    || [preview,editing,upload,moving,saving].some(flag => flag.value)) return;
  if (e.key === "Escape") {
    e.preventDefault();
    if (navOpen.value || infoOpen.value) dismissPopovers();
    else if (batch.value) { batch.value = false; picked.value = []; }
    else closeLibrary();
    return;
  }
  if (e.target instanceof Element && e.target.closest("input, textarea, select, [contenteditable], [role=tablist], #agentPanel")) return;
  if (["ArrowLeft","ArrowRight"].includes(e.key)) { e.preventDefault(); cycle(e.key === "ArrowLeft" ? -1 : 1); }
}
function remember(m: Material) { recent.value = [m.id, ...recent.value.filter(i => i !== m.id)]; }
function select(m: Material) {
  if (batch.value) { picked.value = picked.value.includes(m.id) ? picked.value.filter(n => n !== m.id) : [...picked.value, m.id]; return; }
  selected.value = m.id;
  if (section.value !== "最近使用") remember(m);
}
function favoriteSelected() {
  picked.value.forEach(id => data.value[id].star = true);
  batch.value = false; picked.value = [];
}
function move() {
  picked.value.forEach(id => data.value[id].folder = destination.value);
  moving.value = false; browse(destination.value ? "/" + destination.value : "全部素材");
}
async function newFolder() {
  const result = await ElMessageBox.prompt("请输入文件夹名称", "新建虚拟文件夹", { inputPattern: /^[^/\\]+$/, inputErrorMessage: "名称不能为空或包含斜杠" }).catch(() => null);
  if (!result?.value.trim()) return;
  const name = result.value.trim();
  if (!folders.value.includes(name)) added.value[scope.value].push(name);
  browse("/" + name);
}
const draft = ref({ name: "", tags: "", links: [] as string[], folder: "" });
function edit() {
  const m = current.value;
  draft.value = { name: m.name, tags: m.tags.join(" "), links: [...m.links], folder: m.folder };
  editing.value = true;
}
function saveEdit() {
  const d = draft.value;
  if (!d.name.trim()) return;
  Object.assign(current.value, { ...d, name: d.name.trim(), tags: d.tags.split(/\s+/).filter(Boolean) });
  editing.value = false;
}
const pending = ref<File[]>([]), autoLink = ref(true);
const fileInput = ref<HTMLInputElement>(), folderInput = ref<HTMLInputElement>();
function receive(list?: FileList | null) {
  if (!list?.length) return;
  pending.value.push(...list);
  upload.value = true;
}
function choose(e: Event) { const input = e.target as HTMLInputElement; receive(input.files); input.value = ""; }
function paste(e: ClipboardEvent) {
  if ((!visible.value && !upload.value) || !e.clipboardData?.files.length || (e.target instanceof Element && e.target.closest("input,textarea,[contenteditable],#agentPanel"))) return;
  e.preventDefault(); receive(e.clipboardData.files);
}
async function ingest(fromCanvas = false) {
  const dest = scope.value, files = pending.value.splice(0), start = data.value.length;
  const parent = section.value.startsWith("/") ? section.value.slice(1) : "";
  upload.value = false;
  for (const file of files) {
    const name = file.name.replace(/\.[^.]+$/, "");
    const type = file.type.startsWith("image/") ? "图片" : file.type.startsWith("audio/") ? "音频" : file.type.startsWith("video/") ? "视频" : /\.(md|txt|json)$/i.test(file.name) ? "文本" : "";
    if (!type) continue;
    const folder = [parent, file.webkitRelativePath.split("/").slice(0,-1).join("/")].filter(Boolean).join("/");
    const text = type === "文本" ? await file.slice(0,2000).text() : undefined;
    const m = { id: data.value.length, scope: dest, file, name, type, folder, text, tags: [], url: URL.createObjectURL(file),
      source: fromCanvas ? "第三集 · 画布" : "本地导入", flow: fromCanvas && keepFlow.value,
      links: autoLink.value ? allLinks.filter(link => name.includes(link)) : [] };
    data.value.push(m); remember(m);
  }
  const count = data.value.length - start;
  if (!count) return ElMessage.warning("请选择图片、音频、视频或文本");
  browse("最近使用"); selected.value = start;
  visible.value = true;
  ElMessage.success("已导入 " + count + " 项，待整理 " + data.value.slice(start).filter(m => !m.links.length).length + " 项");
}
async function copyToProject(m: Material) {
  if (!await ElMessageBox.confirm("将「" + m.name + "」复制到《" + props.projectName + "》，项目成员可查看副本。", "复制个人素材", { confirmButtonText: "确认复制" }).then(() => true).catch(() => false)) return;
  const copy = { ...m, scope: "项目", source: "个人素材库", id: data.value.length, folder: "", links: [], tags: [...m.tags] };
  data.value.push(copy); scope.value = "项目"; selected.value = copy.id; remember(copy);
  return copy;
}
async function insert(item: Material, point?: MouseEvent) {
  if (!props.ready) return ElMessage.info("请等待画布加载");
  const m = item.scope === "个人" ? await copyToProject(item) : item;
  if (!m) return;
  const file = await asFile(m);
  if (!await props.activateCanvas()) return;
  closeLibrary(); await nextTick();
  const pane = document.querySelector<HTMLElement>(".canvasRuntime:not(.backgroundCanvas) .vue-flow__pane");
  if (!pane) return ElMessage.warning("请先打开画布");
  const box = pane.getBoundingClientRect();
  const count = document.querySelectorAll(".canvasRuntime:not(.backgroundCanvas) .vue-flow__node").length;
  const transfer = new DataTransfer();
  transfer.items.add(file);
  pane.dispatchEvent(new DragEvent("drop", { bubbles: true, cancelable: true, dataTransfer: transfer,
    clientX: point?.clientX ?? box.left + box.width * .48 - 80 + [0, -215, 215][count % 3],
    clientY: point?.clientY ?? box.top + box.height * .4 - 50 + Math.floor(count / 3) % 2 * 165 }));
  remember(m);
}
let dragging: Material | undefined;
function drag(e: DragEvent, m: Material) {
  if (!e.dataTransfer) return;
  requestAnimationFrame(() => { if (dragging) surface.value?.classList.add("dragging"); });
  dragging = m; e.dataTransfer.setData("application/x-takeone-prototype", String(m.id));
}
function onDrop(e: DragEvent) {
  if (!dragging || !(e.target instanceof Element) || !e.target.closest(".vue-flow__pane")) return;
  e.preventDefault(); e.stopPropagation();
  if (e.type === "drop") { const m = dragging; end(); void insert(m, e); }
}
const end = () => { dragging = undefined; surface.value?.classList.remove("dragging"); };
onMounted(() => {
  window.addEventListener("keydown", keydown); window.addEventListener("paste", paste, true);
  window.addEventListener("pointerdown", outside); window.addEventListener("resize", centerWindow);
  window.addEventListener("dragover", onDrop, true); window.addEventListener("drop", onDrop, true); window.addEventListener("dragend", end);
});
onUnmounted(() => {
  window.removeEventListener("keydown", keydown); window.removeEventListener("paste", paste, true);
  window.removeEventListener("pointerdown", outside); window.removeEventListener("resize", centerWindow);
  window.removeEventListener("dragover", onDrop, true); window.removeEventListener("drop", onDrop, true); window.removeEventListener("dragend", end);
  data.value.forEach(m => { if (m.url?.startsWith("blob:")) URL.revokeObjectURL(m.url); });
});
const workspace = useWorkspaceFiles();
const saving = ref(false), saveName = ref(""), keepFlow = ref(false), outputIndex = ref(0);
const outputs = ref<{ label: string; output: NodeOutput }[]>([]);
function openSave(label: string, options: typeof outputs.value) {
  saveName.value = label.replace(/\.(png|jpe?g|webp|mp4|webm|wav|mp3|txt)$/i, "");
  outputs.value = options; outputIndex.value = 0; keepFlow.value = false; saving.value = true;
}
async function saveNode() {
  const output = outputs.value[outputIndex.value]?.output;
  if (!output) return;
  const value = output.value;
  const media = typeof value === "object";
  const type = media ? value.mimeType : "text/plain";
  const bytes = media ? await workspace.read(value.url) : String(value);
  const suffix = media ? value.url.split(".").pop() : "txt";
  saving.value = false;
  scope.value = "个人"; browse("全部素材");
  pending.value = [new File([bytes], saveName.value.trim() + "." + suffix, { type })];
  await ingest(true);
}
defineExpose({ openSave });
</script>

<style scoped lang="scss" src="./prototype.scss"></style>
