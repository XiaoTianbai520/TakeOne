# TakeOne 开发指南

适用于 Web 工作台、Java 后端及共享包。使用中文交流。绘制 UML 时优先使用 PlantUML 技能。

## 开发工作流

- 先通过代码、配置与测试核实当前调用链；需求与现状冲突时明确指出。
- 新需求用 `grill-with-docs` 澄清边界，跨会话需求用 `to-spec`、`to-tickets` 拆解，复杂缺陷用 `diagnosing-bugs`。
- 前端设计、还原与视觉评审自动使用 `design-fidelity`，未安装时按[项目流程](docs/design/baselines/README.md)执行。方向未定时用 `prototype` 探索。新页、显著交互变更和重大改版先展示可运行高保真候选并等待确认，用户明确要求直接开发时除外。已有定稿直接复用其视觉组件和样式，业务冲突先核实并说明。
- **统一页面原型**：所有页面原型只在 [docs/design/TakeOne.html](docs/design/TakeOne.html) 这一份上迭代。新增页面、弹窗或交互状态都接入同一份原型，每个场景只保留一个导航入口。禁止另建分版原型或将原型输出到 `.tmp/`。[历史原型及配套素材](docs/design/archive/)仅供追溯。
- 修改 [原型源码](apps/web/prototype/) 后，在仓库根目录运行 `bun run test:prototype` 重新生成并验证统一原型，源码与 `docs/design/TakeOne.html` 一起更新。不要直接编辑生成的 HTML。原型更新不代表视觉定稿。
- 在约定的行为边界上使用 TDD，优先复用现有测试。完成后按风险验证并交由 `code-review` 对照 [CODING_STANDARDS.md](CODING_STANDARDS.md) 评审；需要改进开发环境时运行 `retro`。
- 涉及产品范围、权限、兼容性、数据归属或难以撤销的架构取舍时，先与用户确认方案。单个任务无需重复修改全部长期文档。

## 核心工程红线

- **品牌**：用户可见界面统一为 **TakeOne**（深色背景用底板衬托 `packages/assets/logo.svg`）；保留既有技术标识符（`@toonflow/*`、`toonflowCanvas`、`toonflowAgent`、`.toonflow`、`TOONFLOW_*`、`com.toonflow.server`）。
- **桌面优先**：面向 `1280–2560px` 桌面浏览器（React 19 + TypeScript / Java 21 + Spring Boot 3 + AgentScope Java + PostgreSQL），不擅自新增手机专属布局或新客户端形态。
- **数据环境**：开发、联调与集成测试仅连接远程 PostgreSQL `192.168.1.102:5432/TakeOne`（使用独立数据库或 Schema）；禁止启动、连接或依赖本机或嵌入式数据库。
- **安全与权限**：严守个人/项目数据授权边界、密钥隔离、存量业务数据保护、删除确认与服务端全量输入校验。
- **版本边界**：遵循 [ADR 0008](docs/adr/0008-current-configuration-only.md)，只接受当前配置、接口和数据格式。禁止引入旧字段别名、静默转换、运行时迁移或旧引擎回退。

## 上下文索引

| 资料 | 何时查阅 |
| --- | --- |
| [评审标准](CODING_STANDARDS.md) | 编写或评审 Web/Java 代码、样式双主题隔离、文件并发与流式安全细节 |
| [设计规范](docs/design.md) | Web 页面、组件分工、双主题、可访问性与浏览器验收 |
| [领域词汇](GLOSSARY.md)、[ADR](docs/adr/) | 术语边界与已拍板的架构取舍（如 [存储边界](docs/adr/0007-rustfs-business-files.md) 与 [当前契约](docs/adr/0008-current-configuration-only.md)） |
| [产品基准](docs/takeOnePrd.md) | 产品目标、范围与跨功能业务规则 |
| [技术概览](docs/technicalDesign.md) | 系统架构、权限模型、持久化与流式运行时 |
| [接口契约](docs/apiContract.md)、[配对契约](docs/api/) | HTTP 接口、鉴权、流协议、前后端并行配对联调与兼容性变更 |
| [发布说明](docs/releaseNotes.md) | 单入口构建、数据保留与回归复现 |
| [用户手册](docs/userManual.md)、[部署手册](docs/deploymentRunbook.md) | 用户路径变化或发布/回滚操作 |
| [线上巡检](docs/agents/operations.md)、[数据恢复](docs/dataRecovery.md) | 生产预检、验收、归属和对象完整性核对 |
| [本地启动 SOP](docs/agents/localDev.md) | 启动/重启/健康检查本地开发环境（Agent 直接运行 `bun run dev:stack`） |
| [并行开发](docs/agents/parallelDevelopment.md) | 工单依赖、工作树管理、配对契约核对、集成合并与本地草稿保护 |
| [回归验证](docs/agents/verification.md) | 按改动选测、全量验收、排查浏览器失败与留存证据 |
| [工单与领域约定](docs/agents/issue-tracker.md) | `XiaoTianbai520/TakeOne` GitHub Issues 操作；分诊标签见 [triage-labels.md](docs/agents/triage-labels.md)，领域文档布局见 [domain.md](docs/agents/domain.md) |
| [历史归档](docs/archive/) | 追溯历史需求、验收细节与旧版调研 |

## 验证与防回归要点

脚本清单以 [package.json](package.json) 为准，以下为配置不会自白的硬约束：

- **本地服务**：通过 `bun run dev:stack` 托管 Java `:3000` 与 Vite `:5173`（详见 [localDev.md](docs/agents/localDev.md)），禁止使用 `.tmp` 旧脚本或已退役的 `3002` runtime。
- **视觉自验**：改动 Web 样式或布局后须运行 `bun run build && bun run test:ui-smoke`，核对已登记基准、差异报告及 `.tmp/ui-smoke/` 双主题截图。不得自批定稿、反写基准或放宽检查。以下要求同样适用于统一原型，未安装技能时仍按本节执行，评审等级以本节为准。
- **主动验收**：L1 局部文案、样式由主 Agent 自验。组件、交互或状态布局变化至少为 L2。L2–L4 从用户目标出发，在获准的可运行页面独立探索，检查操作逻辑、视觉层级、键盘、异常与恢复。用隔离数据实测连续增删、切换返回、长值和溢出等适用状态，对比操作前后截图、尺寸、对齐和完整可见性。L3 走完整用户旅程，L4 另查跨页流程与共享组件。原型任务用统一原型实测，不因验收越界访问正式前端。
- **独立复核**：L2–L4 必须由全新上下文的 Codex 子 Agent 独立操作并做视觉与体验评审。默认按 `deepseek-delegation` 让 DeepSeek 辅助低风险交互探索，缺少能力或权限时由获准的 Codex 接管。仅使用安全可恢复的隔离环境，不碰真实业务数据，不产生付费请求。禁止委派时遵从限制并说明缺项。
- **交付门槛**：主 Agent 亲自验证。范围内明确的 P0 功能或数据风险、P1 操作逻辑问题、P2 视觉布局缺陷均须修复并复验，补自动回归或可复现清单。需求冲突、重大设计取舍先问用户。P0–P2 未解决、必测路径或必需独立评审缺失时不得宣称验收通过。P3 审美偏好仅建议。
- **远程集成与串行锁**：集成与浏览器回归仅连远程 PG 隔离 Schema（复用 `AbstractServerIntegrationTest`）与受控供应商，严禁发起真实付费生成；同一工作树内的 Maven 构建/测试必须经 `scripts/maven.mjs` 串行排队。验证后如实报告通过项与未执行项。
