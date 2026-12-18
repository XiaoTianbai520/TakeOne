# TakeOne 开发指南

适用于 Web 工作台、Java 后端及共享包。使用中文交流。绘制 UML 时优先使用 PlantUML 技能。

## 开发工作流

- 先理解用户目标、验收标准及真实调用链。通过代码、配置、测试核实当前行为；发现需求与实现不一致时明确指出。
- 新需求用 `grill-with-docs` 澄清业务边界；需要验证交互或状态模型时使用 `prototype`。
- 精简界面时，同时确认保留的操作入口、面板展示形态和外围布局容器。
- 能在一个会话完成的明确任务直接实施。跨会话的需求用 `to-spec`、`to-tickets`，再用 `implement` 或 `implement-spec` 实现。缺陷优先复现，复杂缺陷使用 `diagnosing-bugs`。
- 在约定的行为边界上使用 TDD，优先复用现有测试。开发结束后按风险验证并使用 `code-review` 评审变更；需要时使用 `retro` 改进开发环境。
- Agent 自主选择合理实现、抽象边界与验证方法，优先复用，兼顾完整性、可读性和现有行为。涉及产品范围、权限、兼容性、数据归属或难以撤销的决策变化时，先与用户明确方案。单个任务无需重复修改全部长期文档。
- Spec 和工单记录当前需求及验收标准。长期规则在确定或随实现变更时更新；实际行为与文档存在冲突时先核实原因，修正过时信息或确认行为变更。

## 产品与工程边界

- 品牌统一为 **TakeOne**。使用 `packages/assets/logo.svg`、`logoBadge.svg` 与 `apps/web/public/favicon.svg`、`favicon.ico`；深色背景使用底板衬托原色。保留既有代码、包作用域、环境变量、数据库及持久化格式标识符（例如 `@toonflow/*`、`toonflowCanvas`、`toonflowAgent`、`.toonflow`、`TOONFLOW_*`、`com.toonflow.server`）。交付前对改动路径检查旧品牌。
- 产品面向桌面浏览器（1280–1920px 为主）。Web 使用 Vue 3 + TypeScript，后端使用 Java 21、Spring Boot 3、AgentScope Java、PostgreSQL。开发与设计面向桌面浏览器，新增客户端形态、手机专属布局或恢复已退役的能力需先形成产品决策。
- **数据环境**：开发、联调和验证仅使用远程 PostgreSQL `192.168.1.102:5432/toonflow`，凭据通过环境变量提供。写入、迁移和集成测试使用同服务器的独立数据库或 Schema；禁止启动、连接或依赖本机数据库及嵌入式数据库。
- 保持个人与项目数据的授权边界、密钥隔离、旧数据兼容及删除确认。服务端校验所有外部输入。

## 仓库文档索引

按任务读取相关资料，源码、构建配置、迁移与测试提供可核实的当前实现。

| 资料 | 何时查阅 |
| --- | --- |
| [产品基准](docs/takeOnePrd.md) | 产品目标、范围、跨功能业务规则 |
| [领域词汇](GLOSSARY.md)、[ADR](docs/adr/) | 术语、领域边界及重要架构取舍 |
| [对象关系与领域架构](docs/objectRelationship.html) | 对象归属、模块职责、协作关系梳理与重构候选 |
| [技术概览](docs/technicalDesign.md) | 后端与全栈任务的系统结构、权限、持久化、流式运行时 |
| [接口契约](docs/apiContract.md) | HTTP 接口、鉴权、流协议或兼容性变更 |
| [设计规范](docs/design.md) | Web 页面、组件、视觉与交互 |
| [用户手册](docs/userManual.md) | 用户操作路径变化时同步维护 |
| [部署手册](docs/deploymentRunbook.md) | 发布、线上验收、回滚 |
| [历史归档](docs/archive/) | 追溯旧需求、验收细节和历史调研 |

## Web 与共享包

- 自有 TypeScript/Vue 文件、目录、变量、函数、组件绑定和模板标签使用小驼峰；DOM 类及 SCSS 选择器使用小驼峰，按 DOM 结构嵌套。类型名遵循 TypeScript 惯例。第三方导入保留原名，组件标签优先短横线，props 与具名 v-model 使用小驼峰；HTML/Vue 强制语法保留原样。Vue 区块依次为 template、script、style。
- 新增第三方裸导入或 Element Plus 组件时同步维护 `apps/web/vite.config.ts` 的预构建依赖与样式组件列表，workspace 源码包不入预构建。验证首次进入懒加载路由不触发刷新。
- 项目文件操作复用 `apps/web/src/lib/workspaceFiles.ts`。跨 await、多步操作、防抖及保存队列固定操作开始时的目录，避免切换项目后误写。显式目录为空时应报错，写入失败由调用方处理；新增文件自动编号只处理明确的同名冲突。共享包磁盘操作使用 `@toonflow/file`，完整覆盖使用 `writeAtomic`。
- 画布节点、文档扩展和助手卡片随 Web 源码发布；以现有组件和设计系统为基础设计新功能。

## Java 后端

- 遵循现有 Controller、Service、Runtime、Mapper、Entity、DTO/VO 分层及 Java 命名惯例。复用 `ApiResponse`、`GlobalExceptionHandler`、现有鉴权与异常体系。
- 数据库结构由 Flyway 迁移管理；新增变更使用新迁移。查询参数化，注意 null 更新语义与实际事务边界。配置通过 `application.yml` 和环境变量覆盖，凭据不得进入源码或日志。
- 文件操作通过 `PathSandbox` 校验授权根、真实路径、符号链接和隐藏系统目录；覆盖写入使用同目录原子替换，并发写使用同路径互斥和 SHA-256 `revision` 乐观锁。项目删除遵守托管根到项目目录的加锁顺序，保证幂等清理。
- 长耗时流保留零缓冲、心跳、取消传播及终态落库能力。复用 `UserStreamRegistry`，终态写库前处理线程中断标志，避免污染 JDBC 连接。
- 声明式媒体供应商执行 SSRF 防护和密钥脱敏；技能 ZIP 安装防路径穿越、符号链接与解压超限（20 MB）；图片导入校验魔数与体积（20 MB）。

## 测试与验证

以 `package.json` 和 Maven 配置中的实际命令为准。

- `bun run test` 快速测试，单端使用 `test:web` 或 `test:server`。
- `bun run verify` 类型检查、快速测试、构建与发布门禁。
- `bun run test:integration` 使用远程数据库隔离 Schema；Java 用例复用 `AbstractServerIntegrationTest`。
- `bun run test:e2e` 浏览器端到端测试；已有前端构建时，开发期间可用 `bun run test:e2e:built "-De2e.grep=测试名称"` 按名称筛选。`bun run verify:all` 全量验证。按变更风险选择检查，复现缺陷优先增加回归测试。
- 运行时的权限、参数、路径、并发、环境检测与供应商调试保护属于产品行为。验证后如实报告结果及未执行项。

## Agent skills

### Issue tracker

工单在 `XiaoTianbai520/TakeOne` 的 GitHub Issues 跟踪。见 [issue-tracker.md](docs/agents/issue-tracker.md)。

### Triage labels

使用五个默认分诊标签。见 [triage-labels.md](docs/agents/triage-labels.md)。

### Domain docs

使用单一上下文布局。见 [domain.md](docs/agents/domain.md)。
