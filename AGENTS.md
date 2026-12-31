# TakeOne 开发指南

适用于 Web 工作台、Java 后端及共享包。使用中文交流。绘制 UML 时优先使用 PlantUML 技能。

## 开发工作流

- 先通过代码、配置与测试核实当前调用链；需求与现状冲突时明确指出。
- 新需求用 `grill-with-docs` 澄清边界，跨会话需求用 `to-spec`、`to-tickets` 拆解，复杂缺陷用 `diagnosing-bugs`。
- 前端设计、还原与视觉评审按[项目流程](docs/design/baselines/README.md)执行。方向未定时用 `prototype` 探索。新页、显著交互变更和重大改版先展示可运行高保真候选并等待确认。已有明确确认或用户要求直接开发时无需重复确认。
- **先审查原型**：从用户目标、操作成本和真实数据形态判断原型是否合理。设计和正式开发中的视觉判断用 `design-taste-frontend` 辅助。复用定稿组件与样式，遵守 TakeOne 设计语言、业务规则、核心流程、明确确认的细节和精确还原范围。原型与需求冲突或需改变已确认决策时，立即说明双方做法、使用影响和建议，待用户明确裁决再改冲突部分。其余工作继续。
- **主动优化**：在上述约束内，可直接优化有具体收益的局部布局、层级、排列、比例和密度，用前后证据验证。范围内明确的错位、遮挡、溢出、焦点、滚动和反馈问题必须主动修复。原型与成品共享组件或截图一致也要独立验证可用性。纯审美偏好仅建议。
- **统一页面原型**：所有页面原型只在 [docs/design/TakeOne.html](docs/design/TakeOne.html) 这一份上迭代。新增页面、弹窗或交互状态都接入同一份原型，每个场景只保留一个导航入口。禁止另建分版原型或将原型输出到 `.tmp/`。[历史原型及配套素材](docs/design/archive/)仅供追溯。
- 将已验证且适用于原型的改进在授权范围内同步到统一原型。修改[原型源码](apps/web/prototype/)或影响原型的共享组件、样式后，在仓库根目录运行 `bun run test:prototype` 重新生成并验证，源码与 `docs/design/TakeOne.html` 一起更新。不要直接编辑生成的 HTML。原型更新不代表视觉定稿。
- 在约定的行为边界上使用 TDD，优先复用现有测试。完成后按风险验证并交由 `code-review` 对照 [CODING_STANDARDS.md](CODING_STANDARDS.md) 评审；需要改进开发环境时运行 `retro`。
- 涉及产品范围、权限、兼容性、数据归属或难以撤销的架构取舍时，先与用户确认方案。单个任务无需重复修改全部长期文档。

## 核心工程红线

- **品牌**：用户可见界面统一为 **TakeOne**（深色背景用底板衬托 `packages/assets/logo.svg`）；保留既有技术标识符（`@toonflow/*`、`toonflowCanvas`、`toonflowAgent`、`.toonflow`、`TOONFLOW_*`、`com.toonflow.server`）。
- **桌面优先**：面向 `1280–2560px` 桌面浏览器（React 19 + TypeScript / Java 21 + Spring Boot 3 + AgentScope Java + PostgreSQL），不擅自新增手机专属布局或新客户端形态。
- **数据环境**：开发、联调与集成测试仅连接远程 PostgreSQL `192.168.1.102:5432/TakeOne`（使用独立数据库或 Schema）；禁止启动、连接或依赖本机或嵌入式数据库。
- **安全与权限**：严守个人/项目数据授权边界、密钥隔离、存量业务数据保护、删除确认与服务端全量输入校验。
- **版本边界**：遵循 [ADR 0008](docs/adr/0008-current-configuration-only.md)，只接受当前配置、接口和数据格式。禁止引入旧字段别名、静默转换、运行时迁移或旧引擎回退。

## 存量数据改动

- 立项时逐项列出 SQL、配置、画布 JSON、正文和原件、对象键、媒体绑定与权限的读写方及历史数据影响。无 SQL 变更也要判断。跨工单由主 Agent 确认共用基线、迁移负责人和验收顺序。
- 按[数据核验与恢复](docs/dataRecovery.md)先只读盘点，再用合成样本运行 `bun run ops:rehearse`。未能读取存量时停止切换，单列离线迁移、双备份、回退和逐项目验证，获得授权后再操作。禁止用本机启动触发共享库迁移。
- 交付时分别说明代码回归、存量可读性及正式切换状态。按[关单规则](docs/agents/issue-tracker.md)登记证据和阻塞项。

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
| [并行开发](docs/agents/parallelDevelopment.md) | 并行任务默认用独立工作树，核对依赖、配对契约、交付基线与本地草稿 |
| [回归验证](docs/agents/verification.md) | 局部交互与异步回归、按改动选测、最终提交验收、浏览器排障与证据 |
| [工单与领域约定](docs/agents/issue-tracker.md) | `XiaoTianbai520/TakeOne` GitHub Issues 操作；分诊标签见 [triage-labels.md](docs/agents/triage-labels.md)，领域文档布局见 [domain.md](docs/agents/domain.md) |
| [历史归档](docs/archive/) | 追溯历史需求、验收细节与旧版调研 |

## 验证与防回归要点

脚本清单以 [package.json](package.json) 为准，以下为配置不会自白的硬约束：

- **本地服务**：通过 `bun run dev:stack` 托管 Java `:3000` 与 Vite `:5173`（详见 [localDev.md](docs/agents/localDev.md)），禁止使用 `.tmp` 旧脚本或已退役的 `3002` runtime。
- **视觉自验**：改动 Web 样式或布局后运行 `bun run build && bun run test:ui-smoke`，检查 `.tmp/ui-smoke/` 双主题截图、已登记基准和差异报告。不得自批定稿、反写基准或放宽检查。
- **操作验证**：主 Agent 在获准页面实测受影响的操作和关键状态，检查布局、焦点和异常恢复。共享组件改动还要检查受影响的其他入口。原型任务只测统一原型。使用可恢复的隔离数据，不碰真实业务数据，不发起付费请求。
- **修复与交付**：修复范围内明确的功能、数据、交互和布局问题，补回归测试或复现步骤并亲自复验。说明验证结果和未覆盖项。仍有明确缺陷或必测路径未验证时，不得宣称验收通过。纯审美偏好仅作建议。
- **远程集成与串行锁**：集成与浏览器回归仅连远程 PG 隔离 Schema（复用 `AbstractServerIntegrationTest`）与受控供应商，严禁发起真实付费生成；同一工作树内的 Maven 构建/测试必须经 `scripts/maven.mjs` 串行排队。验证后如实报告通过项与未执行项。
