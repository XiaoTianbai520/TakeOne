# TakeOne 开发指南

适用于 Web 工作台、Java 后端及共享包。使用中文交流。绘制 UML 时优先使用 PlantUML 技能。

## 开发工作流

- 先通过代码、配置与测试核实当前调用链；需求与现状冲突时明确指出。
- 新需求用 `grill-with-docs` 澄清边界；交互或视觉方案先用 `prototype` 验收再写源码；跨会话需求用 `to-spec`、`to-tickets` 拆解；复杂缺陷用 `diagnosing-bugs`。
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
| [接口契约](docs/apiContract.md) | HTTP 接口、鉴权、流协议或兼容性变更 |
| [发布说明](docs/releaseNotes.md) | 单入口构建、数据保留与回归复现 |
| [用户手册](docs/userManual.md)、[部署手册](docs/deploymentRunbook.md) | 用户路径变化或发布/回滚操作 |
| [线上巡检](docs/agents/operations.md)、[数据恢复](docs/dataRecovery.md) | 生产预检、验收、归属和对象完整性核对 |
| [本地启动 SOP](docs/agents/localDev.md) | 启动/重启/健康检查本地开发环境（Agent 直接运行 `bun run dev:stack`） |
| [历史归档](docs/archive/) | 追溯历史需求、验收细节与旧版调研 |

## 验证与防回归提示

具体脚本以 [package.json](package.json) 和 Maven 配置为准，开发期常用注意事项：

- **本地启动（Agent）**：在受管后台作业运行 `bun run dev:stack`，等待 `[dev] stack ready`；只查状态用 `bun run dev:status`。脚本托管 Java 后端 `:3000` 与 Vite 前端 `:5173`，详见 [本地启动 SOP](docs/agents/localDev.md)；不要使用 `.tmp` 旧脚本或旧的 `3002` runtime。
- **快速机械与类型校验**：改 Web 后优先运行 `bun run check:web`（React 单入口、依赖、品牌与术语）和 `bun run --cwd apps/web typecheck`；收尾前跑 `bun run verify`。
- **免后端 UI 视觉自验**：改完 Web 样式或布局后，执行 `bun run build && bun run test:ui-smoke` 校验深/浅主题下的关键几何断言，并人工检查 `.tmp/ui-smoke/` 截图后再交付。
- **端到端与集成测试**：`bun run test:integration` 使用远程 PG 隔离 Schema及隔离的对象前缀（Java 用例复用 `AbstractServerIntegrationTest`）；已有构建时可用 `bun run test:e2e:built "-De2e.grep=测试名称"` 按名称筛选。同一工作树内的 Maven 构建与测试串行执行。用受控供应商做回归，不发起真实付费生成。验证后如实报告结果与未执行项。

## Agent skills

- **Issue tracker**：工单跟踪于 `XiaoTianbai520/TakeOne` 的 GitHub Issues，见 [issue-tracker.md](docs/agents/issue-tracker.md)。
- **Triage labels**：使用五个默认分诊标签，见 [triage-labels.md](docs/agents/triage-labels.md)。
- **Domain docs**：使用单一上下文布局，见 [domain.md](docs/agents/domain.md)。
