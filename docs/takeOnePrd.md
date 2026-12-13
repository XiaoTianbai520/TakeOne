# TakeOne 产品需求文档（PRD）与工程交付标准（v1.3 去路径化资产库与逻辑创作对象版）

> **文档版本**：`v1.3.0`（基于 `v1.2.0` AgentScope Java 单后端基线与已归档的 [`takeOnePrdV1.0.md`](archive/takeOnePrdV1.0.md) 演进）
> **最后更新**：`2026-12-13`
> **状态**：正式生效（Active Baseline — 指导研发、契约修订与验收）
> **品牌基准**：产品品牌名唯一为 **TakeOne**（Logo 资产见 `packages/assets/logo.svg` 与 `packages/assets/logoBadge.svg`）。正文所有产品名、页面文案、Agent 名称一律为 `TakeOne`；历史代码与基础设施标识符（`@toonflow/*`、`TOONFLOW_DATA_DIR`、`toonflowCanvas`、数据库 `toonflow`、Java 包 `com.toonflow.server`）按 [`AGENTS.md`](../AGENTS.md) 约定保持不变，**新增标识符一律不再使用旧品牌词根**。
> **配套基准文档**：
> - 历史 v1.0 基线归档：[`docs/archive/takeOnePrdV1.0.md`](archive/takeOnePrdV1.0.md)
> - 接口契约规范：[`docs/apiContract.md`](apiContract.md)（`v1.4.0`，含 `DEC-17` 去路径化资产库与逻辑对象接口契约）
> - 资产库专题 PRD 与工程技术规范：[`docs/assetLibraryPrd.md`](assetLibraryPrd.md)、[`docs/assetLibrarySpec.md`](assetLibrarySpec.md)（`v1.2.1`）
> - 视觉设计规范与登录设计稿：[`docs/design.md`](design.md)（含全部设计稿索引）、[`docs/design/loginRedesignV2.html`](design/loginRedesignV2.html)（登录页 v2「双栏叙事」）、[`docs/design/loginResponsiveV2.html`](design/loginResponsiveV2.html)（分辨率与浏览器缩放适配规则）、[`docs/design/loginPrototype.html`](design/loginPrototype.html)（响应式原型）；历史方案评审归档见 [`docs/design/archive/`](design/archive/)
> - 用户操作手册：[`docs/userManual.md`](userManual.md)（面向终端用户的界面操作说明，已同步双层资产库与逻辑工作台交互）

| 版本号 | 日期 | 变更摘要 |
| :--- | :--- | :--- |
| `TakeOne v1.0`（已归档） | `2026-12-02` | 完成初始多端协同底座、7 大内聚画布节点、5 大文档扩展、Agent 工具与服务端托管工作区闭环，归档至 `docs/archive/takeOnePrdV1.0.md` |
| `v1.1.0` | `2026-12-02` | 新增**多用户账号体系与多用户项目协作管理**：极简用户名+密码注册登录、系统管理员后台、用户级完全独立的模型算力与个人空间隔离、项目三级协作权限（`Owner` / `Manager` / `Editor`） |
| `v1.2.0` | `2026-12-12` | **架构收敛为纯 `Vue 3 + Spring Boot 3 (Java 21 + AgentScope Java) + PostgreSQL 16` 单后端**：引入 AgentScope Java 2.x 接管主 Agent 运行时与短剧 Multi-Agent 并行/流水线编排（`scriptwriter` / `prompt_designer` / `canvas_director` / `post_editor`），会话与长期记忆入库（`V3`）；以声明式 HTTP JSON 模板 + SSRF 防护 + PostgreSQL 异步媒体任务状态机（`V4`）取代 `node:vm` 任意脚本执行；下线 Bun `apps/agentRuntime`（归档至 `legacy/bun-agent-runtime`）并默认关闭磁盘快照双写 |
| `v1.3.0` | `2026-12-13` | **彻底去路径化与双层可视化资产库重构（`V5` + `DEC-17`）**：以逻辑创作对象（`workspace_canvas` / `workspace_document`）和双层资产库（项目共享资产 + 个人私有资产，配内容哈希去重受管对象存储 `storage_object`、5 层虚拟文件夹、5 大短剧预设标签 + 自定义标签、画布引用索引 `asset_canvas_ref`、30 天回收站与批量 ZIP 下载）全面替代原工作区物理文件树；媒体生成、视频截帧、FFmpeg 成片与 Agent 四大工具包全部切换为 `projectId` + `assetId` / `docId` 逻辑标识，彻底下线旧 `/api/workspaces/files/*` 与旧路径版 `/api/assets/*` 接口；新增存量项目幂等迁移器与管理员触发接口 |

> [!IMPORTANT]
> **工程基准继承与演进声明**
> 1. **基线继承**：`TakeOne v1.0/v1.1` 中已建成的核心创作能力与多用户 RBAC 隔离——无限画布 7 大内聚节点、文档工作台 5 大扩展、画布与提问反向 RPC、FFmpeg 成片合成、三类流式协议及 SHA-256 `revision` 乐观锁——在 `v1.3` 中**完整保留且不退化**。
> 2. **v1.2 单后端收敛**：彻底消除双语言运行时分裂与 `DataSnapshotSyncService` 磁盘双写包袱，所有智能体推理、多智能体编排、声明式媒体生成与异步任务均在 `apps/server`（JDK 21 虚拟线程）内原生执行并直读写 PostgreSQL 16。
> 3. **v1.3 资产库与去路径化（DEC-17）**：全站页面、路由（`/assets`、`/workspace/:projectId`）、REST 接口与 Agent 工具 100% 移除服务器物理目录 `directory` 与相对路径 `path`，媒体文件统一落盘于受管对象存储 `data/objects/` 并通过逻辑 ID 鉴权与 Range 流式访问；详细产品需求与工程契约见 [`docs/assetLibraryPrd.md`](assetLibraryPrd.md) 与 [`docs/assetLibrarySpec.md`](assetLibrarySpec.md)。
> 4. **系统运维边界（DEC-15）**：FFmpeg 运行方式由部署统一指定。系统管理员在 Web 设置中管理下载并查看诊断，普通成员查看可用状态，依赖缺失只反馈给发起方。媒体供应商在线调试器仅供系统管理员使用，个人供应商仍遵循 U3 的归属规则。账号封禁须走管理 API 以触发 `UserStreamRegistry.abortAll()` 即时断流。

---

## 第一部分：v1.1 产品战略与边界约束（6W 核心决策）

### 1. 为什么做（Why）

#### 1.1 当前 v1.0 单用户无鉴权形态在实际部署中的核心痛点
1. **服务暴露零身份防线**：v1.0 无登录鉴权，一旦部署在工作室局域网或云服务器，任何能访问端口的人均可直接读写所有剧本项目、查看或篡改模型配置、调用高成本视频生成接口。
2. **多人共用导致算力混用与个人环境互相覆盖**：
   - 多名创作者共用同一实例时，无法各自绑定独立的 LLM / 视频模型 API Key，导致算力费用无法分清归属；
   - 界面主题、画布快捷键、Agent 长期记忆（`memory.md`）、行为准则（`AGENTS.md`）、个人积累的跨项目素材与自定义技能全混在一份全局配置里，一人修改全员被动生效。
3. **项目无归属隔离、多人协作缺权限边界**：
   - 所有项目平铺在同一个无主列表，个人私有剧本无法保密，误删他人项目无权限拦截；
   - 多名编导/分镜师合做一部短剧时，缺乏明确的「所有者 / 项目管理员 / 编辑者」职责边界，且多人共用同一 Agent 会话流会导致模型配置冲突与对话互相打断。

#### 1.2 v1.1 预期达成的业务与工程结果
- **业务结果**：每位用户注册登录后即拥有完全私密独立的创作空间（自有 API Key、个人记忆、个人素材库、个人技能），同时可按需创建私有项目，或通过用户名邀请其他用户以 `Manager` / `Editor` 身份共同管理与创作同一短剧项目。
- **工程结果**：在不破坏现有双后端架构的前提下，建立基于 PostgreSQL 会话鉴权、用户级快照隔离（`data/users/<userId>/`）与项目成员 ACL（`workspace_project_member`）的安全多租户级隔离底座，并实现 v1.0 存量数据零丢失平滑升级。

---

### 2. 给谁做（Who）

#### 2.1 核心角色定义（双层身份模型）

`TakeOne v1.1` 采用 **「系统级身份 × 项目级角色」正交双层模型**，互不越界：

1. **系统级身份（System Role）**：
   - **普通用户（`user`）**：自主注册登录，配置个人专属的模型供应商与 API Key、个人偏好/记忆、个人素材库与自定义技能；创建个人项目（自动成为该项目 `Owner`），或受邀加入他人项目协作。
   - **系统管理员（`admin`）**：拥有普通用户的全部创作能力；额外负责**系统级运维治理**——开关全站公开注册、管理用户列表（启用/禁用账号、为忘记密码的用户重置密码、强制级联删除违规/离职账号）以及管理服务器级 FFmpeg 二进制环境（下载/取消）。**受严格隐私边界约束：系统管理员不可查看或访问未授权给自己的他人私有项目与个人 API Key。**
2. **项目级协作角色（Project Role，仅针对已加入某项目的成员）**：
   - **所有者（`owner`，每项目唯一）**：项目创建者（或受让人），拥有该项目的最高控制权，可编辑创作、修改项目名称、增删成员与调整角色、转让 `owner` 身份、**永久删除整个项目**。
   - **项目管理员（`manager`）**：协助管理项目的核心负责人，可完整读写创作项目画布/文档、修改项目名称、添加/移除 `editor` 成员（不可移除或修改 `owner` 与其他 `manager`？见 7.3 节精确权限矩阵，支持添加/移除 `editor`，不可删除整个项目或转让 `owner`）。
   - **编辑者（`editor`）**：一线分镜师/编导协作者，可进入项目工作台完整读写画布、文档与项目内 `assets/`，使用**自己账号配置的模型算力**发起生图/生视频/生音频、运行独立 Agent 会话与 FFmpeg 合成，可主动退出项目，不可改项目名、管成员或删项目。

---

### 3. 要做什么（What）

#### 3.1 v1.1 必须完成的六大核心任务
1. **极简认证体系与登录注册工作流**：实现基于「唯一用户名 + 密码」的注册、登录、登出、「记住我」会话续期、个人资料（昵称/密码）修改与前端全路由登录守卫。
2. **系统管理员治理后台**：实现首个注册用户自动成为 `admin` 机制，提供公开注册开关、用户账号管理（搜索、启停用、重置密码、强制级联删除账号）与 FFmpeg 管理员权限收敛。
3. **用户级算力与个人空间完全隔离**：将语言模型供应商、媒体模型供应商（`.ts` 沙箱）、系统配置、个性化记忆（`memory.md` / `AGENTS.md`）、跨项目素材库与自定义技能包全部改造为按 `userId` 严格隔离，互不共享算力与配置。
4. **多用户项目管理与三级协作权限（RBAC）**：实现项目归属隔离（`/home` 区分「全部 / 我拥有的 / 共享给我的」）、按用户名直接添加成员、角色变更、转让 `owner`、主动退出项目，并封闭跨项目目录越权枚举。
5. **项目内多人分工协作与 Agent 会话隔离**：支持多名项目成员同时在工作台协作（编辑不同文件互不干扰，同时编辑同一文件由 SHA-256 `revision` 乐观锁保护），同一项目内每位成员拥有独立的 AI Agent 会话历史（`.agent/sessions/<userId>/`）并消耗各自算力。
6. **v1.0 存量数据无损自动接管迁移**：升级 v1.1 后，首个注册的系统管理员自动将服务器上所有 v1.0 无主存量项目（作为 `owner`）及存量模型配置、记忆、素材、技能无损迁移至自己名下。

#### 3.2 多用户端到端业务流（End-to-End Multi-User Workflow）

```mermaid
flowchart LR
    Step1["1. 注册与登录 (/login)<br/>唯一用户名 + 密码注册<br/>首个用户自动成为系统管理员<br/>并无损接管 v1.0 存量数据"]
    Step2["2. 个人算力初始化 (/hello)<br/>尚未完成且无可用文本模型的用户进入引导页<br/>配置个人专属 LLM / 媒体 API Key<br/>(算力与记忆按用户严格隔离)"]
    Step3["3. 项目创建与成员管理 (/home)<br/>新建私有项目成为 Owner<br/>按用户名添加 Manager / Editor<br/>区分「我拥有的 / 共享给我的」"]
    Step4["4. 多人并行创作 (/workspace)<br/>成员共用项目画布与文档资产<br/>各自拥有独立 Agent 会话流<br/>消耗操作者自身账号模型算力"]
    Step5["5. 乐观锁防冲突与成片交付<br/>同文件并发由 revision 乐观锁保护<br/>调用服务器共享 FFmpeg 合成 .mp4"]

    Step1 --> Step2 --> Step3 --> Step4 --> Step5
```

#### 3.3 核心功能模块与刚性验收标准（Acceptance Criteria）

| 模块编号 | 功能点 | 刚性验收标准（Pass / Fail 判定依据） |
| :--- | :--- | :--- |
| **U1. 账号认证与会话安全**<br/>(`/login` & Auth API) | 注册、登录、记住我、登出、修改昵称与密码 | 1. 未登录访问 `/hello`、`/home`、`/workspace` 或任何受保护 `/api/*`（含文件流、SSE、NDJSON）一律返回 `401 Unauthorized`，前端自动跳转 `/login`（登录成功后跳回原目标页或 `/home`）。<br/>2. 注册仅需「唯一用户名 + 密码（可选昵称）」，无需配置 SMTP 邮件验证码；用户名大小写不敏感判重，新密码统一使用 Argon2id 加盐哈希存储，按 8–72 个 Unicode 码点校验，严禁明文落库或写日志。<br/>3. 登录错误统一提示“用户名或密码不正确”（不区分账号不存在与密码错误）；点击“忘记密码”弹出引导提示“请联系系统管理员在后台重置密码”。<br/>4. 默认会话有效期 24 小时，勾选“记住我”延长至 30 天；通过 `HttpOnly` Cookie 承载会话，确保画布 `<img/video/audio>` 媒体流与 `EventSource` SSE 原生鉴权通过。<br/>5. 有效会话登出成功并吊销当前会话；Cookie 缺失、过期或已失效时返回 `401`。两者均清除浏览器 Cookie。 |
| **U2. 系统管理员后台**<br/>(System Admin) | 首个管理员产生、注册开关、账号启停/改密/强制级联删号、FFmpeg 管控 | 1. 数据库无任何用户时，第 1 个成功注册的账号自动赋予 `admin` 身份（不受“关闭公开注册”开关限制）。<br/>2. 关闭“允许新用户公开注册”后，登录页隐藏或禁用注册入口，`POST /api/auth/register` 直接拒绝返回 `403`（管理员仍可在后台手动创建新用户账号）。<br/>3. 管理员禁用某账号或重置其密码后，服务端必须**立即吊销该用户全部活跃 Session**，使其正在操作的页面下一个请求立即返回 `401` 下线。<br/>4. **强制级联删号**：管理员删除其他用户账号时（禁止删除自身或系统唯一管理员），须经二次强确认，在服务端事务与文件清理中：① 吊销其全部会话；② 自动移除其在他人协作项目中的成员记录；③ 永久级联删除其作为 `owner` 的所有项目目录与数据库记录；④ 永久清理其个人模型配置、记忆、素材库与自定义技能目录。<br/>5. 普通成员可查询 FFmpeg 就绪状态，项目成员可执行合成。安装详情、进度、下载和取消仅限系统管理员。<br/>6. **隐私红线**：`admin` 调用项目列表或文件接口时，同样只能访问自己作为成员的项目，严禁越权读取他人私有项目或他人 API Key。 |
| **U3. 个人空间与算力隔离**<br/>(Per-User Isolation) | 模型供应商、API Key、`/hello`、系统设置、记忆、个人素材库、个人技能 | 1. 新用户首次登录若名下无有效语言模型供应商，自动进入 `/hello` 完成个人模型配置；已配模型的老用户登录后直达 `/home`。<br/>2. 用户 A 添加/修改/删除语言模型、`.ts` 媒体供应商、界面主题、快捷键、`memory.md`、`AGENTS.md`、个人素材（`/api/assets/*`）与自定义技能（`/api/skills/*`），对用户 B **100% 不可见、零影响**（内置技能 `packages/skills/*` 全员只读可见，但每人可独立开关启用状态与排序）。<br/>3. 在共享协作项目中，无论项目 `owner` 是谁，当成员 B 在画布节点或 Agent 中触发 LLM 生成、生图、生视频、生音频或查询价格/余额时，**100% 调用并消耗成员 B 自己账号下配置的供应商与 API Key**。 |
| **U4. 多用户项目管理**<br/>(Project RBAC) | 项目归属过滤、按用户名加人、三级角色管理、转让归属、退出与删除 | 1. `/home` 项目台仅展示当前用户具备成员身份（`owner` / `manager` / `editor`）的项目，支持按「全部 / 我拥有的 / 共享给我的」筛选，卡片显示项目角色标签与成员数。「我拥有的」以当前 `ownerUserId` 为准；转让后新所有者归入该筛选，原所有者以 `manager` 归入「共享给我的」。<br/>2. `owner` 与 `manager` 可在项目成员管理弹窗输入精确用户名将其添加为协作人并设定角色（`owner` 可设 `manager` / `editor`；`manager` 可添加/移除 `editor`），被添加者刷新或进入 `/home` 立即可见。<br/>3. `owner` 可将项目所有权转让给项目内任意现有成员（原 `owner` 自动降为 `manager`）；非 `owner` 成员可随时主动「退出项目」；仅 `owner` 可执行永久删除项目（连同服务端项目目录与全员成员关系一并清理）。<br/>4. 非项目成员直接构造 `directory` 参数请求 `/api/workspaces/*`、`/api/agent/*`、`/api/ai/media/generate` 或 `/api/ffmpeg/execute` 时，后端必须拦截返回 `403 Forbidden`。原目录浏览与宿主机目录选择接口已按 DEC-14 下线。 |
| **U5. 项目内多人分工与会话隔离**<br/>(Workspace Collaboration) | 并发编辑乐观锁保护、按用户独立 Agent 会话 | 1. 多名成员同时打开同一项目：编辑不同画布（`画布1.json` vs `画布2.json`）或不同文档互不阻塞；同时保存同一文件时触发既有 `409 Conflict (ESTALE)` 乐观锁冲突横幅，绝不静默覆盖他人成果。<br/>2. 同一项目内，成员 A 与成员 B 打开右侧 AI Agent 面板时，各自仅看到并操作自己的会话列表（物理隔离于 `.agent/sessions/<userId>/`），A 与 B 可同时用各自的模型和个人记忆指挥 Agent 干活，Agent 写入工作区的 `.md`、画布节点与 `assets/` 由全项目成员共享。 |
| **U6. v1.0 存量无损升级**<br/>(Migration) | 首个管理员注册自动认领 v1.0 存量资产 | 1. 在已有 v1.0 数据的服务器升级至 v1.1 后，当第 1 个用户完成注册成为系统管理员时，系统在同一事务及快照迁移中自动将所有未绑定用户的存量 `workspace_project`（含 `data/workspaces` 下已有未登记目录）设为该管理员 `owner`，并将原全局 `sys_setting`、`sys_personalization`、`ai_language_provider`、`ai_media_provider`、`skill_meta` 及磁盘 `data/providers`、`data/memories`、`data/AGENTS.md`、`data/assets`、`data/skills` 迁移归属至该管理员个人空间下，原有项目、画布、提示词与 API Key 零丢失。 |

---

### 4. 什么不做（Out of scope）

#### 4.1 继续严格遵守的全局永久排除项
继承 [`AGENTS.md`](../AGENTS.md) 与 `v1.0` 基线：**绝不开发**桌面客户端（`apps/desktop`、Electrobun/Electron/Tauri、安装包与自更新）、移动端（`mobile`/`ohos`/`mobileLink`）、自有商业充值/套餐扣费账本、`TF-Router`、`director3dNode`、外部 `.umd.js`/`.tool.js` 动态编译脚本、`MCP`/`A2A`、受控无头浏览器及多国语言包 `i18n`。

#### 4.2 v1.1 用户系统与项目协作明确不做的边界
1. **不引入外部通信与第三方身份源**：不收集邮箱与手机号，不接入 SMTP 邮件验证码或短信网关，不开发 OAuth2 / OIDC / 企业微信 / 飞书 SSO 登录，不做图形滑块验证码（依靠服务端登录限流防爆破）。
2. **不做团队共享模型算力池与额度分摊**：v1.1 采用完全独立算力模式，不支持“把某个用户的 API Key 共享给项目其他成员代付调用”或平台内部 Token 配额计费。
3. **项目内暂不设只读审片人（`Viewer`）角色**：所有加入项目的成员（`owner` / `manager` / `editor`）均具备工作台画布与文档读写能力，v1.1 不对 7 大画布节点与 5 大编辑器做复杂的全局只读禁用态改造。
4. **不做多人实时同屏光标协同（CRDT / OT）**：不在画布或文档中实时广播他人鼠标光标、选区或未保存按键流；并发安全统一由现有的文件级互斥锁与 SHA-256 `expectedRevision` 乐观锁兜底。
5. **不做邀请链接/二维码分享与公开游客访问**：项目协作统一由 `owner` / `manager` 按已注册用户名直接添加成员，不生成免登录外部公开分享链接。
6. **不做系统管理员越权内容审查后门**：系统管理员不提供“一键进入他人私有项目”或“查看他人模型 API Key”的超管穿透功能。

---

### 5. 为什么这样做（Why this solution）

| 核心设计决策 | 备选方案（放弃原因） | 为什么选择当前方案（Why This Solution） | 服务的用户价值 / 工程目标 |
| :--- | :--- | :--- | :--- |
| **1. 为什么采用「完全独立算力与个人空间」而非团队共享模型池？** | • **全局共享 API Key 池**：多团队/独立创作者混用一台服务器时无法核算各自成本，且存在成员滥用昂贵视频模型的风险，还需额外研发复杂的内部配额账本。 | • 每位用户自配自用 API Key，物理隔离在各自空间，协作项目时“谁点生成扣谁自己的 Key”；无需开发任何内部充值与配额扣费系统即可天然解决多用户算力归属问题。 | **用户价值**：个人 API Key 绝对私密可控；<br/>**工程目标**：零账本复杂度实现清晰的多用户成本边界。 |
| **2. 为什么采用「唯一用户名 + 密码 + 管理员后台重置」而非邮箱验证码？** | • **SMTP 邮箱注册与找回**：私有化内网部署往往没有公网域名与企业 SMTP 凭据，配置门槛高且易因发信失败卡死注册主流程。 | • 极简「用户名 + 密码」零外部依赖、Docker 启动即用；忘记密码由系统管理员在后台一键重置并强制下线旧会话，完美契合自托管工作室运维习惯。 | **工程目标**：保持私有部署零外部服务依赖与极简交付。 |
| **3. 为什么项目角色定为 `Owner / Manager / Editor` 三级且不设 `Viewer`？** | • **引入 `Viewer` 只读角色**：需改造全部 7 类画布节点内部表单、Vue Flow 连线拖拽、Dockview 文档自动保存及 18 个画布工具的前端只读拦截，改动面极大但短剧制作期刚需度低。 | • `Owner`（管生死与归属）+ `Manager`（管项目名与拉人）+ `Editor`（专注创作）精准覆盖“多用户共同管理与生产短剧项目”的核心诉求，同时保持工作台交互纯粹轻量。 | **用户价值**：满足项目分级共管；<br/>**工程目标**：避免侵入式改造全量画布节点 UI。 |
| **4. 为什么会话鉴权采用 `HttpOnly Session Cookie` + PostgreSQL 会话表，而非纯前端 `localStorage` 无状态 JWT？** | • **纯 `localStorage` + `Authorization` Header**：画布中大量 `<img src>`、`<video src>`、`<audio src>` Range 二进制流及原生 `EventSource` SSE 无法附加自定义请求头（若拼在 URL Query 中会导致敏感 Token 泄露至服务器与代理日志）；且无状态 JWT 无法在管理员封号/改密时秒级踢人下线。 | • 同源 `HttpOnly; SameSite=Lax` Cookie 由浏览器对 REST、二进制媒体流、SSE、NDJSON 请求自动透明携带，防 XSS 窃取 Token；配合 PostgreSQL `sys_user_session` 表，实现禁用账号、重置密码、强制删号**毫秒级即时失效**。 | **工程目标**：100% 无缝兼容现有 69 个接口中的媒体流与 SSE 协议，安全可控。 |
| **5. 为什么双后端采用 `data/users/<userId>/` 快照隔离 + 内部头 `X-TakeOne-User-Id`？** | • **让 Bun 直接连 PostgreSQL 查多用户表**：破坏“Spring Boot 3 为唯一数据库权威入口”的架构边界，需在 Bun 侧重写全套 ORM 与加解密逻辑。 | • 延续 v1.0 验证成功的原子快照模式：Spring Boot 3 按用户同步至 `data/users/<userId>/`，网关透传时注入可信内部头 `X-TakeOne-User-Id`，Bun 通过 `AsyncLocalStorage` 自动路由到对应用户快照目录与项目内 `.agent/sessions/<userId>/`，改动最小、隔离最彻底。 | **工程目标**：100% 保持三端架构边界一致，零跨用户串号风险。 |

---

### 6. 怎么判断做成了（Success criteria）

#### 6.1 核心工程与安全量化指标
1. **跨用户越权阻断率 = 100%**：未登录请求、跨用户读写个人配置/素材/技能、非成员读写他人项目目录或 Agent 会话、普通用户调用 `/api/admin/*` 或 FFmpeg 下载接口，100% 被服务端精确拦截（返回 `401` 或 `403`）。
2. **管理员封禁/删号即时生效延迟 < 100ms**：管理员执行禁用账号、重置密码或级联删除账号后，目标用户持有的旧 Cookie 在下一次任意接口调用时立即失效，无缓存残留窗口。
3. **v1.0 存量数据迁移完整率 = 100%**：升级后首个管理员注册完成，原有全部项目、画布、节点媒体产物、供应商源码与配置 100% 可正常打开与继续生成。

#### 6.2 v1.1 端到端黄金验收场景（Multi-User Golden E2E Benchmark）

> **【黄金验收用例：多用户独立算力配置与跨用户项目协同创作】**
> 1. **存量升级与管理员初始化**：在包含 v1.0 存量项目与模型配置的环境中升级至 v1.1；未登录访问首页自动跳转 `/login`；注册第 1 个账号 `alice`，验证 `alice` 自动成为系统管理员，登录后直达 `/home` 且完整看到并可打开所有 v1.0 存量项目与原有模型配置。
> 2. **新用户独立空间隔离**：在无痕窗口注册第 2 个账号 `bob`（普通用户），验证 `bob` 登录后因名下无模型自动跳转 `/hello`；`bob` 配置自己的 LLM 与图片/视频供应商后进入 `/home`，验证 `bob` 看不到 `alice` 的任何私有项目、模型 Key、个人素材与记忆。
> 3. **多用户项目授权管理**：`alice` 新建项目《第一集协作》，打开「成员管理」输入 `bob` 设为 `manager`，再注册第 3 个账号 `charlie` 由 `bob`（作为 `manager`）将其添加为 `editor`；验证 `bob` 可重命名项目但不能删除项目，`charlie` 不能增删成员或重命名项目。
> 4. **同项目并行创作与算力/会话隔离**：`alice` 与 `bob` 同时进入《第一集协作》工作台：
>    - 两人打开右侧 Agent 面板，验证各自会话列表完全独立；`bob` 指挥 Agent 生成剧本与角色分镜图，验证实际调用的是 `bob` 个人配置的模型 API Key；
>    - `alice` 在画布刷新/切换即可看到 `bob` 产出的剧本 `.md` 与分镜节点；两人故意同时修改同一个 `.md` 文件并保存，验证后保存方弹出 `409 ESTALE` 冲突保护横幅而不静默覆盖。
> 5. **管理员管控与强制级联删号**：`charlie` 自建一个私有项目《Charlie草稿》；随后管理员 `alice` 在设置中心「用户管理」先禁用 `charlie`（验证 `charlie` 页面操作立即 `401` 退回登录页），再执行强制删除 `charlie` 账号，验证 `charlie` 自动从《第一集协作》成员列表中移除，且其名下的《Charlie草稿》项目目录与个人目录 `data/users/<charlieId>/` 被彻底清理，《第一集协作》不受任何影响。

---

## 第二部分：系统架构、数据模型与权限规格

### 7. 多用户双端单后端工程架构与安全隔离设计

#### 7.1 单后端拓扑与受管存储结构（v1.2）

```mermaid
flowchart TB
    subgraph Browser["浏览器客户端: apps/web (Vue 3)"]
        LoginUI["/login 登录与注册页<br/>(唯一用户名 + 密码 + 记住我)"]
        HelloUI["/hello 个人模型引导页<br/>(按当前用户模型状态判定)"]
        HomeUI["/home 多用户项目台<br/>(全部 / 我拥有的 / 共享给我的 + 成员管理弹窗)"]
        WorkUI["/workspace 协作工作台<br/>(共享画布与文档 + 多智能体协作流)"]
        AdminUI["设置中心: 个人资料 + 系统管理面板(仅 admin 可见)<br/>(注册开关 / 用户启停 / 重置密码 / 级联删号)"]
    end

    subgraph JavaServer["统一核心后端与智能体运行时: apps/server (JDK 21 + Spring Boot 3 + AgentScope Java, 端口 3000)"]
        AuthFilter["Session Cookie 鉴权过滤器 + 滑动窗口登录限流<br/>解析 currentUser (userId, username, role)"]
        AdminAcl["系统管理与角色守卫<br/>(/api/auth/*, /api/admin/*, FFmpeg 管控)"]
        ProjectAcl["项目成员三级 RBAC 守卫<br/>校验 directory -> project -> memberRole (owner/manager/editor)"]
        UserSvc["用户隔离业务服务<br/>(Settings / Providers / Personalization / Assets / Skills 按 userId 隔离)"]
        AgentEngine["AgentScope Java 执行引擎 & Multi-Agent 编排<br/>ReActAgent + 并行 Fan-out / 串行 Pipeline + 反向 RPC 桥接"]
        MediaEngine["声明式 HTTP 媒体供应商引擎 & 异步任务状态机<br/>JSON 模板 + SSRF 防护 + 幂等任务队列"]
    end

    subgraph DB["PostgreSQL 16 (唯一权威数据源, Flyway V1–V4)"]
        Tables[("基础与权限 (V1/V2): sys_user / sys_user_session / sys_system_config / workspace_project_member / sys_setting / sys_personalization / ai_language_provider / ai_media_provider / skill_meta / workspace_project<br/>智能体持久化 (V3): agent_session / agent_message / agent_memory<br/>异步媒体任务 (V4): media_generation_task")]
    end

    subgraph Disk["受管本地存储 (TOONFLOW_DATA_DIR)"]
        SysDir[("data/ffmpeg/ (服务器共享二进制)")]
        UserDir[("data/users/<userId>/<br/>assets/* / skills/* (个人素材与自定义技能)")]
        ProjDir[("data/workspaces/<projectDir>/<br/>*.json / *.md / assets/* (项目成员共享)")]
    end

    Browser -->|"REST / Range 媒体流 / SSE / NDJSON / Chunked JSON"| AuthFilter
    AuthFilter --> AdminAcl & ProjectAcl & UserSvc
    ProjectAcl --> AgentEngine & MediaEngine
    AdminAcl & UserSvc & ProjectAcl & AgentEngine & MediaEngine <--> Tables
    UserSvc & AgentEngine & MediaEngine <--> UserDir & ProjDir & SysDir
```

**受管磁盘目录标准结构（`data/`）**：
```text
data/
├── ffmpeg/                              # [全站共享] 服务器级 FFmpeg 二进制目录（仅 admin 可触发下载/取消，全员可执行）
├── users/                               # [按用户严格物理隔离]
│   └── <userId>/                        # 以数据库 sys_user.id 数字主键命名
│       ├── assets/                      # 该用户私有的跨项目个人素材库
│       └── skills/                      # 该用户私有的自定义安装技能包
└── workspaces/                          # [按项目成员 RBAC 授权共享]
    └── <projectDir>/                    # 服务端托管项目目录
        ├── 画布1.json                    # 项目全员共享读写（乐观锁保护）
        └── assets/                      # 项目级角色/场景/分镜产物（含媒体生成自动落盘）
```

---

#### 7.2 账号认证、Cookie 会话安全与前端登录规范

1. **账号字段与校验规则**：
   - `username`（必填，登录唯一标识）：长度 `3 ~ 32` 字符，仅允许字母、数字、下划线 `_` 与连字符 `-`（`^[a-zA-Z0-9_-]{3,32}$`）；数据库中按小写规范化唯一索引（`LOWER(username)`）判重，防止大小写仿冒账号，展示时保留原始大小写。
   - `nickname`（选填，展示昵称）：长度 `1 ~ 32` 字符，注册时未填默认等于 `username`；在项目成员列表、顶栏头像气泡中优先展示 `nickname (username)`。
   - `password`（必填）：注册、修改密码、管理员创建与重置均按 `8..72` 个 Unicode 码点校验。客户端与服务端不裁剪、不规范化或截断密码；补充平面字符计作一个码点。服务端使用 UTF-8、随机盐及 `Argon2id`，以 PHC 格式存储为 `password_hash`。集成期 PBKDF2 散列仅用于兼容验证，成功登录后升级。
2. **Session Cookie 与流式协议兼容规范**：
   - 登录或注册成功后，服务端生成 256-bit 密码学安全随机字节（Base64URL 编码）作为原始 Token，在数据库 `sys_user_session` 表仅存储其 **SHA-256 摘要（`token_hash`）**（即使数据库泄露也无法反推有效 Cookie）。
   - 通过 `Set-Cookie` 下发 Cookie 名 `takeOneSession`：
     - 属性固定开启 `HttpOnly; Path=/; SameSite=Lax`；当请求处于 HTTPS（或 `X-Forwarded-Proto: https`）时自动附加 `Secure` 属性（兼容局域网 HTTP 私有部署与公网 HTTPS 部署）。
     - `rememberMe = false`（默认）：有效期 `24 小时`；`rememberMe = true`：有效期 `30 天`。
   - **安全防爆破限流**：`POST /api/auth/login` 与 `POST /api/auth/register` 在 Spring Boot 3 内置基于客户端 IP 与目标用户名的滑动窗口限流（例如同一 IP 或同一用户名连续失败超过 10 次冷却 5 分钟，返回 `429 Too Many Requests`）。
3. **登录页与路由守卫交互（衔接 [`loginRedesignV2.html`](design/loginRedesignV2.html)「双栏叙事」设计稿）**：
   - 视觉布局采用 61.8% / 38.2% 黄金分割桌面分屏（左栏画布叙事区、右栏表单区），配色、圆角与状态色一律取 `docs/design.md` 的 token（禁止使用类型色做装饰）；留白、字号以及 1280–2560 分辨率与 80%–150% 浏览器缩放下的排版规则，以 [`loginResponsiveV2.html`](design/loginResponsiveV2.html) 为准；仅面向桌面浏览器，不做任何手机端布局与视口适配；
   - **文案收敛对齐**：根据极简用户名方案，将设计稿中的字段标签“账号或邮箱 / `name@studio.com`”收敛为 **“用户名 / `请输入用户名`”**；点击“创建账号”在同一右栏平滑切换为注册表单（用户名、昵称选填、密码、确认密码）；当公开注册被管理员关闭且系统已有管理员时，自动隐藏“创建账号”入口；点击“忘记密码？”展示轻量提示浮层：“请联系系统管理员在后台重置密码”。
   - **前端路由守卫链路**：
     - 新增公开路由 `/login`（已登录访问 `/login` 按当前账号的引导状态重定向至 `/home` 或 `/hello`）；
     - 访问 `/hello`、`/home`、`/workspace` 前，前端 `authStore` 先通过 `GET /api/auth/me` 确认登录态（未登录跳转 `/login?redirect=...`）；
     - 已登录用户若尚未完成当前账号的引导（`!helloCompleted`）且没有可用文本模型，跳转 `/hello`；否则可进入 `/home` 或目标工作区。账号级 `helloCompleted` 一旦成立，移除最后一个可用模型或重载页面后仍可进入工作台。需要模型的操作仍需按当前账号配置可用模型。

---

#### 7.3 系统身份与项目三级 RBAC 权限矩阵

| 权限域 / 具体操作 | 项目 `Owner`（所有者） | 项目 `Manager`（项目管理员） | 项目 `Editor`（编辑者） | 非成员普通用户 | 系统管理员 `admin`（非该项目成员时） |
| :--- | :---: | :---: | :---: | :---: | :---: |
| **系统级：用户管理（列表/新建用户/禁用启用/重置密码/强制级联删号）** | 仅 `admin` | 仅 `admin` | 仅 `admin` | ❌ 拒绝 (`403`) | ✅ 允许 |
| **系统级：修改全站公开注册开关（`allowRegistration`）** | 仅 `admin` | 仅 `admin` | 仅 `admin` | ❌ 拒绝 (`403`) | ✅ 允许 |
| **系统级：下载 / 取消服务器 FFmpeg 环境** | 仅 `admin` | 仅 `admin` | 仅 `admin` | ❌ 拒绝 (`403`) | ✅ 允许 |
| **个人级：读写个人模型 Key / 设置 / 记忆 / 个人素材 / 个人技能** | ✅ 仅本人 | ✅ 仅本人 | ✅ 仅本人 | ✅ 仅本人 | ✅ 仅本人（不可读写他人） |
| **项目级：在 `/home` 看到该项目并进入 `/workspace` 工作台** | ✅ 允许 | ✅ 允许 | ✅ 允许 | ❌ 拒绝 (`403`) | ❌ 拒绝 (`403`) |
| **项目级：读写项目画布、文档与项目 `assets/` 文件** | ✅ 允许 | ✅ 允许 | ✅ 允许 | ❌ 拒绝 (`403`) | ❌ 拒绝 (`403`) |
| **项目级：在项目内使用本人模型算力调 Agent / 生图生视频 / 调 FFmpeg 合成** | ✅ 允许（本人会话/算力） | ✅ 允许（本人会话/算力） | ✅ 允许（本人会话/算力） | ❌ 拒绝 (`403`) | ❌ 拒绝 (`403`) |
| **项目级：查看项目成员列表** | ✅ 允许 | ✅ 允许 | ✅ 允许 | ❌ 拒绝 (`403`) | ❌ 拒绝 (`403`) |
| **项目级：修改项目名称（`PATCH /api/workspaces/projects/{id}`）** | ✅ 允许 | ✅ 允许 | ❌ 拒绝 (`403`) | ❌ 拒绝 (`403`) | ❌ 拒绝 (`403`) |
| **项目级：按用户名添加 `Editor` 成员 / 移除 `Editor` 成员** | ✅ 允许 | ✅ 允许 | ❌ 拒绝 (`403`) | ❌ 拒绝 (`403`) | ❌ 拒绝 (`403`) |
| **项目级：任命/降级/移除 `Manager` 成员** | ✅ 允许 | ❌ 拒绝 (`403`) | ❌ 拒绝 (`403`) | ❌ 拒绝 (`403`) | ❌ 拒绝 (`403`) |
| **项目级：主动退出项目（Leave Project）** | ❌ 需先转让 `Owner` | ✅ 允许 | ✅ 允许 | - | - |
| **项目级：转让项目 `Owner` 身份给项目内其他成员** | ✅ 允许 | ❌ 拒绝 (`403`) | ❌ 拒绝 (`403`) | ❌ 拒绝 (`403`) | ❌ 拒绝 (`403`) |
| **项目级：永久删除整个项目与磁盘目录（`DELETE`）** | ✅ 允许 | ❌ 拒绝 (`403`) | ❌ 拒绝 (`403`) | ❌ 拒绝 (`403`) | ❌ 拒绝 (`403`，仅强制级联删除 `Owner` 账号时连带触发） |

---

#### 7.4 PostgreSQL 16 数据库模型演进（`V2__userSystemAndProjectAcl.sql`）

在 `V1__initSchema.sql` 6 张表基础上，通过 Flyway `V2` 迁移脚本完成平滑演进：

##### 1. 新增 4 张核心表

| 表名 | 主键 / 唯一约束 | 核心字段与类型 | 职责说明 |
| :--- | :--- | :--- | :--- |
| `sys_user` | `id BIGSERIAL PK`<br/>`UNIQUE (LOWER(username))` | `username VARCHAR(32) NOT NULL`, `nickname VARCHAR(32) NOT NULL`, `password_hash VARCHAR(255) NOT NULL`, `role VARCHAR(16) NOT NULL` (`'admin' \| 'user'`), `status VARCHAR(16) NOT NULL` (`'active' \| 'disabled'`), `last_login_at TIMESTAMPTZ`, `created_at TIMESTAMPTZ NOT NULL`, `updated_at TIMESTAMPTZ NOT NULL` | 用户主表；记录系统角色与启用/禁用状态。 |
| `sys_user_session` | `id BIGSERIAL PK`<br/>`UNIQUE (token_hash)` | `user_id BIGINT NOT NULL REFERENCES sys_user(id) ON DELETE CASCADE`, `token_hash VARCHAR(64) NOT NULL`, `remember_me BOOLEAN NOT NULL`, `user_agent TEXT`, `ip_address VARCHAR(64)`, `expires_at TIMESTAMPTZ NOT NULL`, `created_at TIMESTAMPTZ NOT NULL` | 服务端持久化登录会话表；存储 Cookie Token 的 SHA-256 摘要，支持封号/改密/删号即时吊销。 |
| `sys_system_config` | `config_key VARCHAR(64) PK` | `config_value JSONB NOT NULL`, `updated_at TIMESTAMPTZ NOT NULL` | 存储全站系统级配置（如 `allowRegistration: true`、`legacyV1ClaimedByUserId` 迁移标记），与用户级 `sys_setting` 严格分离。 |
| `workspace_project_member` | `PRIMARY KEY (project_id, user_id)` | `project_id BIGINT NOT NULL REFERENCES workspace_project(id) ON DELETE CASCADE`, `user_id BIGINT NOT NULL REFERENCES sys_user(id) ON DELETE CASCADE`, `role VARCHAR(16) NOT NULL` (`'owner' \| 'manager' \| 'editor'`), `last_opened_at TIMESTAMPTZ`, `joined_at TIMESTAMPTZ NOT NULL` | 项目多用户协作关系与三级角色表，同时按成员各自记录 `last_opened_at` 排序。 |

##### 2. 原有 6 张表的用户隔离扩展

| 表名 | 结构演进内容 | 存量数据处理与约束说明 |
| :--- | :--- | :--- |
| `sys_setting` | 新增 `user_id BIGINT NOT NULL DEFAULT 0`（不使用数据库外键约束，以便初期待认领行为 `0`；由服务层在删号时事务清理），主键升级为 `PRIMARY KEY (user_id, setting_key)` | 每个用户独立存储 `helloCompleted`、`ui`、`general`、`personalization`、`toolConfigs`、`agentSystemPrompt`。 |
| `sys_personalization` | 新增 `user_id BIGINT`，主键升级为 `PRIMARY KEY (user_id, doc_type)` | 每个用户独立维护自己的 `memory` 与 `agents` 文本及 SHA-256 `revision`。 |
| `ai_language_provider` | 新增 `user_id BIGINT`，主键升级为 `PRIMARY KEY (user_id, provider_id)` | 不同用户添加同名 `provider_id`（如 `openai`、`deepseek`）互不冲突，API Key 完全隔离。 |
| `ai_media_provider` | 新增 `user_id BIGINT`，主键升级为 `PRIMARY KEY (user_id, provider_id)`，同用户下 `(user_id, file_name)` 唯一 | 每个用户的 `.ts` 媒体供应商独立持久化并同步至 `data/users/<userId>/providers/`。 |
| `skill_meta` | 新增 `user_id BIGINT`，主键升级为 `PRIMARY KEY (user_id, skill_name)` | 每个用户独立管理内置技能启用状态及个人自定义技能元数据。 |
| `workspace_project` | 新增 `owner_user_id BIGINT NULL REFERENCES sys_user(id)`（初期待认领项目可为 `NULL`，首个管理员认领后绑定真实 `userId`） | 与 `workspace_project_member` 中 `role = 'owner'` 记录在服务层事务内强一致维护；删除项目或级联删号时按锁序安全清理。 |

##### 3. 两个关键数据生命周期事务规范

1. **首个管理员注册自动接管 v1.0 存量数据（One-Time Legacy Claim）**：
   - 在 `POST /api/auth/register` 使用数据库排他锁（如对 `sys_system_config` 加行锁）判断当前 `sys_user` 表为空时，新用户角色设为 `admin`；
   - 在同一事务内，将所有 `user_id = 0`（`V2` 迁移脚本对 v1.0 旧行标记的待认领占位值）的 `sys_setting`、`sys_personalization`、`ai_language_provider`、`ai_media_provider`、`skill_meta` 更新为该管理员的真实 `userId`；将所有待认领的 `workspace_project`（以及启动时扫描到的 `data/workspaces` 下既有未入库一级子目录）的 `owner_user_id` 设为该管理员，并插入对应的 `workspace_project_member (role = 'owner')` 记录；
   - 事务提交后，将磁盘根目录遗留的旧版单用户目录（`data/providers/*`、`data/memories/*`、`data/AGENTS.md`、`data/assets/*`、`data/skills/*`）及存量项目下的 `.agent/sessions/*.jsonl` 平滑迁入该管理员对应的 `data/users/<adminId>/` 与 `.agent/sessions/<adminId>/`，随后触发 `DataSnapshotSyncService` 对账生成 `data/users/<adminId>/settings.json`。
   - **注意**：完成一次性 v1.0 认领后，后续日常 `GET /api/workspaces/projects` **不再将未入库的野生目录无条件暴露给任意普通用户**，所有新项目一律经 `POST /api/workspaces/projects` 显式创建并绑定创建者 `owner`。
2. **管理员强制级联删除账号流程（Cascade User Deletion）**：
   - 前置校验：仅 `admin` 可调用；严禁删除当前登录管理员自身，严禁删除系统中最后一名处于 `active` 状态的 `admin`；请求体必须携带被删用户名二次确认校验。
   - 执行步骤：
     1. 先将该用户状态置为不可用并删除 `sys_user_session` 中该用户的全部会话（阻断新并发写入）；
     2. 查询该用户作为 `owner` 的全部 `workspace_project` 清单；
     3. 在数据库事务中删除该用户作为非 `owner` 参与的 `workspace_project_member` 记录、删除其名下所有 `workspace_project`、删除其个人 `sys_setting` / `sys_personalization` / `ai_*_provider` / `skill_meta` 及 `sys_user` 主记录；
     4. 按标准锁序通过 `PathSandbox` 安全递归删除其作为 `owner` 的项目物理目录（`data/workspaces/<dir>`）、清理其在他人曾协作项目下残留的 `.agent/sessions/<userId>/` 目录，并递归删除其个人空间目录 `data/users/<userId>/`。

---

#### 7.5 双后端用户上下文传递与 Bun `agentRuntime` 隔离规范

1. **内部可信用户头 `X-TakeOne-User-Id`**：
   - Spring Boot 3 反向代理（`AgentRuntimeProxyController`）在将 24 个接口转发至 `127.0.0.1:3001` 前，**必须先剥离客户端请求中可能伪造的 `X-Toonflow-Internal-Token` 与 `X-TakeOne-*` 请求头**，完成 Cookie 鉴权与项目成员权限校验（凡请求参数/请求体含工作区 `directory` 的接口，如 `/api/agent/*`、`/api/ai/media/generate`，必须先在网关侧校验当前用户具备该项目的成员权限）后，注入：
     - `X-Toonflow-Internal-Token: ${TOONFLOW_INTERNAL_TOKEN}`
     - `X-TakeOne-User-Id: <userId>`（正整数字符串）
2. **`DataSnapshotSyncService` 按用户粒度原子同步**：
   - 升级为支持 `syncUserAfterCommit(long userId)`（单用户增量对账）与启动/定时全活跃用户巡检对账；
   - 每个用户的 `settings.json`、`providers/<fileName>`、`memories/memory.md`、`AGENTS.md` 均通过同目录临时文件 + `ATOMIC_MOVE` 写入 `data/users/<userId>/`，失败自动进入按 `userId` 去重的恢复队列重试。
3. **Bun `agentRuntime` 多用户内存缓存与会话隔离**：
   - 在 `apps/agentRuntime/src/app.ts` 内部鉴权中间件后校验 `X-TakeOne-User-Id` 合法性（严格匹配 `^[1-9]\d*$`），并通过 Node/Bun 原生 `AsyncLocalStorage` 注入当前异步调用链；
   - 配置读取器（`utils/conf`）与媒体供应商加载器改为 `Map<userId, CachedEntry>`（基于各自文件的 SHA-256 `revision` / `mtime` 自动刷新，并做 LRU 上限控制防止海量不活跃用户占满内存）；
   - 媒体余额临时 `accountId` 内部结构绑定 `userId`，`GET /api/ai/media/balanceEvents` 校验订阅者 `userId` 与创建者一致，不一致直接返回 `404`；
   - Agent 会话读写路径由 `<workspace>/.agent/sessions/` 改为 `<workspace>/.agent/sessions/<userId>/`，活跃运行中的 Pi Agent 实例池与 `subAgent` 任务池以 `(userId, workspaceDirectory, sessionId)` 复合键隔离管理；用户被禁用/删号或主动断开连接时互不影响其他成员会话。

---

### 8. API 契约演进概览（供修订 `docs/apiContract.md` 对齐）

> **契约先行约束**：在正式编写前后端业务代码前，必须先将以下新增接口与既有接口鉴权变更同步登记并更新至 [`docs/apiContract.md`](apiContract.md)。

#### 8.1 新增接口清单（全部由 Spring Boot 3 `apps/server` 直接实现，共 18 个）

| 模块（接口数） | HTTP 方法与路径 | 权限要求 | 核心职责说明 |
| :--- | :--- | :--- | :--- |
| **认证与个人账号（7）** | `GET /api/auth/bootstrap` | 公开（免登录） | 返回登录页初始化状态：`{ allowRegistration: boolean, hasUsers: boolean }`（无用户时强制允许首个管理员注册）。 |
| | `POST /api/auth/register` | 公开（受开关与限流控制） | 提交 `{ username, nickname?, password, rememberMe? }` 创建账号并种下 `HttpOnly` Session Cookie；首个用户自动成为 `admin` 并触发 v1.0 存量数据认领。 |
| | `POST /api/auth/login` | 公开（受限流控制） | 提交 `{ username, password, rememberMe? }` 校验密码与账号启用状态，种下 `HttpOnly` Session Cookie 并返回当前用户信息。 |
| | `POST /api/auth/logout` | 已登录 | 有效会话返回 `200` 并吊销当前 Session；缺失或失效 Cookie 返回 `401`；所有结果均清除浏览器 Cookie。 |
| | `GET /api/auth/me` | 已登录 | 获取当前登录用户信息 `{ id, username, nickname, role, status, createdAt, lastLoginAt, helloCompleted }`（或仅包含这些核心字段的轻量资料，具体字段以 `apiContract.md` 为准）。 |
| | `PATCH /api/auth/profile` | 已登录 | 修改当前用户个人资料（如 `nickname`）。 |
| | `PUT /api/auth/password` | 已登录 | 校验 `oldPassword` 后更新为 `newPassword`，并自动吊销该用户除当前会话外的其他全部历史 Session。 |
| **系统管理员后台（6）** | `GET /api/admin/settings` | 仅 `admin` | 获取全站系统级设置（如 `{ allowRegistration }`）。 |
| | `PUT /api/admin/settings` | 仅 `admin` | 更新全站系统级设置（开关公开注册）。 |
| | `GET /api/admin/users` | 仅 `admin` | 分页/关键词查询全站用户列表（返回用户基本信息、角色、状态、拥有项目数、最近登录时间，**不含任何密码哈希与个人 API Key**）。 |
| | `POST /api/admin/users` | 仅 `admin` | 管理员在后台直接创建新用户账号（不受关闭公开注册限制，可指定初始 `role`）。 |
| | `PATCH /api/admin/users/{id}` | 仅 `admin` | 修改指定用户的 `nickname`、`status`（`active` / `disabled`）、`role`（`admin` / `user`，保护至少留存 1 名活跃管理员）或管理员通过 `resetPassword` 重置其密码；禁用或重置密码立即吊销目标用户全部 Session。 |
| | `DELETE /api/admin/users/{id}` | 仅 `admin` | 提交确认参数（如 `{ confirmUsername }`），执行**强制级联删号**（退出协作项目 + 永久删除其作为 `owner` 的全部项目目录与个人空间数据）。 |
| **项目多用户成员管理（5）** | `GET /api/workspaces/projects/{id}/members` | 项目成员（`owner`/`manager`/`editor`） | 查询该项目的所有成员列表（`userId, username, nickname, role, joinedAt`）。 |
| | `POST /api/workspaces/projects/{id}/members` | `owner` 或 `manager` | 按 `{ username, role }` 添加已注册活跃用户进入项目（`manager` 仅允许指定 `role = "editor"`）。 |
| | `PATCH /api/workspaces/projects/{id}/members/{userId}` | 仅 `owner` | 调整项目成员角色（`manager` ↔ `editor`）。 |
| | `DELETE /api/workspaces/projects/{id}/members/{userId}` | `owner`、`manager`（仅限移除 `editor`）或本人主动退出 | 移除指定项目成员，或非 `owner` 成员传入自身 `userId` 主动退出项目。 |
| | `POST /api/workspaces/projects/{id}/transfer` | 仅 `owner` | 提交 `{ targetUserId }` 将项目 `owner` 转让给项目内另一现有成员，原 `owner` 自动转为 `manager`。 |

#### 8.2 既有 69 个接口的鉴权与隔离语义升级规则
1. **全局登录门槛**：原 69 个接口全部纳入登录鉴权保护，未携带有效 Session Cookie（或所属账号已被 `disabled`）一律返回 HTTP `401 Unauthorized`（`ApiResponse.code = 401`）。
2. **个人域接口自动绑定 `currentUser.id`**：`/api/settings/*`、`/api/assets/*`、`/api/skills/*`、`/api/plugins/export`、`/api/providers/*`、`/api/ai/*` 请求入参无需前端传 `userId`，服务端一律从可信 Session 上下文提取 `userId` 读写对应用户空间。
3. **工作区域接口强校验成员身份**：
   - `GET /api/workspaces/projects` 返回项新增字段：`role: "owner" | "manager" | "editor"`、`ownerUserId: number`、`ownerUsername: string`、`memberCount: number`，并支持可选筛选参数 `scope=all|owned|shared`。`owned` 以现任 `ownerUserId` 为准，`shared` 返回非所有者的协作项目；
   - `PATCH /api/workspaces/projects/{id}` 校验 `owner` 或 `manager`；`DELETE /api/workspaces/projects/{id}` 严格校验仅 `owner` 可执行；
   - `/api/workspaces/check`、`/api/workspaces/files/*`、`/api/agent/*`、`/api/ffmpeg/execute` 均校验 `directory` 必须归属当前用户具备成员身份的项目，且子路径禁止直接越界读写 `.agent/sessions/<otherUserId>`；
   - 项目在 Web 首页创建和管理。原服务端目录浏览与宿主机目录选择接口已下线。
4. **系统权限收敛**：FFmpeg 安装详情、进度、下载、取消与供应商在线调试均需要系统管理员权限（DEC-15）。

---

## 第三部分：v1.1 分阶段开发实施路线图（Phased Roadmap）

### 阶段零（M0）：`docs/apiContract.md` 契约修订封板
- 将本文档第 8 节规划的 18 个新增接口与 69 个既有接口的 `401/403` 错误码、`projects` 扩展响应字段正式写入 `docs/apiContract.md`，锁定前后端联调契约。

### 阶段一（M1）：PostgreSQL `V2` 迁移、认证核心与管理员后台（`apps/server` Part 1）
- 编写 `V2__userSystemAndProjectAcl.sql`；
- 实现 `Argon2id` 密码哈希、`takeOneSession` HttpOnly Cookie 鉴权过滤器、登录注册限流器、`/api/auth/*` 7 个接口、首个管理员注册自动认领 v1.0 存量数据事务、以及 `/api/admin/*` 6 个管理接口（含即时吊销会话与强制级联删号）与 FFmpeg 管理员守卫。

### 阶段二（M2）：用户空间快照隔离、项目三级 RBAC 与 Bun 多用户适配（`apps/server` Part 2 + `apps/agentRuntime`）
- 改造 `apps/server` 中的 `Settings`、`Personalization`、`LanguageProvider`、`MediaProvider`、`Asset`、`Skill` 服务与 `DataSnapshotSyncService`，全面按 `userId` 读写并原子同步至 `data/users/<userId>/`；
- 实现 `workspace_project_member` 三级权限守卫与 5 个项目成员接口，收敛 `/api/workspaces/*` 目录边界；
- 升级 `AgentRuntimeProxyController` 注入 `X-TakeOne-User-Id`，改造 `apps/agentRuntime` 基于 `AsyncLocalStorage` 实现配置/供应商按用户缓存隔离、余额 `accountId` 归属校验及 `.agent/sessions/<userId>/` 会话物理隔离。

### 阶段三（M3）：前端登录流、协作项目台与管理面板（`apps/web`）
- 按 [`loginRedesignV2.html`](design/loginRedesignV2.html)「双栏叙事」设计稿、[`loginResponsiveV2.html`](design/loginResponsiveV2.html) 响应式规则与极简用户名规范落地 `/login` 页面（登录/注册双态切换、记住我、忘记密码提示）、`authStore`、401 全局拦截与路由守卫；
- 升级 `/home` 项目台：顶栏当前用户菜单（个人资料/修改密码/退出登录）、项目「全部 / 我拥有的 / 共享给我的」筛选标签、角色徽标与「项目成员管理弹窗」（按用户名拉人、改角色、转让 `owner`、退出项目）；
- 在设置中心新增「个人账号」面板与仅 `admin` 可见的「用户与系统管理」面板（公开注册开关、用户搜索、启停用、重置密码、二次确认级联删号），并对普通用户隐藏/禁用 FFmpeg 下载按钮。

### 阶段四（M4）：多用户隔离安全验证与黄金场景端到端联调
- 在远程服务器 PostgreSQL 独立测试库/Schema 上完整验证 v1.0 → v1.1 存量数据升级接管、跨用户 API 越权拦截、多人同项目并发乐观锁保护、独立算力调用与强制级联删号清理闭环。
- 回归有效、缺失及过期会话的登出状态与清除 Cookie 属性；验证首次引导、移除最后模型、重载及账号切换后的独立工作台准入。
- 验证转让前后双方的「我拥有的」「共享给我的」及角色；四个写密码入口接受 8、72 个 Unicode 码点并拒绝 7、73 个，检查新散列、重置吊销及临时 PBKDF2 登录升级。
- 在 1280×800 桌面浏览器视口验证登录与注册双向切换、表单及主操作可访问性和页面横向溢出（仅桌面 Web，不做手机视口验收）。
