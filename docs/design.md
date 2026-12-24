---
version: "4.0"
name: TakeOne-web-design-system
description: "TakeOne 桌面浏览器 AI 短剧创作工作台设计系统 v4.0：macOS 原生深色毛玻璃旗舰基调（双主题同构）、全出血无顶栏六大悬浮毛玻璃岛工作台、双场景资产库（紧凑左抽屉 + 双栏完整资产台）、黑白灰底色配单一高饱和苹果蓝主按钮与焦点高亮、严格嵌套圆角与分层物理动效体系，仅面向桌面浏览器（1280–2560px）。"
colors:
  bg: "#08090C"
  chrome: "rgba(14, 15, 20, 0.64)"
  panel: "rgba(26, 28, 35, 0.56)"
  panel-2: "rgba(28, 30, 38, 0.78)"
  panel-3: "rgba(34, 37, 46, 0.72)"
  inset: "rgba(0, 0, 0, 0.28)"
  canvas: "#090A0E"
  text: "#F2F4F8"
  text-secondary: "#9CA3B0"
  text-muted: "#646B78"
  text-message: "#D5D9DF"
  line: "rgba(255, 255, 255, 0.085)"
  line-soft: "rgba(255, 255, 255, 0.055)"
  line-strong: "rgba(255, 255, 255, 0.16)"
  accent: "#0A84FF"
  accent-soft: "rgba(10, 132, 255, 0.16)"
  cta: "#0A84FF"
  on-cta: "#FFFFFF"
  type-text: "#F0AE4A"
  type-image: "#F073AB"
  type-video: "#4FD194"
  type-audio: "#A794FF"
  success: "#4FD194"
  success-soft: "rgba(79, 209, 148, 0.14)"
  warning: "#F0AE4A"
  danger: "#FF453A"
  dot: "rgba(255, 255, 255, 0.072)"
  bubble: "#23262F"
  bubble-border: "#2C303B"
  pill-bg: "rgba(24, 26, 34, 0.76)"
  seg-active: "rgba(255, 255, 255, 0.125)"
  mini-node: "#2A2D38"
  glow: "rgba(10, 132, 255, 0.16)"
  scrim: "rgba(4, 6, 10, 0.55)"
  brand-gradient-start: "#2B3F6E"
  brand-gradient-end: "#16213C"
  brand-glyph: "#CFE0FF"
typography:
  hero:
    fontFamily: '"PingFang SC", "Microsoft YaHei", -apple-system, BlinkMacSystemFont, "Segoe UI", sans-serif'
    fontSize: 44px
    fontWeight: 600
    lineHeight: 1.2
    letterSpacing: -1px
  doc-h1:
    fontFamily: '"PingFang SC", "Microsoft YaHei", -apple-system, BlinkMacSystemFont, "Segoe UI", sans-serif'
    fontSize: 24px
    fontWeight: 600
    lineHeight: 1.35
    letterSpacing: -0.4px
  brand-word:
    fontFamily: '"PingFang SC", "Microsoft YaHei", -apple-system, BlinkMacSystemFont, "Segoe UI", sans-serif'
    fontSize: 19px
    fontWeight: 600
    lineHeight: 1.3
    letterSpacing: -0.3px
  dialog-title:
    fontFamily: '"PingFang SC", "Microsoft YaHei", -apple-system, BlinkMacSystemFont, "Segoe UI", sans-serif'
    fontSize: 17px
    fontWeight: 600
    lineHeight: 1.4
    letterSpacing: 0
  section-title:
    fontFamily: '"PingFang SC", "Microsoft YaHei", -apple-system, BlinkMacSystemFont, "Segoe UI", sans-serif'
    fontSize: 16px
    fontWeight: 600
    lineHeight: 1.5
    letterSpacing: 0
  card-title:
    fontFamily: '"PingFang SC", "Microsoft YaHei", -apple-system, BlinkMacSystemFont, "Segoe UI", sans-serif'
    fontSize: 13px
    fontWeight: 500
    lineHeight: 1.5
    letterSpacing: 0
  body:
    fontFamily: '"PingFang SC", "Microsoft YaHei", -apple-system, BlinkMacSystemFont, "Segoe UI", sans-serif'
    fontSize: 13px
    fontWeight: 400
    lineHeight: 1.6
    letterSpacing: 0
  workspace-body:
    fontFamily: '"PingFang SC", "Microsoft YaHei", -apple-system, BlinkMacSystemFont, "Segoe UI", sans-serif'
    fontSize: 12.5px
    fontWeight: 400
    lineHeight: 1.8
    letterSpacing: 0
  doc-body:
    fontFamily: '"PingFang SC", "Microsoft YaHei", -apple-system, BlinkMacSystemFont, "Segoe UI", sans-serif'
    fontSize: 13px
    fontWeight: 400
    lineHeight: 2
    letterSpacing: 0
  button:
    fontFamily: '"PingFang SC", "Microsoft YaHei", -apple-system, BlinkMacSystemFont, "Segoe UI", sans-serif'
    fontSize: 13.5px
    fontWeight: 500
    lineHeight: 1.2
    letterSpacing: 0
  meta:
    fontFamily: '"PingFang SC", "Microsoft YaHei", -apple-system, BlinkMacSystemFont, "Segoe UI", sans-serif'
    fontSize: 12px
    fontWeight: 400
    lineHeight: 1.5
    letterSpacing: 0
  chip:
    fontFamily: '"PingFang SC", "Microsoft YaHei", -apple-system, BlinkMacSystemFont, "Segoe UI", sans-serif'
    fontSize: 10.5px
    fontWeight: 400
    lineHeight: 1.4
    letterSpacing: 0
  mono:
    fontFamily: "ui-monospace, SFMono-Regular, Consolas, monospace"
    fontSize: 12px
    fontWeight: 400
    lineHeight: 1.5
    letterSpacing: 0
rounded:
  xs: 4px
  chip: 7px
  sm: 8px
  md: 10px
  card: 12px
  panel: 14px
  dialog: 18px
  pill: 999px
  full: 50%
spacing:
  space-1: 4px
  space-2: 6px
  space-3: 8px
  space-4: 10px
  space-5: 12px
  space-6: 14px
  space-7: 16px
  space-8: 20px
  space-9: 24px
  space-10: 32px
  space-11: 44px
  space-12: 64px
components:
  button-primary:
    backgroundColor: "{colors.cta}"
    textColor: "{colors.on-cta}"
    typography: "{typography.button}"
    rounded: "{rounded.md}"
    padding: "0 {spacing.space-7}"
    minHeight: 36px
  button-secondary:
    backgroundColor: "{colors.panel}"
    textColor: "{colors.text-secondary}"
    borderColor: "{colors.line}"
    typography: "{typography.meta}"
    rounded: "{rounded.sm}"
    padding: "0 {spacing.space-5}"
    minHeight: 32px
  button-icon:
    backgroundColor: transparent
    hoverBackgroundColor: "{colors.panel-2}"
    textColor: "{colors.text-secondary}"
    rounded: "{rounded.sm}"
    size: 32px
  button-danger:
    backgroundColor: transparent
    textColor: "{colors.danger}"
    confirmBackgroundColor: "{colors.danger}"
    confirmTextColor: "#FFFFFF"
    rounded: "{rounded.sm}"
    size: 32px
  input-field:
    backgroundColor: "{colors.inset}"
    textColor: "{colors.text}"
    placeholderColor: "{colors.text-muted}"
    borderColor: "{colors.line}"
    focusBorderColor: "{colors.accent}"
    focusRingColor: "{colors.accent-soft}"
    typography: "{typography.body}"
    rounded: "{rounded.sm}"
    padding: "{spacing.space-3} {spacing.space-5}"
    minHeight: 40px
  prompt-card:
    backgroundColor: "{colors.panel}"
    borderColor: "{colors.line-strong}"
    focusBorderColor: "{colors.accent}"
    ringColor: "{colors.accent-soft}"
    rounded: "{rounded.dialog}"
    padding: 18px
  project-card:
    backgroundColor: "{colors.panel}"
    borderColor: "{colors.line}"
    hoverBorderColor: "{colors.line-strong}"
    rounded: "{rounded.panel}"
    trayHeight: 100px
    infoPadding: "0 4px 4px"
  template-card:
    backgroundColor: "{colors.panel}"
    borderColor: "{colors.line}"
    hoverBorderColor: "{colors.line-strong}"
    rounded: "{rounded.panel}"
    padding: "14px 16px"
  node-card:
    backgroundColor: "{colors.panel}"
    borderColor: "{colors.line}"
    selectedBorderColor: "{colors.accent}"
    selectedRingColor: "{colors.accent-soft}"
    rounded: "{rounded.card}"
    width: 248px
    padding: 0
  floating-island:
    backgroundColor: "{colors.panel-2}"
    borderColor: "{colors.line}"
    height: 44px
    rounded: "{rounded.panel}"
    pillRounded: "{rounded.pill}"
  asset-drawer:
    backgroundColor: "{colors.panel-2}"
    borderColor: "{colors.line}"
    rounded: "{rounded.panel}"
    defaultWidth: 360px
    minWidth: 320px
    maxWidth: 560px
    offsetLeft: 74px
    offsetTop: 68px
    offsetBottom: 14px
  segmented-control:
    backgroundColor: "{colors.panel-2}"
    activeBackgroundColor: "{colors.seg-active}"
    textColor: "{colors.text-muted}"
    activeTextColor: "{colors.text}"
    borderColor: "{colors.line}"
    rounded: "{rounded.pill}"
    padding: 3px
  floating-toolbar:
    backgroundColor: "{colors.pill-bg}"
    borderColor: "{colors.line}"
    rounded: "{rounded.card}"
    padding: 5px
    height: 44px
    bottomOffset: 18px
  agent-panel:
    backgroundColor: "{colors.panel-2}"
    borderColor: "{colors.line}"
    rounded: "{rounded.panel}"
    insetMargin: 12px
    defaultWidth: 340px
    minWidth: 320px
  agent-composer:
    backgroundColor: "{colors.inset}"
    borderColor: "{colors.line}"
    focusBorderColor: "{colors.accent}"
    rounded: "{rounded.panel}"
    padding: "{spacing.space-5}"
    sendButtonSize: 32px
  user-bubble:
    backgroundColor: "color-mix(in srgb, {colors.accent} 14%, {colors.bubble})"
    borderColor: "color-mix(in srgb, {colors.accent} 28%, {colors.bubble-border})"
    textColor: "{colors.text}"
    typography: "{typography.body}"
    rounded: "13px 13px 4px 13px"
    padding: "10px 12px"
  agent-tool-card:
    backgroundColor: "{colors.inset}"
    borderColor: "{colors.line-soft}"
    rounded: "{rounded.md}"
    rowPadding: "{spacing.space-4} {spacing.space-5}"
  settings-dialog:
    backgroundColor: "{colors.panel}"
    sidebarBackgroundColor: "{colors.panel-2}"
    borderColor: "{colors.line-strong}"
    dividerColor: "{colors.line-soft}"
    rounded: "{rounded.dialog}"
    width: 1080px
    sidebarWidth: 212px
    headerPadding: "16px {spacing.space-9}"
    titleSize: 16px
    contentPadding: "22px 28px 0"
---

# TakeOne 设计规范

> 版本：4.0（全出血悬浮毛玻璃工作台 + 双场景资产库 + 分层物理动效体系，参见 [ADR 0006](adr/0006-macos-glass-ui-and-motion-architecture.md)） · 适用范围：TakeOne Web 全部页面、弹窗与组件  
> 使用规则：每次设计或实现新页面、新组件前，必须先阅读本文与 ADR 0006；新增样式必须优先复用 `--tf-*` 语义令牌、严格嵌套圆角与动效原语（`liquidButton.vue` / `springSegmented.vue` / `motionTokens.ts` / `motion-v`），关键页面遵循「先交互 HTML 原型验收，再写 Vue」流程。

## Overview

TakeOne 是面向短剧与视频创作团队的 **桌面浏览器 Web 工作台**（`apps/web`），围绕「一句话创意 → 剧本 → 分镜 → 镜头 → 配音 → 成片」的多模态创作链路，提供登录与账号隔离（`/login`）、首次文本模型引导（`/hello`）、可折叠侧栏项目/创意与个人素材台（`/home`）以及全出血无顶栏悬浮岛节点画布/文档/Agent 协同工作台（`/workspace`）。

### 核心视觉原则

1. **macOS 原生深色毛玻璃 + 动态性能分层**：底层铺设极克制的冷灰/微蓝漫反射环境光与细点阵，使壳体与悬浮层毛玻璃（`backdrop-filter` + 顶部 `1px` 微高光描边）自然透光；画布节点本体采用无网格、全出血的磨砂玻璃卡并按 `<= 24` 节点阈值动态分级（`<= 24` 节点开启轻量真毛玻璃透出底层点阵，超出自动降级同色调模拟玻璃保障大画布帧率）；媒体预览图保留原始色彩，不叠加滤镜。
2. **黑白灰主基调 + 单一高饱和苹果蓝焦点**：去杂乱彩色渐变；每个操作区保留单一焦点主操作，主按钮统一使用高饱和主题蓝（深色 `#0A84FF` / 浅色 `#007AFF` 配白字与顶部微高光），焦点环、选中高亮与运行中状态与主题蓝同源。
3. **严格嵌套圆角 + 轻弹润物理手感 + 双轨组件边界**：全站容器遵守「`外圆角 = 内圆角 + 内边距`」（随 `--ui-radius` 自动派生）；高频主界面（首页侧栏、卡片、Prompt 卡、分段胶囊、工作台壳体与浮窗）采用轻量自研组件 + `motion-v` 轻弹润（Bouncy，类似 iOS 灵动岛）物理弹簧与五维液态按钮交互；设置中心、复杂表单与管理员表格继续沿用 Element Plus。四类媒体语义色（文本琥珀、图像玫红、视频翠绿、音频紫罗兰）严格收敛为极小面积的端口点、图标与连线点缀。仅面向桌面浏览器（`1280–2560px`），严禁移动端布局。
4. **同页单一入口**。同一页面内，对同一对象执行同一操作只保留一个按钮。顶栏、侧栏、工具栏和菜单之间避免重复入口。快捷键和拖放可以保留。

### 范围与证据声明

- **覆盖路由（源码确认）**：`/login`（`apps/web/src/pages/login/index.vue`）、`/hello`（`apps/web/src/pages/hello/index.vue`）、`/home`（`apps/web/src/pages/home/index.vue`）、`/workspace`（`apps/web/src/pages/workspace/index.vue` 及其画布/文档面板）、全局设置弹窗（`apps/web/src/components/settings/index.vue`）与右侧 Agent 面板（`apps/web/src/pages/workspace/components/floatingAgent.vue`、`apps/web/src/components/agent/`）。
- **主题与缩放范围**：默认深色主题（`html.dark`，`defaultUiSettings.theme = "dark"`），支持浅色（`html:root`）与跟随系统（`system`）；支持用户自定义主色（`primaryColor`）、字号缩放（`fontScale: 85–125%`）与基础圆角（`radius: 0–16px`）。`/login` 页通过自定义 px 变量锁定字号，避免被应用内 `fontScale` 偏移。
- **证据等级说明**：
  - `Measured`（源码声明）：取自 `apps/web/src/assets/main.scss`、`apps/web/src/app.vue`、`apps/web/src/stores/settings.ts`、`apps/web/src/components/pointerGlow.vue` 及各页面/组件 `.vue` 样式块。YAML 中全部 `colors`、`spacing`、多数 `rounded` 与组件默认尺寸均为 `Measured`。
  - `Recommended`（规范补全/目标基准）：用于统一新页面与重构组件的字号规范、节点卡片推荐宽度、统一焦点环策略、低于 `900px` 桌面窗口的友好提示，以及尚未在所有旧组件中统一落地的细节（具体差异列于 `Known Gaps`）。
  - `Estimated`：无纯截图盲猜值；所有基础色值、阴影与间距均有源码依据，仅在源码与旧设计稿存在小幅差异处标明建议实现值。

## Colors

所有颜色必须通过 `--tf-*` CSS 变量使用，并在 `apps/web/src/assets/main.scss` 与 `apps/web/src/app.vue` 中统一桥接至 Element Plus（`--el-*`）、TDesign（`--td-*`）、Vue Flow（`--vf-*`）与 Dockview（`--dv-*`）。YAML 前置区存放默认 **深色主题（`html.dark`）** 色值；切换浅色主题（`html:root` 无 `.dark` 类，`theme-mode="light"`）时仅替换令牌值，不改变组件结构。

### 主题条件与全量令牌映射（`Measured` · `apps/web/src/assets/main.scss`）

| YAML Token | CSS 变量 | 深色（默认 `html.dark`） | 浅色（`html:root`） | 允许用途与搭配约束 |
| --- | --- | --- | --- | --- |
| `{colors.bg}` | `--tf-bg` | `#08090C` | `#EEF1F6` | 全局页面最底层底色；与 `{colors.text}` 搭配 |
| `{colors.chrome}` | `--tf-chrome` / `--tf-glass-bar` | `#0D0E13` / `rgba(16, 18, 24, 0.64)` | `#F6F8FC` / `rgba(248, 250, 253, 0.74)` | 首页可折叠侧栏、文档文件树、毛玻璃导航栏底色 |
| `{colors.panel}` | `--tf-panel` / `--tf-glass-card` | `#14161C` / `rgba(26, 28, 35, 0.56)` | `#FFFFFF` / `rgba(255, 255, 255, 0.72)` | 主面板、卡片、设置弹窗、Agent 停靠区底色 |
| `{colors.panel-2}` | `--tf-panel-2` / `--tf-glass-elevated` | `#191B23` / `rgba(28, 30, 38, 0.78)` | `#F4F6FA` / `rgba(255, 255, 255, 0.86)` | 次级面板、浮层弹层、设置弹窗、高浮层毛玻璃底色 |
| `{colors.panel-3}` | `--tf-panel-3` / `--tf-glass-card-hover` | `#1F222C` / `rgba(34, 37, 46, 0.72)` | `#EAEDF4` / `rgba(255, 255, 255, 0.88)` | 悬浮工具条、卡片/列表 hover 底色 |
| `{colors.inset}` | `--tf-inset` / `--tf-glass-inset` | `#0F1016` / `rgba(0, 0, 0, 0.28)` | `#EDF0F6` / `rgba(15, 23, 42, 0.045)` | 输入框、搜索框、节点凹陷提示词盒、Agent composer |
| `{colors.canvas}` | `--tf-canvas-bg` | `#090A0E` | `#EBEFF5` | 画布底色、登录页左栏底色 |
| `{colors.text}` | `--tf-text` | `#F2F4F8` | `#111318` | 主标题、主正文、激活项文字 |
| `{colors.text-secondary}` | `--tf-text-2` | `#9CA3B0` | `#525965` | 次级说明、副标题、未激活按钮与图标 |
| `{colors.text-muted}` | `--tf-text-3` | `#646B78` | `#838B98` | 占位符、元信息、时间戳；禁用于长正文与关键操作 |
| `{colors.text-message}` | `--tf-message-text` | `#D5D9DF` | `#2C3340` | Agent 对话长正文、文档段落与常规控件文字 |
| `{colors.line}` | `--tf-line` | `rgba(255, 255, 255, 0.085)` | `rgba(15, 23, 42, 0.09)` | 普通卡片、输入框、按钮、悬浮条外边框 |
| `{colors.line-soft}` | `--tf-line-soft` | `rgba(255, 255, 255, 0.055)` | `rgba(15, 23, 42, 0.06)` | 面板单边分隔线、内部分割线 |
| `{colors.line-strong}` | `--tf-line-strong` | `rgba(255, 255, 255, 0.16)` | `rgba(15, 23, 42, 0.16)` | 首页 Prompt 卡、设置弹窗、hover 态强调边框 |
| `{colors.accent}` | `--tf-accent` | `#0A84FF` | `#007AFF` | 选中态、链接、焦点环、运行中状态、主操作主题蓝同源 |
| `{colors.accent-soft}` | `--tf-accent-soft` | `rgba(10, 132, 255, 0.16)` | `rgba(0, 122, 255, 0.12)` | 导航选中底、焦点外环、标签浅底、运行中徽章底 |
| `{colors.cta}` | `--tf-cta` | `#0A84FF` | `#007AFF` | 主操作按钮底色（开始创作、添加节点、登录、开始生成） |
| `{colors.on-cta}` | `--tf-cta-text` | `#FFFFFF` | `#FFFFFF` | 主操作按钮文字/图标，必须与 `{colors.cta}` 成对使用 |
| `{colors.type-text}` | `--tf-type-text` | `#F0AE4A` | `#D98A16` | 文本节点端口、连线、类型标识、`owner` 角色描边 |
| `{colors.type-image}` | `--tf-type-image` | `#F073AB` | `#D94B8A` | 图像节点端口、连线、类型标识 |
| `{colors.type-video}` | `--tf-type-video` | `#4FD194` | `#28A76E` | 视频节点端口、连线、类型标识 |
| `{colors.type-audio}` | `--tf-type-audio` | `#A794FF` | `#7A63E6` | 音频节点端口、连线、类型标识 |
| `{colors.success}` | `--tf-success` | `#4FD194` | `#28A76E` | 成功状态图标、已完成提示 |
| `{colors.success-soft}` | *(按需混合)* | `rgba(79, 209, 148, 0.14)` | `rgba(40, 167, 110, 0.10)` | 成功标签浅底（配合 `{colors.success}` 文字） |
| `{colors.warning}` | `--tf-warning` | `#F0AE4A` | `#D98A16` | 警告提示、冲突提示 |
| `{colors.danger}` | `--tf-danger` | `#FF453A` | `#FF3B30` | 错误文案、非法连线端口、删除/停止/危险操作 |
| `{colors.dot}` | `--tf-dot-color` | `rgba(255, 255, 255, 0.072)` | `rgba(18, 28, 45, 0.09)` | 网格圆点底纹（`1px` 圆点） |
| `{colors.bubble}` | `--tf-bubble` | `#23262F` | `#EEF1F6` | Agent 用户消息气泡基色（叠加 `14% --tf-accent` 微透） |
| `{colors.bubble-border}` | `--tf-bubble-border` | `#2C303B` | `#E2E6EE` | 用户消息气泡基边（叠加 `28% --tf-accent`） |
| `{colors.pill-bg}` | `--tf-pill-bg` | `rgba(24, 26, 34, 0.76)` | `rgba(255, 255, 255, 0.86)` | 悬浮工具条、浮层胶囊底色 |
| `{colors.seg-active}` | `--tf-seg-active` / `--tf-glass-pill-active` | `rgba(255, 255, 255, 0.125)` | `rgba(255, 255, 255, 0.94)` | 分段控件与筛选胶囊激活滑块底色 |
| `{colors.mini-node}` | `--tf-mini-node` | `#2A2D38` | `#D9DEE7` | 画布小地图内缩略节点底色 |
| `{colors.glow}` | `--tf-glow` | `rgba(10, 132, 255, 0.16)` | `rgba(0, 122, 255, 0.12)` | 局部强调微光 |
| `{colors.scrim}` | `--tf-scrim` | `rgba(4, 6, 10, 0.55)` | `rgba(238, 240, 245, 0.60)` | 弹窗背景遮罩 |
| *(玻璃模糊阶梯)* | `--tf-blur-bar` / `--tf-blur-card` / `--tf-blur-popover` / `--tf-blur-node` | `24px/180%` · `28px/175%` · `34px/190%` · `14px/145%` | 同左 | 壳体栏 / 卡片 / 浮层弹窗 / `<= 24` 节点轻量真毛玻璃 |
| *(节点材质)* | `--tf-node-glass` / `--tf-node-sim` / `--tf-node-border` / `--tf-node-specular` | 见 `main.scss` 深色段 | 见 `main.scss` 浅色段 | 节点本体动态分级材质（`<= 24` 真毛玻璃 / `> 24` 模拟玻璃） |

### 品牌资产、动态主色与例外色（`Measured`）

- **品牌标与底板**：主标 `packages/assets/logo.svg`、36px 以内方形徽标 `packages/assets/logoBadge.svg`、页签图标 `apps/web/public/favicon.svg` 与 `favicon.ico`。品牌底板统一通过 `--tf-brand-gradient`（`linear-gradient(135deg, #2B3F6E, #16213C)`）与工作台 Agent 唤起球 `--tf-brand-agent-gradient`（`linear-gradient(145deg, #2B3F6E, #1A2D57 52%, var(--tf-cta))`）复用，图形色 `{colors.brand-glyph}`（`#CFE0FF`）；严禁另画、改色或使用 `filter: invert(1)` 反色。
- **用户自定义主色联动**（`apps/web/src/app.vue`）：当用户未改默认主色（`#0A84FF`）且处于浅色模式时，运行时自动映射为 `#007AFF`；其余自定义主色同步写入 `--tf-accent`、`--tf-cta`（始终配白字 `--tf-cta-text: #FFFFFF`）、`--tf-accent-soft`（深色 `16%` / 浅色 `12%`）以及 `--el-color-primary` 及其 `light-1..9`、`dark-2` 阶梯。
- **对比度兜底规则**（`Recommended`）：正文与底色对比不足时，只能上调一级现有文字令牌（`{colors.text-muted}` → `{colors.text-secondary}` → `{colors.text}`），禁止临时新增未登记的灰色值。
- **资产库弹层与强对比表面令牌**（`Measured` · `apps/web/src/assets/main.scss`）：素材库与创意资产弹层统一使用 `--tf-scrim-modal`（深/浅双主题遮罩）、`--tf-shadow-modal`（面板投影）与共享全局类 `.assetModalScrim` / `.assetModalPanel`（遮罩 + 模糊 + 面板内描边），不得在组件内再写 `rgba` 遮罩或投影；预览舞台上的媒体遮罩与文字使用 `--tf-media-*` 令牌（`--tf-media-bg`、`--tf-media-text`、`--tf-media-text-dim`、`--tf-media-chip`、`--tf-media-chip-strong`、`--tf-media-border`、`--tf-media-border-soft`、`--tf-media-hover`、`--tf-shadow-media`、`--tf-shadow-media-strong`）；强对比 CTA 悬浮态使用 `--tf-on-accent`、`--tf-on-strong-border`、`--tf-on-strong-inset`、`--tf-on-strong-hover`；品牌底板使用 `--tf-brand-logo-border` / `--tf-brand-logo-shadow`。新增语义色（危险 `--tf-danger`、警告 `--tf-warning`、成功 `--tf-success`）同时覆盖深/浅主题，禁止回退写死 `#hex` 或 `rgba()`。
- **资产库键盘可达性**（`Measured`）：资产库的 12 个 SFC 均提供 `:focus-visible` 2px `--tf-accent` 外环（含自定义 `[role="button"]` 卡片与上传拖拽区）；`assetTagBatchDialog.vue` 与 `curationSuggestionItem.vue` 的过渡在 `prefers-reduced-motion: reduce` 下禁用。

## Typography

### 字体栈与全局排印（`Measured` · `apps/web/src/assets/main.scss`）

- **主界面无衬线字体栈**：`"PingFang SC", "Microsoft YaHei", -apple-system, BlinkMacSystemFont, "Segoe UI", sans-serif`（启用 `-webkit-font-smoothing: antialiased`）。
- **等宽字体栈**：`ui-monospace, SFMono-Regular, Consolas, monospace`，用于工具日志、JSON/代码片段、接口路径与快捷键标识。
- **等宽数字**：价格、时长、版本号、Token 计数、页脚构建信息与时间统一加 `font-variant-numeric: tabular-nums`。
- **根字号与缩放机制**：`html` 基准 `16px`，受 `uiSettings.fontScale`（`85%–125%`）驱动；业务控件与正文默认采用 `13px / 400`；`/login` 显式用 px 自定义变量锁定字号，避免被应用内字号缩放破坏黄金分割版式。

### 字号层级规范（`Measured` + `Recommended`）

| YAML Token | 适用场景 | 字号 | 字重 | 行高 | 字距 | 换行与截断策略 |
| --- | --- | --- | --- | --- | --- | --- |
| `{typography.hero}` | 首页与登录页主标题 | `44px`（流体 `clamp(34px, 3.2vw, 44px)`；登录页 `clamp(28px, min(4.6vh, 2.6vw), 48px)`） | `600` | `1.2` | `-1px`（`-0.025em`） | 允许手工断行，不截断 |
| `{typography.doc-h1}` | 文档一级标题、引导页标题、登录表单标题 | `24px`（登录表单 `clamp(20px, 2.6vh, 24px)`） | `600` | `1.35` | `-0.4px` | 自然换行 |
| `{typography.brand-word}` | 顶栏与登录页品牌字标 `TakeOne` | `19px` | `600` | `1.3` | `-0.3px` | `white-space: nowrap` |
| `{typography.dialog-title}` | 设置弹窗与通用对话框标题 | `17px` | `600` | `1.4` | `0` | 单行不换行 |
| `{typography.section-title}` | 区块标题（项目列表、设置右侧面板标题） | `16px` | `500–600` | `1.5` | `0` | 单行或自然换行 |
| `{typography.card-title}` | 项目卡/模板卡/面板标题、节点标题 | `13px`（节点标题栏 `14px`） | `500` | `1.5` | `0` | 单行 `text-overflow: ellipsis` |
| `{typography.body}` | 默认正文、表单输入、常规控件 | `13px` | `400` | `1.6` | `0` | 表单单行省略，段落正常换行 |
| `{typography.workspace-body}` | 工作台次级列表、引导说明、Agent 辅助文本 | `12.5px` | `400` | `1.8`（`1.75–1.85`） | `0` | 列表项单行省略，消息 `overflow-wrap: anywhere` |
| `{typography.doc-body}` | 长文档阅读与编辑正文 | `13px` | `400` | `2` | `0` | 自然换行，长链接 `overflow-wrap: anywhere` |
| `{typography.button}` | 主按钮与重点操作按钮 | `13.5px`（小按钮 `12–13px`） | `500` | `1.2` | `0` | `white-space: nowrap` |
| `{typography.meta}` | 标签、元信息、工具栏说明、侧栏小标题 | `12px`（`11–12px`） | `400` | `1.5` | `0` | 辅助信息单行省略 |
| `{typography.chip}` | 角色徽章、节点芯片、眉标、页脚标注 | `10.5px` | `400` | `1.4` | `0`（眉标 `0.18em`） | `white-space: nowrap` |
| `{typography.mono}` | 工具调用输出、代码块、参数日志 | `12px` | `400` | `1.5` | `0` | `white-space: pre` + 容器横向滚动 |

- **字重封顶规则（`Recommended`）**：任何标题不得超过 `600`；正文不使用粗体，局部强调最多使用 `500`。

## Layout

### 间距阶梯（`Measured` · `apps/web/src/assets/main.scss`）

仅使用以下 12 级 `--tf-space-*` 令牌，扩展大间距按 `4px` 倍数递增：

| YAML Token | CSS 变量 | 数值 | 典型用途 |
| --- | --- | --- | --- |
| `{spacing.space-1}` | `--tf-space-1` | `4px` | 图标与文字微距、小控件内部 |
| `{spacing.space-2}` | `--tf-space-2` | `6px` | chips、Rail 导航项、标签组间距 |
| `{spacing.space-3}` | `--tf-space-3` | `8px` | 表单行项、按钮内部、紧凑网格、节点内容内边距 |
| `{spacing.space-4}` | `--tf-space-4` | `10px` | 小卡片内边距、工具栏按钮组、素材卡间距 |
| `{spacing.space-5}` | `--tf-space-5` | `12px` | 节点头部、输入框、Agent 消息与输入区内边距 |
| `{spacing.space-6}` | `--tf-space-6` | `14px` | 面板内边距、首页项目卡与模板卡网格间距 |
| `{spacing.space-7}` | `--tf-space-7` | `16px` | 模块间距、标准面板水平内边距 |
| `{spacing.space-8}` | `--tf-space-8` | `20px` | 弹窗标题与面板大间距 |
| `{spacing.space-9}` | `--tf-space-9` | `24px` | 设置内容区、引导页头部下间距、文档标题间距 |
| `{spacing.space-10}` | `--tf-space-10` | `32px` | 页面内容水平边距、大区块分隔 |
| `{spacing.space-11}` | `--tf-space-11` | `44px` | 首页大区块纵向间距 |
| `{spacing.space-12}` | `--tf-space-12` | `64px` | 首页顶栏高度、左侧 Rail 宽度 |

### 页面骨架与区域顺序（`Measured` · 按路由列出）

#### 1. 工作台页面 `/workspace`（全出血无顶栏 + 六大悬浮毛玻璃岛）

取消固定顶栏与实心左侧导航栏，整页为 `100vw × 100dvh`、`overflow: hidden` 的全出血舞台（底层微环境光球 + `20px` 细点阵），不产生整页滚动。所有控制项按「同页单一入口」收口为 **6 组互不重叠的悬浮毛玻璃岛**（`{components.floating-island}`，`--tf-glass-elevated` + `--tf-blur-popover` + `1px solid {colors.line}`），并配套两个可调宽大面板：

1. **左上岛（身份与画布切换）**：`top: 14px; left: 14px; height: 44px`；依次为 TakeOne 徽标（点击返回 `/home`）→ 可就地编辑的项目名（所有者/管理员可编辑，编辑者只读）→ 细分隔线 → 画布切换器胶囊（`画布1 ▾`，切到「文档」模式时平滑收起）。
2. **顶部居中岛（模式切换）**：`top: 14px; height: 44px`，水平居中于当前有效舞台 `left: calc((100vw - var(--agentPush)) / 2)`，随停靠 Agent 开合/调宽以 `--tf-ease-layout`（`360ms`）平滑移动；内置 `画布 / 文档` 弹簧分段胶囊（`{components.segmented-control}`）。
3. **右上岛（Agent 与系统）**：`top: 14px; right: calc(14px + var(--agentPush)); height: 44px`，随停靠 Agent 平滑左移；最左侧为 `TakeOne Agent` 蓝紫渐变开关按钮（与右侧 Agent 展开方向保持空间连续性），后接 `成员 · 设置 · 使用手册 · 账号头像`。
4. **左中竖岛（工作台辅助入口）**：`left: 14px; top: 50%; transform: translateY(-50%)`（宽 `48px` 竖向毛玻璃药丸）；包含 `素材库`（开关左侧素材库抽屉，左侧带 `springBouncy` 指示条）、`快速打开 (Ctrl+P)` 与 `技能与模型`。
5. **底部居中岛（画布核心创作，仅画布模式显示）**：`bottom: 18px; height: 44px`；仅放 `+ 添加节点`（苹果蓝主按钮）与 `移动 / 抓手` 切换。居中于未被抽屉与停靠 Agent 遮挡的有效画布区间，并在窄视口或双侧同时展开时动态保证与左下岛间距 `>= 12px`（零重叠）。
6. **左下岛（视口与小地图，仅画布模式显示）**：`bottom: 18px; left: calc(14px + var(--assetDrawerOffset)); height: 44px`；含 `整理画布 · 小地图 · 网格吸附 · 连线显隐 · 适应视图 · 100%`；小地图从其正上方弹性弹出，抽屉展开时随 `--assetDrawerOffset` 平滑右移避让。
7. **左侧紧凑素材库抽屉（`#workspaceAssets`，`{components.asset-drawer}`）**：自左中竖岛右侧弹出（`left: 74px; top: 68px; bottom: 14px`，默认宽 `360px`，右边缘拖拽调宽 `320–560px` 零滞后）；**不挤压画布宽度、不因点击画布外部自动关闭**（仅再点左竖岛/关闭键/`Esc` 收起），关闭时经 `AnimatePresence` + `v-if` 完成退场并卸载 DOM；顶栏提供「展开完整管理」一键打开双栏大窗。
8. **右侧内嵌悬浮玻璃卡式 Agent 面板（`#agentPanel`，`{components.agent-panel}`）**：通过 `Teleport` 挂载于 `body`，支持 **停靠（docked，默认展开）** 与 **悬浮（floating）** 双态。停靠态距视口右/上/下留 `12px` 呼吸边距，保持完整 `var(--tf-r-panel)` 圆角与四边微高光描边，默认宽 `340px`（左边缘可拖拽 `320px–45vw`），通过 `--agentPush` 以 `--tf-ease-layout`（`360ms`）平滑推挤舞台与顶部居中/右上岛；悬浮态解除推挤并支持拖动标题栏移动与左/右/下三边缩放。**停靠与悬浮态均不因点击画布外部自动关闭**（停靠态由主动按钮收起，悬浮态同时支持 `Esc` 收起）。
9. **文档模式安全区**：切到「文档」时画布隐去，文档容器保留顶部 `66px` + 左侧 `74px`（右侧叠加 `--agentPush`）的透明呼吸安全区，无实心黑条或横贯分割线，内部以一块完整圆角毛玻璃 Dockview 主面板承载 **左侧停靠文件树** + **右侧多页签编辑器**，确保「画布 ↔ 文档」切换时所有悬浮岛像素级静止零跳动。

#### 2. 首页与项目台 `/home`

整页为 `height: 100dvh; overflow: hidden` 的可折叠侧栏壳内滚动布局，底层铺设 `24px` 静态点阵 + `pointerGlow`（`gridSize=24, radius=740, dotRadius=380, restX=60, restY=16`）与右侧点阵品牌水印：

1. **可折叠毛玻璃左侧栏（`.homeSidebar`）**：展开宽 `232px` / 折叠宽 `64px`，`--tf-sidebar-bg` + `--tf-blur-bar`；顶部品牌徽标与折叠按钮 → 主导航垂直分段胶囊（首页、项目 + 数量徽标、素材库）+ 设置入口 → 底部主题切换、GitHub 入口与 `accountMenu`。展开态下所有文字图标左对齐于统一竖线。
2. **主内容滚动区（`.homeMain`，三种视图平滑切换）**：
   - **首页视图（`home`）**：
     - 居中问候头（品牌徽标 + 标题）与毛玻璃 Prompt 卡（`{components.prompt-card}`）：内含拖拽附件遮罩、附件列表、最小高 `82px` 多行输入框与底栏（圆形附件按钮 + 静态状态提示 `新建项目并在画布启动助手` + `modelPopover` + 圆形苹果蓝主发送按钮）；
     - **最近项目区块（`.recentGrid`）**：首卡为 `+ 新建项目` 虚线玻璃卡，紧邻最近打开的 **3 个**项目卡片（与首卡构成桌面首屏 1 行 4 卡；无项目时右侧展示空态引导卡，完整列表通过「更多」或侧栏「项目」进入）；
     - **快捷创作模板（`.templateGrid`）**：固定 `3` 列简洁毛玻璃卡片（图标框 + 右上箭头 + 标题与描述，无彩色渐变封面）；
     - 底部隐私与账号隔离声明（`.homeFoot`）。
   - **项目列表视图（`projects`）**：区块头（`项目列表 + 数量`、归属筛选胶囊 `全部 / 我拥有的 / 共享给我的`、右对齐工具组：新建项目、时间排序、网格/列表视图切换）+ 保留卡片 DOM 且平滑过渡容器高度的项目网格/列表与空状态引导。
   - **个人素材库视图（`library`）**：嵌入与工作台「展开完整管理」大窗共用的双栏毛玻璃完整资产台（`scope="personal"`），提供智能视图、虚拟文件夹树、创作资产分组、自定义毛玻璃排序与悬浮批量操作胶囊。

#### 3. 登录与注册页 `/login`

全屏 `100dvh` 黄金分割双栏布局（`.loginPage`），全局内边距 `--padX: clamp(28px, 3.2vw, 56px)`、`--padY: clamp(24px, 4.6vh, 48px)`：

1. **左栏品牌叙事区（`.brandPane`，`flex: 0 0 61.8%`）**：`{colors.canvas}` 底色 + `24px / -1px` 偏移静态圆点阵 + `pointerGlow`（`gridSize=24, gridOffset=-1, radius=640, dotRadius=400, restX=22, restY=12`）。纵向依次为顶栏 `TakeOne` 徽标与字标 → 垂直居中的叙事列（宽 `clamp(420px, 61.8%, 760px)`，含眉标、主标题、引导文案与 4 节点创作链路卡片：文本/剧本 → 图像/分镜 → 视频/镜头 → 音频/配音）→ 底部版本与私有化说明。
2. **右栏认证表单区（`.formPane`，`flex: 0 0 38.2%`）**：左边界 `1px solid {colors.line-soft}`，深色用 `{colors.bg}`、浅色用 `{colors.panel}`；居中表单列宽 `clamp(316px, 26vw, 352px)`，支持登录/注册同栏平滑切换（`paneFade`），底部固定账号隔离安全提示。

#### 4. 首次文本模型引导页 `/hello`

单栏居中容器（`.setupPanel`，`max-width: 900px`，页边距 `48px 24px`）：顶部 `36×36px` 品牌块 + 标题/当前账号 + 退出登录按钮 → 提示条 → 复用的文本模型供应商配置面板 → 底部完成/进入操作区。

### 媒体几何、滚动与网格圆点指针光效（`Measured`）

- **媒体比例与裁切**：项目与模板封面统一 `overflow: hidden` 固定高度裁切；画布内图片/视频预览按原始宽高比自适应展示，不拉伸变形、不叠加主题滤镜。
- **自定义滚动条**：全站细滚动条 `6px × 6px`，滑块 `{colors.line-strong}`（hover `{colors.text-muted}`）、圆角 `4px`、轨道透明。
- **网格圆点区域指针蓝光跟随（`apps/web/src/components/pointerGlow.vue`）**：
  - 凡带网格圆点背景的区域（登录左栏、首页背景及同类新页面），必须复用 `pointerGlow.vue`，禁止页面重复实现或叠加静态蓝黑双层渐变。
  - **双层结构与对齐**：由大半径径向光晕（`.glowHalo`）与局部点亮圆点层（`.glowDots`）组成；`gridSize` / `gridOffset` 必须与静态点阵像素级对齐（登录页 `24px / -1px`、首页 `24px / 0px`）。
  - **色值混合**：严格由 `--tf-accent` 派生——深色主光晕 `18% → 9% → 2.5% → 0%`（`0% / 34% / 64% / 100%`），点亮圆点 `color-mix(in srgb, var(--tf-accent) 48%, rgba(255,255,255,.22))`；浅色主光晕 `14% → 7% → 2% → 0%`，点亮圆点 `color-mix(in srgb, var(--tf-accent) 44%, rgba(20,30,50,.14))`。
  - **尺度与追踪**：分栏区主光晕半径 `640px` / 圆点照亮半径 `400px`；首页主区域 `740px` / `380px`。`pointermove` 挂于 `window` 捕获阶段，跨容器边缘自然外溢并由父容器 `overflow: hidden / clip` 物理裁切；初始停靠于 `(restX%, restY%)`（光晕 `opacity: 0.78`，圆点层隐藏），移动后按帧率无关阻尼（60Hz 等效 `lerp = 0.12`）跟随，收敛误差 `< 0.4px` 自动停帧；忽略触控事件；`prefers-reduced-motion: reduce` 下退化为初始停靠位的静态光晕并隐藏圆点层。

## Elevation & Depth

TakeOne 采用「**明度分层 + 1px 细边框优先、阴影仅用于浮层**」的克制深度体系。普通容器与卡片禁止使用厚重阴影，悬浮层必须保留细边框而不能仅靠阴影区分边界。

| 层级 | 表面 / 遮罩 Token | 边框规则 | 深色阴影（`Measured`） | 浅色阴影（`Measured`） | 典型 z-index 与适用组件 |
| --- | --- | --- | --- | --- | --- |
| L0 页面底座 | `{colors.bg}` / `{colors.canvas}` | 无 | 无 | 无 | `0`；页面根背景、画布底板、指针光效层 |
| L1 壳体与侧栏 | `{colors.chrome}` / `{colors.panel}` / `{colors.panel-2}` | 单边 `1px solid {colors.line-soft}` | 无 | 无 | `20–30`；首页可折叠侧栏、文档模式停靠文件树 |
| L2 常规卡片与输入 | `{colors.panel}` / `{colors.inset}` | `1px solid {colors.line}` | 无 | 无 | 普通内容流；项目卡、模板卡、输入框、工具折叠卡 |
| L3 画布节点与轻浮层 | `{colors.panel}` | `1px solid {colors.line}`（选中叠加 `{colors.accent}` + `0 0 0 3px {colors.accent-soft}`） | `--tf-shadow-node`: `0 8px 28px rgba(0, 0, 0, 0.35)` | `0 6px 20px rgba(30, 40, 60, 0.08)` | 画布节点卡、轻提示 |
| L4 悬浮岛、抽屉与浮窗 | `{colors.pill-bg}` / `{colors.panel-2}`（加 `--tf-blur-popover`） | `1px solid {colors.line}` 或 `{colors.line-strong}` | `--tf-shadow-float`: `0 12px 32px rgba(0, 0, 0, 0.50)` | `0 12px 32px rgba(30, 40, 60, 0.14)` | `40–1001`；工作台六大悬浮岛（`40–42`）、紧凑素材库抽屉（`44`）、内嵌停靠/悬浮 Agent（`46–1001`）、首页 Prompt 卡、悬浮批量操作胶囊、下拉菜单 |
| L5 模态弹窗 | `{colors.panel}` + `{colors.scrim}` 遮罩 | `1px solid {colors.line-strong}` | `--tf-shadow-modal`: `0 40px 120px rgba(0, 0, 0, 0.45)` | `0 40px 120px rgba(30, 40, 60, 0.18)` | Element Plus Dialog 动态层级（`useZIndex`）；设置弹窗、使用手册、成员管理与确认对话框 |

## Shapes

### 圆角映射（`Measured` · `main.scss` 与页面组件）

`--ui-radius`（默认 `10px`，可在设置内调整 `0–16px`）驱动全站同心嵌套圆角阶梯：`--tf-r-chip: max(4px, calc(var(--ui-radius) - 3px))`、`--tf-r-control: var(--ui-radius)`、`--tf-r-inner: calc(var(--ui-radius) + 2px)`、`--tf-r-card: calc(var(--ui-radius) + 6px)`、`--tf-r-panel: calc(var(--ui-radius) + 10px)`、`--tf-r-dialog: calc(var(--ui-radius) + 14px)`、`--tf-r-pill: 999px`（同时派生 `--ui-radius-small` / `--ui-radius-large` 供 Element Plus / TDesign 桥接）：

| YAML Token | 数值 | 映射组件 |
| --- | --- | --- |
| `{rounded.xs}` | `4px` | 滚动条滑块、行内标签、焦点微框、节点名称编辑框 |
| `{rounded.chip}` | `7px` | 悬浮小操作条、紧凑图标按钮、小型 chips |
| `{rounded.sm}` | `8px` | 输入框、图标按钮、画布/文件列表项、节点预览内框、代码块、次级按钮 |
| `{rounded.md}` | `10px` | 左侧 Rail 导航项、品牌徽标块、素材卡、主按钮、Agent 工具卡、侧栏展开按钮 |
| `{rounded.card}` | `12px` | 画布节点卡、底部悬浮工具条、普通卡片 |
| `{rounded.panel}` | `14px` | 项目卡、模板卡、悬浮态 Agent 窗口、Agent 输入框、空状态虚线框 |
| `{rounded.dialog}` | `18px` | 首页 Prompt 卡、设置弹窗及全局 `el-dialog` |
| `{rounded.pill}` | `999px` | 分段控件、归属筛选胶囊、顶部胶囊按钮、角色徽章、Hero 徽标、建议项 |
| `{rounded.full}` | `50%` | 发送按钮、Agent 唤起圆形按钮、用户头像、节点类型色点 |

### 图标与连线规范（`Measured`）

- **图标库**：统一使用 Tabler 线性图标（`@tabler/icons-vue`），保持一致的线性视觉权重。
- **尺寸分级**：导航 Rail 与主唤起入口 `20px`；悬浮工具条与设置分类 `18px`；常规操作、输入框前缀与列表图标 `16px`；面包屑箭头、页脚安全锁、自动保存勾与辅助状态 `12–13px`；项目/模板占位封面图标 `34px`（`stroke="1.2–1.25"`）。

## Components

### `button-primary` / `button-secondary` / `button-icon` / `button-danger`

- **用途**：主按钮用于区域内唯一主行动（开始创作、登录、添加节点、发送）；次按钮用于辅助入口（新建项目、创建账号、顶部设置）；图标按钮用于高频工具；危险按钮用于删除节点/项目。
- **尺寸与样式**：
  - `button-primary`：高 `36–40px`（登录页 `clamp(40px, 4.6vh, 44px)`，侧栏宽按钮 `38px`，首页发送 `36px`），水平内边距 `16–20px`，圆角 `9–10px`（`{rounded.md}`），底色 `{colors.cta}`、文字 `{colors.on-cta}`、字重 `500`。
  - `button-secondary`：高 `32–36px`，底色 `transparent` 或 `{colors.panel}`，`1px solid {colors.line}`，文字 `{colors.text-secondary}`，圆角 `{rounded.sm}`（顶栏可用 `{rounded.pill}`）。
  - `button-icon`：常规 `30–34px`（工具栏 `32×32px`），紧凑 `24–28px`（消息操作 `24×24px`、项目卡操作 `28×28px`），默认透明背景，hover `{colors.panel-2}`。
  - `button-danger`：常规态与普通图标按钮一致，仅图标/文字使用 `{colors.danger}`；二次确认对话框的主确认动作才使用实心 `{colors.danger}` 配白字。
- **状态与可访问性**：hover 降低主按钮不透明度至 `0.85–0.90` 或切换边框至 `{colors.line-strong}`；active 轻压 `scale(0.985)`；disabled 降透明度至 `0.45–0.55` 并取消阴影；loading 保持原宽防抖动；`:focus-visible` 统一 `outline: 2px solid {colors.accent}; outline-offset: 2px`。

### `input-field`

- **用途**：登录表单、搜索框、常规配置表单输入框。
- **解剖与尺寸**：左前缀 `16px` 图标（颜色 `{colors.text-muted}`）→ `flex: 1; min-width: 0` 输入本体 → 可选右侧密码显隐图标按钮；高 `40–44px`（登录页 `clamp(40px, 4.8vh, 44px)`，紧凑表单 `32–36px`），内边距 `{spacing.space-3} {spacing.space-5}`，底色 `{colors.inset}`，边框 `1px solid {colors.line}`，圆角 `{rounded.sm}`。
- **状态**：focus 切换边框至 `{colors.accent}`、外环 `0 0 0 3px {colors.accent-soft}` 且前缀图标变 `{colors.accent}`；error 切边框为 `{colors.danger}` 并下方展示 `11.5–12px` 错误提示（登录页可伴随 `280ms` `fieldShake` 水平微颤）；disabled 降不透明度至 `0.6`；自动填充覆写 `-webkit-autofill` 背景与文字色防止浏览器发白。

### `prompt-card`

- **用途**：首页核心创意输入卡，承载文字描述、拖拽/粘贴附件与模型选择。
- **解剖与尺寸**：圆角 `{rounded.dialog}`（`18px`），边框 `1px solid {colors.line-strong}`，底色 `{colors.panel}`，阴影 `--tf-shadow-float` + `0 0 0 4px {colors.accent-soft}` 外环；主体内边距 `18px`（附件列表 + `min-height: 76px` 无边框文本域），底栏 `padding: 0 18px 18px`、上边 `1px solid {colors.line-soft}`、内含 `36×36px` 附件按钮、`172px` 模型选择器（`margin-left: auto`）与 `36px` 高主操作按钮。
- **状态**：`:focus-within` 或拖拽附件时边框切 `{colors.accent}`；拖拽进入展示全覆盖 `attachmentDropOverlay`；提交期间整体禁用防重复建项。

### `project-card` 与 `template-card`

- **用途**：首页项目台卡片与快捷创作模板卡。
- **解剖与尺寸**：均采用毛玻璃表面（`--tf-glass-card`）+ `1px solid {colors.line}` + `var(--tf-r-panel)`。
  - `project-card`：顶部为 `100px` 高线性画布微缩托盘（`.projectTray`，含 3 节点微缩连线与媒体语义点，列表视图左置紧凑托盘），信息区纵向依次为单行省略项目名（`13px / 500`）→ 角色胶囊徽章（`owner` 琥珀描边、`manager` 主色描边、`editor` 常规描边）与成员数 → 最近打开时间（`11px`）。右上角挂载 hover / `:focus-within` 显现的悬浮操作条（成员、重命名、删除）。
  - `template-card`：内边距 `14px 16px`，顶部为 `36×36px` 线性图标框 + 右上角斜向箭头，下方为标题（`13.5px / 500`）+ 单行省略副标题（`12px`）。
- **交互**：hover 上浮 `translateY(-2px)` 且边框切 `{colors.line-strong}`；`:focus-visible` 显示 `2px solid {colors.accent}` 焦点环。

### `node-card`（`apps/web/src/nodes/nodeCore/nodeSkeleton.vue`）

- **用途**：画布内 7 类核心节点（文本、图像、图像生成、视频、视频生成、音频、音频生成）的统一外壳，亦支持 `Teleport` 嵌入文档面板。
- **解剖与尺寸**：
  - 节点外宽：底座默认 `248px`（`Measured`），有媒体预览时按宽高比自适应；文档嵌入模式自动撑满 `100%`。
  - 顶部外置标题栏（`.titleBar`）：`7px` 媒体语义色点（文本琥珀 / 图像玫红 / 视频翠绿 / 音频紫罗兰）+ 可双击/回车行内重命名的标题文本（`12.5px`，单行省略，拖拽光标 `grab`）+ 运行态脉动徽章 + hover 显隐的 `24×24px` 删除按钮。
  - 卡片主体（`.contentCard`）：`padding: 0` 无网格全出血磨砂玻璃面板（`<= 24` 节点启用轻量 `backdrop-filter: blur(14px) saturate(145%)` 透出底层点阵，`> 24` 节点自动降级同色调模拟玻璃），圆角 `var(--tf-r-card)`，媒体预览直接贴边铺满，文本预览与音频播放器内部留 `12px` 呼吸内边距；加载态居中显示旋转 `IconLoader2` + `加载中...`。
  - 底部生成输入弹窗（`.promptCard`）：三层结构——外层毛玻璃悬浮卡（`12px` 内边距）→ 中层深色凹陷圆角提示词盒（`--tf-glass-inset` + 聚焦苹果蓝微光环）→ 底层统一胶囊操作栏（真正的按钮触发式 `modelPickerButton` 胶囊 + 参数设置胶囊按钮 + 右侧苹果蓝发光胶囊主按钮 `开始生成`）。
  - 左右输入/输出端口（`.nodeHandle`）：视觉 `18×18px`（外扩 `13px` 隐藏热区），距边缘 `-12px`，默认隐藏，节点 hover / 已连接 / 拖拽连线时显示；合法目标呈 `{colors.accent}`，非法连接呈 `{colors.danger}` 与 `not-allowed` 光标；支持 `6px` 半径磁吸微偏移（`prefers-reduced-motion` 下关闭）。
  - 上下悬浮槽位（`.topSlot` / `.bottomSlot`）：距卡片上下 `12px` 水平居中，承载媒体工具栏（添加到素材库、下载、全屏等）或生成参数条；多选或拖拽节点时自动隐藏；底部槽位自动检测画布左右边界并做防溢出平移。
- **状态**：选中态切边框至主色并建议叠加 `0 0 0 3px {colors.accent-soft}`；右键弹出虚拟定位上下文菜单（保存到素材库、复制节点、创建副本、删除节点、复制到剪贴板）。

### `floating-islands` 与 `segmented-control`

- **`floating-islands`**：工作台 6 组悬浮毛玻璃岛统一使用 `--tf-glass-elevated` + `--tf-blur-popover` + `1px solid {colors.line}` + `--tf-shadow-float`；顶部三岛等高 `44px` 并共享 `top: 14px` 基线；左中竖岛宽 `48px`（`34×34px` 图标按钮，激活态在左侧 `-6px` 渲染 `3px` 宽垂直主色 `springBouncy` 指示条）。
- **`segmented-control`**：用于顶部居中岛 `画布 / 文档` 切换、抽屉 `项目 / 个人` 切换及首页归属筛选；`3–4px` 内边距、`{rounded.pill}` 外形；激活项 `{colors.seg-active}` + `{colors.text}`，未激活 `{colors.text-muted}`。

### `asset-drawer` 与 `asset-workbench`

- **`asset-drawer`（工作台紧凑素材库抽屉）**：定位 `left: 74px; top: 68px; bottom: 14px`，默认宽 `360px`（右边缘拖拽 `320–560px` 零滞后），不挤压画布宽度、不因点击画布外部自动关闭；由四层组成——单层精简顶栏（`项目 / 个人` 胶囊 + 极简归属圆点 + 上传 + 展开完整管理 + 关闭）→ 搜索与单行筛选条（统一分类下拉 + 图/视/音/文图标 + 网格/列表切换）→ 双列高密度视觉卡片（整卡可直接拖入画布，悬停浮现「加入画布」「预览」「收藏」）→ 底部轻栏（左 **待精选** 带数量徽标，右 **创作资产** 管理入口）。
- **`asset-workbench`（双栏毛玻璃完整资产台）**：首页 `/home`「个人素材库」与工作台「展开完整管理」大窗复用同一套双栏组件。紧凑区块头（标题 + 数量 + 搜索 + 苹果蓝 `上传素材` 主按钮）→ 左侧毛玻璃导航栏（智能视图 / 虚拟文件夹树 / **创作资产** 分组）→ 右侧单行工具栏（媒体类型胶囊 + 标签筛选 + **自定义毛玻璃排序菜单**替代原生 `<select>` + 网格/瀑布/列表与缩略图大小）→ 多选时从底部以 `springBouncy` 浮出的 **悬浮批量操作胶囊**（不顶跳上方列表）。
- **术语契约**：统一对齐 [GLOSSARY.md](../GLOSSARY.md)，用户可见文案一律使用 **「创作资产」** 与 **「待精选」**（禁用「档案」「待整理」）。

### `floating-toolbar`

- **用途**：画布底部居中核心创作工具岛，距底 `18px`、高 `44px`。
- **解剖与尺寸**：`{colors.pill-bg}` + `--tf-blur-popover`、`1px solid {colors.line}`、`{rounded.card}`、`--tf-shadow-float`、内边距 `5px`；仅承载 `+ 添加节点`（`{colors.cta}` / `{colors.on-cta}` 苹果蓝主按钮）与 `移动 / 抓手` 切换（`aria-pressed="true"` 切为 `{colors.accent-soft}` / `{colors.accent}`），不再在右侧挂载 Agent 唤起球（Agent 入口统一归属右上岛）。当左侧素材库抽屉展开时，与左下视口岛动态保持 `>= 12px` 间距，零重叠。

### `agent-panel`、`agent-composer`、`user-bubble` 与 `agent-tool-card`

- **`agent-panel`**：采用四周 `12px` 呼吸边距的 **内嵌悬浮玻璃卡** 形态，默认停靠展开（宽 `340px`，最小 `320px`，上限 `45vw`），停靠态与悬浮态均保留 `1px solid {colors.line}`、`{rounded.panel}`、`--tf-blur-popover` 与 `--tf-shadow-float`；停靠态通过 `--agentPush` 平滑推挤舞台与顶部居中/右上岛，悬浮态解除推挤并支持标题栏 `grab` 拖拽与边缘缩放；两种形态均**不因点击画布外部自动关闭**（停靠态由关闭键收起，悬浮态同时支持 `Esc` 收起）。边缘 `5–6px` 缩放手柄支持鼠标拖拽与方向键 `16px` 步进键盘调节（`role="separator"`）。
- **消息流与 `user-bubble`**：虚拟滚动列表，每条消息水平内边距 `12px`。用户消息使用微透苹果蓝毛玻璃气泡（圆角 `13px 13px 4px 13px`、内边距 `10px 12px`、底色 `color-mix(in srgb, var(--tf-accent) 14%, var(--tf-bubble))`、描边 `color-mix(in srgb, var(--tf-accent) 28%, var(--tf-bubble-border))`、顶部 `1px` 微高光）；Agent 回复直接排版在面板表面上，**不使用气泡卡片**，Markdown 正文 `13px / 1.6`。空会话展示欢迎头 + 快捷建议项。
- **`agent-tool-card`**：工具调用折叠卡与交互式提问卡片（`questionCard.vue`）/ 画布聚焦卡片（`nodeFocusCard.vue`）；内嵌底色 `{colors.inset}`、细分隔线 `{colors.line-soft}`、圆角 `{rounded.md}`，错误态状态字与代码框切 `{colors.danger}`，纯文本输出限高 `240px` 内滚。
- **`agent-composer`**：底部输入区，圆角 `{rounded.panel}`、底色 `{colors.inset}`、边框 `1px solid {colors.line}`（`:focus-within` 切 `{colors.accent}` + `0 0 0 3px {colors.accent-soft}`），支持顶部 `8px` 手柄上下拉高、附件拖拽、`@` 引用胶囊标签（`{colors.accent-soft}` + 主色字）与右下角 `32×32px` 圆形发送按钮（`{colors.cta}` / `{colors.on-cta}`）。

### `settings-dialog`

- **用途**：全局与账号级设置中心（个人账号、界面设置、常规与快捷键、文本模型供应商、媒体模型供应商、技能管理、FFmpeg、个性化，以及仅管理员可见的用户与系统管理）。
- **解剖与尺寸**：`width: min(1080px, calc(100vw - 32px))`、主体高 `min(680px, calc(100dvh - 150px))`，圆角 `var(--tf-r-dialog)`，毛玻璃底 `--tf-glass-elevated` + `--tf-blur-popover`，边框 `1px solid {colors.line-strong}`，阴影 `--tf-shadow-modal`。顶部 `16px 24px` 标题栏（`16px / 600` 标题 + 胶囊式 `更改会自动保存` 提示）；主体双列网格 `212px minmax(0, 1fr)`——左栏 `--tf-glass-bar`、菜单项圆角 `var(--tf-r-control)`、激活态 `[aria-pressed="true"]` 挂载 `motion-v` `layoutId` 弹簧滑块（`{colors.accent-soft}` / `{colors.accent}`），侧栏按钮 `:focus-visible` 使用 `outline-offset: -2px` 避免被滚动容器裁切；右栏独立滚动（`padding: 22px 28px 0`，底部留白 `50px`），切换采用轻弹淡入淡出过渡。

## Do's and Don'ts

- **Do（品牌唯一性）**：所有用户可见字标、标题、空状态、版权与导出文件一律使用 `TakeOne`；Logo 严格复用 `packages/assets/logo.svg`、`packages/assets/logoBadge.svg` 与 `apps/web/public/favicon.*`。
- **Don't（品牌回退与反色）**：严禁在任何用户可见文案或设计稿中出现历史旧品牌名（见 `AGENTS.md` 品牌与命名基准声明）；严禁对 Logo 使用 `filter: invert(1)` 反色或私自改色重绘。
- **Do（单一苹果蓝焦点 CTA）**：每个操作区保留 1 个主按钮，采用高饱和苹果蓝（深色 `#0A84FF` / 浅色 `#007AFF`）配白字与顶部 `1px` 镜面内高光；焦点环与关键激活态同源。
- **Don't（滥用彩色渐变与大面积类型色）**：不在首页项目卡/模板卡铺设杂乱彩色渐变占位封面；不得把文本/图像/视频/音频 4 类语义色铺作大面积装饰背景；不得给用户生成的图片/视频预览叠加主题滤镜。
- **Do（桌面优先约束）**：所有布局、设计稿与验收以 `1280–2560px` 桌面浏览器为准；窄桌面窗口仅做面板收起、宽度压缩或双栏堆叠。
- **Don't（移动端与桌面壳禁令）**：严禁制作手机样机设计稿（如 `390×844`），严禁编写 `@media (max-width: 767px)` 等手机专属布局或触控尺寸覆写，严禁设计桌面客户端下载入口或宿主目录选择器。
- **Do（分层物理动效与五维按钮手感）**：微交互与局部控件（胶囊滑块 `layoutId` 用 `springSnappy` 防连续切换过冲、侧栏指示条与轻浮层用 `springBouncy`）保留 `motion-v` 物理弹簧手感，按钮具备悬停弹簧微浮、光标追踪液态镜面高光、微磁吸、语义图标微动与点击波纹；大面积结构性布局变换（侧栏折展、工作区画布与 Agent 停靠↔悬浮/开关、项目筛选容器高度与网格↔列表切换）优先零叠卡、零越界、零过冲与低延迟，统一使用无过冲布局令牌 `--tf-ease-layout`（`cubic-bezier(0.4, 0, 0.2, 1)`）与 `--tf-dur-layout`（`360ms`），且拖拽/键盘/视口调宽保持零滞后瞬时贴边；全部动效完整响应 `prefers-reduced-motion: reduce`。
- **Don't（低效滥用与视觉噪音）**：不在超过 24 节点的大画布上对每个节点无上限开启实时 `backdrop-filter`；不使用无交互意义的循环闪烁或高饱和霓虹特效；网格圆点背景页统一复用 `pointerGlow.vue`。
- **Do（严格嵌套圆角与双轨边界）**：外容器圆角统一由 `--ui-radius` 按 `外圆角 = 内圆角 + 内边距` 派生；首页与工作台核心交互面使用轻量自研原语（`liquidButton.vue` / `springSegmented.vue` / `modelPickerButton.vue` / `motionTokens.ts`），设置/表格/复杂表单继续复用 Element Plus（全站浮层已在 `main.scss` 统一毛玻璃化）。

### UI 原语真实路径与导出速查

| 原语 / 组件 | 源码路径 | 核心导出与用途 |
| --- | --- | --- |
| 弹簧与液态表面原语 | `apps/web/src/components/ui/motionTokens.ts` | `springBouncy` / `springPanel` / `springSnappy`、`useLiquidSurface`、`prefersReducedMotion` |
| 五维液态玻璃按钮 | `apps/web/src/components/ui/liquidButton.vue` | `variant`（`primary` / `glass` / `icon` / `subtle` / `danger`，默认 `glass`）、光标追踪高光、微磁吸、语义图标微动、双主题波纹 |
| 弹簧分段胶囊 | `apps/web/src/components/ui/springSegmented.vue` | 基于 `motion-v` `LayoutGroup` + `layoutId` 的平滑形变胶囊，支持 roving tabindex 与方向键切换；若需绝对定位必须外包 slot 容器 |
| 节点按钮化模型选择器 | `apps/web/src/nodes/nodeCore/components/modelPickerButton.vue` | 胶囊按钮触发 + 毛玻璃分组弹层 + 顶部搜索（总模型数 `> 6` 时显示）+ 键盘方向键导航与焦点环，保留 `.el-select.modelSelect` 兼容 E2E |

### Web E2E 不可破坏的 DOM / ARIA 契约（v4.0 目标基线）

修改 `/workspace` 壳体、画布节点或素材库时必须保留以下契约（工作台壳体与素材库断言已同步更新 `tests/e2e/workbench.spec.ts` 与 `scripts/uiSmoke.mjs`）：

| 区域 | 必须保持的契约 | 对应测试 |
| --- | --- | --- |
| 全出血工作台与六大悬浮岛 | 顶部三岛（左上身份与画布、顶部居中模式、右上 Agent 与系统）等高 `44px` 且互不重叠；展开素材库抽屉时左下视口岛与底部居中岛间距 `>= 12px`；页面中「添加节点」按钮唯一；无重复「画布 / 文档」侧栏入口 | `tests/e2e/workbench.spec.ts`、`scripts/uiSmoke.mjs` |
| 紧凑素材库抽屉 | `aria-label="素材库"`（抽屉 region）位于左中竖岛右侧（`left: 74px, top: 68px`），关闭时通过 `v-if` + `AnimatePresence` 完成退场并从 DOM 卸载（`toHaveCount(0)`，不使用离屏 `Teleport` 保活），点击画布外部不自动关闭；紧凑卡片操作栏位于缩略图下方不遮挡中心预览 | `tests/e2e/workbench.spec.ts`、`scripts/uiSmoke.mjs` |
| 自定义全屏弹窗 Esc 分层 | 新增自定义全屏弹窗需接入 `apps/web/src/pages/workspace/floatingLayer.ts` 并标注 `data-floating-managed="true"`，或携带 `role="dialog"` / `.assetModalScrim`，避免 `Esc` 穿透误关底层抽屉 | `tests/workspace/floatingShell.test.ts`、`scripts/uiSmoke.mjs` |
| 内嵌停靠/悬浮 Agent | `aside[aria-label="AI 对话"]` 默认停靠展开且四周留 `12px` 边距，支持停靠↔悬浮切换，点击画布外部不自动关闭 | `tests/e2e/workbench.spec.ts` |
| 生成节点 `promptCard` | 模型选择保留 `.promptCard .el-select.modelSelect` 且文本含模型名；输入区保留 `[contenteditable='true']`；生成按钮保留精确 `aria-label`（`生成视频` / `生成图片` / `生成音频` / `生成` / `停止生成`） | `tests/e2e/comfyui*.spec.ts` |

## Responsive Behavior

本产品**仅支持桌面浏览器**，所有断点均为桌面窗口宽度/高度区间，按从宽到窄覆盖全部有效桌面视口，无间隙且不含手机断点。

### 桌面视口区间矩阵（`Measured` 源码断点 + `Recommended` 兜底规则）

| 视口区间（含边界规则） | 来源 | 适用页面 | 边距与容器约束 | 列数与面板形态 | 导航与溢出策略 |
| --- | --- | --- | --- | --- | --- |
| `> 1920px`（最高参考 `2560px`） | `Measured`（`/home`） | `/home`、`/workspace`、`/login` | 首页创意区平滑扩展至 `1100px`、项目区至 `1400px`；登录页 `--padX` 封顶 `56px` | 首页项目网格自动增至 `4–5` 列（`minmax(248px, 1fr)`）；工作台全出血悬浮岛 + 停靠 Agent + 素材库抽屉全展开宽裕；登录页维持 `61.8% / 38.2%` | 无横向溢出；画布无限延展 |
| `1280px – 1920px`（**主设计区间**） | `Measured` | 全站 | 首页创意区 `860px`、项目区 `1080px`、页边 `32–40px`；工作台四周留白 `12–18px` | 首页模板 `3` 列、项目 `3–4` 列；工作台六大悬浮岛 + 默认停靠 Agent `340px` + 按需抽屉 `360px`（底部两岛动态保持 `>= 12px` 间距）；设置弹窗 `1080px` | 所有主功能默认可见，无遮挡与横向滚动 |
| `1101px – 1279px` | `Recommended` | `/workspace`、`/home`、设置弹窗 | 设置弹窗自动收缩为 `calc(100vw - 32px)` | 优先压缩可调抽屉/Agent 宽度并动态推移底部居中岛防碰撞；首页项目网格自然减至 `3` 列 | 保持桌面完整功能，不换行折断悬浮岛 |
| `980px – 1100px`（`@media (max-width: 1100px)`） | `Measured`（`/workspace`、`/home`）+ `Recommended` | `/workspace`、`/home`、`/login` | 保持桌面边距 | 左上岛项目名自动省略收窄；首页项目网格固定 `2` 列；推荐将右侧 Agent 或左侧素材库抽屉切为互斥展开以保障画布宽度 | 登录页仍维持双栏；工作台隐藏溢出文本为省略号 |
| `901px – 979px`（`@media (max-width: 979px)`） | `Measured`（`/login`） | `/login` | 登录页取消黄金分割改为纵向双栏堆叠，隐藏 4 节点创作链路卡片，表单列宽 `min(400px, 100%)` | 单列纵向排列；若同时满足 `max-height: 719px`，左栏压缩为单行横向品牌带（隐藏眉标、副文案、链路与页脚），首屏让给表单 | 整页纵向自然滚动，绝不裁切表单字段 |
| `<= 900px`（`@media (max-width: 900px)`） | `Measured`（`/workspace`）+ `Recommended` | `/workspace` | 左上岛收缩仅保留徽标与短标题 | 不强行重排节点画布；`Recommended` 在 `< 900px` 时显示轻量横幅提示「建议在 1280px 以上桌面浏览器中使用」 | 保持基础可操作，禁止进入手机形态重排 |
| 短屏高度 `<= 660px` / `<= 539px` | `Measured`（`/login`） | `/login` | `<= 660px` 缩减 `--padY: 22px`、`--gapY: 13px`，隐藏眉标与链路脚注；`<= 539px` 解除 `min-height: 100dvh` 限制 | 保留全部表单输入与提交按钮完整可见 | 允许整页自然纵向滚动 |

## Iteration Guide

下游 Agent 按以下顺序基于本文档落地新页面或重构组件：

1. **接入语义令牌**：直接引用 `apps/web/src/assets/main.scss` 的 `--tf-*` 与桥接后的 `--el-*` / `--td-*` 变量，严禁硬编码十六进制色值（品牌渐变与既定封面渐变例外除外）；确认深色（`html.dark`）与浅色（`html:root`）双主题均无需改结构即可可读。
2. **搭建页面骨架**：按 `Layout` 章节选择对应模板——工作台扩展嵌入四区结构、独立内容页参照 `/home` 或 `/hello` 的居中容器宽度、全屏叙事页参照 `/login` 的 `61.8% / 38.2%` 分栏并接入 `pointerGlow.vue`。
3. **组装核心组件**：套用 YAML `components` 定义的尺寸、圆角、边框与阴影层级；每个操作区严格控制最多 1 个 `button-primary`；统一使用 `@tabler/icons-vue` 图标并遵守小驼峰命名与 `<template> → <script> → <style>` 顺序（见 `AGENTS.md`）。
4. **补齐交互与可访问状态**：覆盖 `hover`、`active`、`:focus-visible`（`2px solid {colors.accent}`）、`disabled`、`loading`、空状态、长文本截断/换行与 `prefers-reduced-motion: reduce`。
5. **验收清单（桌面浏览器实测）**：
   - `1440×900`（深色 + 浅色）：检查品牌名均为 `TakeOne` 且 Logo 未反色；检查顶部三岛等高 `44px` 对齐、左中竖岛 `48px`、Agent 内嵌停靠 `340px`（`12px` 边距）、展开素材库抽屉 `360px` 时底部两岛间距 `>= 12px`、文档模式安全区零遮挡与指针蓝光圆点对齐无漂移。
   - `1920×1080` 与 `2560×1440`：检查首页创意区（`860px → 1100px`）和项目区（`1080px → 1400px`）平滑扩展，项目网格自动增加列数且无横向滚动条。
   - `1280×720` 与 `1024×768`：检查工作台抽屉与停靠 Agent 并存时底部两岛防碰撞、左上岛省略、画布与 Agent 不互相遮挡；检查 `/login` 在 `1280×720`（双栏）、`1024×640`（短屏隐藏眉标与链路注）与 `960×680`（顶部横向品牌带）下全部表单字段和按钮可完整操作。
   - 键盘与无障碍检查：Tab 遍历主要按钮、输入框、分段控件、设置侧栏与 Agent 缩放手柄，确认焦点环清晰可见；在系统开启「减少动态效果」时确认动画与指针圆点动态层全部静默。

## Known Gaps

本次规范基于 `apps/web` 全量核心样式源码与既有设计文档提炼，**未执行无头浏览器实时 `getComputedStyle` 运行期采样**；以下源码现实现状与设计目标的差异需在后续迭代中逐步对齐：

1. **节点玻璃分级、输入弹窗层次与全站浮层闭环（Phase 2 & 3 已落地）**：
   - 源码现状：`nodeSkeleton.vue` 默认宽 `248px`，本体采用 `<= 24` 节点轻量真毛玻璃 / `> 24` 节点模拟玻璃动态分级 + 无网格全出血媒体展示 + 苹果蓝选中光环；底部 `.promptCard` 采用外层磨砂卡 + 内层凹陷提示词盒 + 按钮化 `modelPickerButton` 胶囊 + 胶囊参数按钮 + 苹果蓝发光 `开始生成` 胶囊主按钮；画布背景点阵使用 `gap=20` 与 `--tf-dot-color`；设置中心（`settings/index.vue`）、全局 Element Plus 浮层（`el-dialog` / `el-dropdown` / `el-popover` / `el-select` / `el-message-box` / `el-message`）以及工作台弹层（`groupNode` / `nodeSearch` / `quickOpen` / `workspaceSearch` / `openWithDialog`）均已统一 macOS 毛玻璃与轻弹润交互。
2. **窄桌面窗口下的工作台降级与 Agent 自动抽屉**：
   - 源码现状：`floatingAgent.vue` 在 `<= 1100px` 时尚未自动将 `docked` 切换为悬浮抽屉；`workspace/index.vue` 在 `<= 900px` 时仅收窄侧栏至 `208px` 并隐藏项目面包屑，尚未渲染「建议使用桌面大屏」提示条。
   - 规范实现值（`Recommended`）：下游重构工作台响应式时，按 `Responsive Behavior` 表格在 `<= 1100px` 默认自动折叠或转悬浮 Agent，在 `<= 900px` 展示可关闭的轻量宽度提示。
3. **Element Plus / TDesign 组件焦点环与字号微调一致性**：
   - 源码现状：`login/index.vue`、`home/index.vue`、`workspace/index.vue`、`liquidButton.vue`、`springSegmented.vue`、`modelPickerButton.vue` 与 `settings/index.vue`（侧栏采用 `outline-offset: -2px` 防滚动容器裁切）均已显式声明 `:focus-visible { outline: 2px solid var(--tf-accent) }`，部分旧第三方表单内部仍沿用框架默认焦点轮廓或 `14px` 控件字号。
   - 规范实现值（`Recommended`）：所有新增交互控件统一补齐 `outline: 2px solid var(--tf-accent); outline-offset: 2px`（溢出裁剪滚动容器内允许 `-2px` 例外），常规控件正文统一收敛至 `13px`。
4. **运行期动态对比度与自定义主色校验**：
   - 现状：`uiSettings.primaryColor` 允许任意 6 位 Hex，尚未在运行时计算与 `--tf-panel` / `--tf-bg` 的 WCAG 对比度。
   - 规范实现值（`Recommended`）：默认主色深浅映射（深色 `#0A84FF` / 浅色 `#007AFF`）作为基线；后续如需开放高自由度取色，建议对自定义主色在浅/深模式下增加明度钳位。

## Design Artifacts Index

前端页面视觉与响应式实现以本节索引的现行设计稿为准；`docs/design/archive/` 为历史版本归档（只读），仅作追溯，不再作为新开发验收依据。

### 现行设计稿（`docs/design/`）

| 文件 | 用途说明 |
| --- | --- |
| [`docs/design/workspaceAssetsRedesignV4.html`](design/workspaceAssetsRedesignV4.html) | **现行 v4.0 验收原型**：全出血无顶栏六大悬浮毛玻璃岛、内嵌停靠↔悬浮 Agent、左侧可调宽紧凑素材库抽屉、文档安全区与双栏完整资产台 |
| [`docs/design/homeRedesignV3.html`](design/homeRedesignV3.html) | TakeOne v3.0 首页可折叠毛玻璃侧栏布局 + 五维液态玻璃按钮与轻弹润弹簧交互原型 |
| [`docs/design/workspaceRedesignV3.html`](design/workspaceRedesignV3.html) | v3.0 历史参考原型（工作区与画布节点玻璃分级，工作台壳体与资产库已被 V4 替代） |
| [`docs/adr/0006-macos-glass-ui-and-motion-architecture.md`](adr/0006-macos-glass-ui-and-motion-architecture.md) | macOS 毛玻璃性能分层、双轨 UI 组件边界与 `motion-v` 物理动效架构决策 |
| [`docs/design/loginRedesignV2.html`](design/loginRedesignV2.html) | 登录页 v2「双栏叙事」视觉设计稿（`61.8% / 38.2%` 黄金分割、4 节点创作链路） |
| [`docs/design/loginResponsiveV2.html`](design/loginResponsiveV2.html) | 登录页 v2 桌面分辨率（`1280–2560px`）与 `80%–150%` 浏览器缩放适配规则 |
| [`docs/design/loginPrototype.html`](design/loginPrototype.html) | 登录页 v2 交互与响应式参考原型 |

- 登录与注册在右栏切换；设计稿中的邮箱示例统一替换为「用户名」与「请输入用户名」；忘记密码提示统一为「请联系系统管理员在后台重置密码」。

### 历史归档（`docs/design/archive/`，只读）

| 文件 | 归档说明 |
| --- | --- |
| [`docs/design/archive/loginOptions.html`](design/archive/loginOptions.html) | 登录页 v1.0 四方案评审稿 |
| `docs/design/archive/homeRedesign.*`、`workspaceRedesign.*`、`documentRedesign.*`、`settingsRedesign.*`、`*Light.png`、`redesign.css` | TakeOne v1.0 阶段桌面端改版视觉稿与截图（未含 v1.1 多用户账号、权限与管理员后台） |
