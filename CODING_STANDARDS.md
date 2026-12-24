# TakeOne 代码评审标准

本文件专供 `code-review` 阶段对照评审。机械可校验规则（Vue SFC 区块顺序、Vite 预构建清单、Element Plus 样式清单、用户可见旧品牌词、素材库禁用旧术语 `档案`/`待整理`、`assetPrototype` 残留引用、`<Motion>` 与 CSS `translateX(-50%)` 同元素冲突）已由 `bun run check:web` 自动拦截，此处仅保留需要工程判断的评审标准。

## Web 与共享包

### 视觉保真、样式隔离与双主题
- **原型保真**：存在已确认的 `docs/design/*.html` 交互原型时，Vue 实现必须忠实还原材质层级、控件形态与弹簧手感，不得为求稳妥而静默退回平铺卡片或裸 Element Plus 控件。
- **跨组件层叠隔离**：对复用组件（如 `springSegmented.vue`）施加绝对定位时，通过外层 slot 容器定位而非直接覆盖子组件根类；为兼容 E2E 选择器复用第三方语义类（如 `.el-select`）时，显式重置其默认盒模型（如 `width: auto`），防止撑开相邻布局。
- **双主题对比度**：非主色背景上的边框、悬停态、点击波纹与柔和底色使用 `--tf-*` 语义令牌或 `color-mix(in srgb, var(--tf-text) ...)`，确保深色旗舰与浅色兼容主题均有清晰对比度。
- **毛玻璃性能与无障碍动效**：画布节点本体遵守 [ADR 0006](docs/adr/0006-macos-glass-ui-and-motion-architecture.md) 的 `<= 24` 节点动态分级策略，不对大规模画布逐节点无上限开启实时 `backdrop-filter`；新增动效完整响应 `prefers-reduced-motion: reduce`。
- **DOM/ARIA 契约兼容**：修改工作台壳体、素材库或生成节点 `promptCard` 时，对照 [docs/design.md](docs/design.md) 中的 E2E 契约表核查贴边几何、卸载行为、语义类与 `aria-label`。

### 命名、文件操作与架构复用
- **命名与嵌套**：自有 TypeScript/Vue 文件、目录、变量、函数、组件绑定、模板标签、DOM 类及 SCSS 选择器使用小驼峰，SCSS 按 DOM 结构嵌套；第三方导入保留原名，第三方组件标签优先短横线，props 与具名 `v-model` 使用小驼峰。
- **项目文件并发安全**：复用 `apps/web/src/lib/workspaceFiles.ts`。跨 `await`、多步操作、防抖及保存队列必须在操作开始时固定目录引用，防止切换项目后误写；显式目录为空直接报错；写入失败交由调用方处理；新增文件自动编号仅处理明确同名冲突；共享包磁盘完整覆盖使用 `@toonflow/file` 的 `writeAtomic`。
- **桌面端边界**：所有页面面向 `1280–2560px` 桌面浏览器；未形成产品决策前不引入手机端专属布局或新客户端壳体。

## Java 后端

### 分层、数据与事务
- **分层与异常处理**：遵循现有 Controller、Service、Runtime、Mapper、Entity、DTO/VO 分层及 Java 命名惯例，复用 `ApiResponse`、`GlobalExceptionHandler` 与现有鉴权体系。
- **数据库与配置**：结构变更使用新 Flyway 迁移；SQL 严格参数化，明确 null 更新语义与实际事务边界；凭据仅通过环境变量注入，绝不进入源码、测试夹具或日志。
- **数据环境红线**：开发、联调与集成测试仅连接远程 PostgreSQL `192.168.1.102:5432/toonflow`（使用独立库或 Schema），禁止启动或依赖本机/嵌入式数据库。

### 安全、并发与流式运行时
- **文件系统与并发锁**：所有磁盘路径经 `PathSandbox` 校验授权根、真实路径、符号链接与隐藏系统目录；覆盖写使用同目录原子替换、同路径互斥锁与 SHA-256 `revision` 乐观锁；项目删除严格遵守「托管根 → 项目目录」加锁顺序，确保幂等清理。
- **长耗时流式响应**：保持零缓冲、心跳、取消传播与终态落库能力；复用 `UserStreamRegistry`，终态写库前清理线程中断标志，避免污染 JDBC 连接池。
- **外部输入与边界防护**：服务端校验全部外部输入；声明式媒体供应商执行 SSRF 防护与密钥脱敏；技能 ZIP 安装防路径穿越、符号链接与解压超限（20 MB）；图片导入校验魔数与体积（20 MB）；严守个人与项目数据授权边界、密钥隔离、旧数据兼容与删除确认。
