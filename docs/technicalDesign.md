# TakeOne 技术概览

本文帮助定位系统结构、权限与数据边界。当前实现以源码、迁移、配置和测试核实，长期架构取舍见 [ADR](adr/)。产品规则见[产品基准](takeOnePrd.md)，请求与响应见[接口契约](apiContract.md)。架构或长期边界发生变化时增量更新本概览。

## 1. 系统拓扑与存储

本节描述本地存储基线实现。已决定将全部持久化业务文件一次性切换到 RustFS，目标架构与切换边界见 [ADR 0007](adr/0007-rustfs-business-files.md)。

> **更新（#40）**：`#15/#17` 已将个人/项目素材库对象写入 RustFS，`#19` 已将工作区文件切到逻辑文件层，`#20` 已将个人/项目技能切到逻辑层；下方 `data/` 磁盘拓扑与第 5 节部分描述保留为迁移前基线说明。现行对象存储/逻辑文件层、存量迁移校验与一次性切换门见第 7 节。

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

    subgraph DB["PostgreSQL 16 (唯一权威数据源, Flyway V1–V26 与 V30；V27–V29 并行保留)"]
        Tables[("基础与权限 (V1/V2): sys_user / sys_user_session / sys_system_config / workspace_project_member / sys_setting / sys_personalization / ai_language_provider / ai_media_provider / skill_meta / workspace_project<br/>智能体持久化 (V3): agent_session / agent_message / agent_memory<br/>异步媒体任务 (V4): media_generation_task")]
    end

    subgraph Disk["受管本地存储 (TOONFLOW_DATA_DIR)"]
        SysDir[("data/ffmpeg/ (服务器共享二进制)")]
        UserDir[("data/users/<userId>/<br/>assets/* / skills/* (个人素材与自定义技能)")]
        ProjDir[("data/workspaces/<projectId>/<br/>*.json / *.md / assets/* (项目成员共享)")]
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
├── ffmpeg/                              # [全站共享] 服务器级 FFmpeg 二进制目录（仅 admin 可触发下载/取消，项目成员可在授权项目中执行）
├── users/                               # [按用户严格物理隔离]
│   └── <userId>/                        # 以数据库 sys_user.id 数字主键命名
│       ├── assets/                      # 该用户私有的跨项目个人素材库
│       └── skills/                      # 该用户私有的自定义安装技能包
└── workspaces/                          # [按项目成员 RBAC 授权共享]
    └── <projectId>/                     # 服务端托管项目目录，等于 workspace_project.id
        ├── 画布1.json                    # 项目全员共享读写（乐观锁保护）
        └── assets/                      # 项目级角色/场景/分镜产物（含媒体生成自动落盘）
```

项目物理目录名统一为数据库自增 `workspace_project.id` 的十进制字符串，`workspace_project.directory` 存相对 `data/workspaces` 的该字符串，接口 `path` 与之一致，接口 `directory` 为对应绝对路径。项目显示名称 `name` 与目录解耦，仅校验 `trim` 后 `1..56` 个 Unicode 字符且不含控制字符；改名、加入成员与转让所有权均不移动目录。新建项目由服务端在事务内取得自增 ID 后独占创建 `<projectId>` 目录。已有项目在启动时由 `WorkspaceDirectoryMigrationService` 按记录 ID 将旧目录重命名为 `<projectId>` 并更新数据库；数字目录被其他项目占用时使用 `data/workspaces/.project-migration-<projectId>` 暂存后继续，迁移中断重试会依据数据库记录或目标目录恢复。

前端使用 Vue 3、Pinia、Vue Flow 和 Dockview，画布节点与文档视图均随 Web 源码发布。后端以 JDK 21 虚拟线程承载 Spring Boot 3 与 AgentScope Java 2.x。媒体供应商扩展采用声明式 JSON，技能采用 Markdown 技能包，不加载外部可执行脚本。单后端收敛的背景见 [ADR 0001](adr/0001-single-java-backend.md)。

## 2. 身份认证与前端路由

### 2.1 账号与凭据

用户名保留原始大小写，通过小写唯一索引判重。密码按 Unicode 码点计数，使用 UTF-8 编码，不裁剪、规范化或截断。使用随机盐和 Argon2id 生成 PHC 格式散列。仅在验证存量账号时兼容 PBKDF2，成功登录后升级。严禁以明文存储或记录密码。

### 2.2 会话与限流

生成 256 位安全随机令牌并进行 Base64URL 编码，只将 SHA-256 摘要写入会话表。滑动窗口分别统计客户端 IP 与目标用户名的失败次数。账号停用须经管理服务触发 UserStreamRegistry.abortAll 并撤销会话。Cookie 属性、有效期和限流响应见[接口契约](apiContract.md)第 1.8 节与第 3.7 节。

### 2.3 路由守卫

- 公开路由 `/login`（已登录访问 `/login` 按当前账号的引导状态重定向至 `/home` 或 `/hello`）；
- 访问 `/hello`、`/home`、`/workspace` 前，前端 `authStore` 先通过 `GET /api/auth/me` 确认登录态（未登录跳转 `/login`，目标非首页时通过 `redirect` 保留路径）；
- 已登录用户若尚未完成当前账号的引导（`!helloCompleted`）且没有可用文本模型，跳转 `/hello`；否则可进入 `/home` 或目标工作区。账号级 `helloCompleted` 一旦成立，移除最后一个可用模型或重载页面后仍可进入工作台。需要模型的操作仍需按当前账号配置可用模型。

## 3. 权限实现

系统身份和项目角色分别判定。下表将[产品角色](takeOnePrd.md)映射到服务端权限检查。非成员在列表中看不到项目，直接访问受保护资源时拒绝请求。

| 权限域 / 具体操作 | 项目 `Owner`（所有者） | 项目 `Manager`（项目管理员） | 项目 `Editor`（编辑者） | 非成员普通用户 | 系统管理员 `admin`（非该项目成员时） |
| :--- | :---: | :---: | :---: | :---: | :---: |
| **系统级：用户管理（列表/新建用户/禁用启用/重置密码/强制级联删号）** | 仅 `admin` | 仅 `admin` | 仅 `admin` | ❌ 拒绝 (`403`) | ✅ 允许 |
| **系统级：修改全站公开注册开关（`allowRegistration`）** | 仅 `admin` | 仅 `admin` | 仅 `admin` | ❌ 拒绝 (`403`) | ✅ 允许 |
| **系统级：查看 FFmpeg 安装详情与进度、下载或取消安装、在线调试本人的媒体供应商** | 仅 `admin` | 仅 `admin` | 仅 `admin` | ❌ 拒绝 (`403`) | ✅ 允许 |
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

## 4. 数据模型与迁移

`V1__initSchema.sql` 建立 6 张基础表，`V2__userSystemAndProjectAcl.sql` 新增 4 张表并扩展原表。V3 和 V4 再新增 4 张表，共 14 张。

### 4.1 V2 新增 4 张核心表

| 表名 | 主键 / 唯一约束 | 核心字段与类型 | 职责说明 |
| :--- | :--- | :--- | :--- |
| `sys_user` | `id BIGSERIAL PK`<br/>`UNIQUE (LOWER(username))` | `username VARCHAR(32) NOT NULL`, `nickname VARCHAR(32) NOT NULL`, `password_hash VARCHAR(255) NOT NULL`, `role VARCHAR(16) NOT NULL` (`'admin' \| 'user'`), `status VARCHAR(16) NOT NULL` (`'active' \| 'disabled'`), `last_login_at TIMESTAMPTZ`, `created_at TIMESTAMPTZ NOT NULL`, `updated_at TIMESTAMPTZ NOT NULL` | 用户主表；记录系统角色与启用/禁用状态。 |
| `sys_user_session` | `id BIGSERIAL PK`<br/>`UNIQUE (token_hash)` | `user_id BIGINT NOT NULL REFERENCES sys_user(id) ON DELETE CASCADE`, `token_hash VARCHAR(64) NOT NULL`, `remember_me BOOLEAN NOT NULL`, `user_agent TEXT`, `ip_address VARCHAR(64)`, `expires_at TIMESTAMPTZ NOT NULL`, `created_at TIMESTAMPTZ NOT NULL` | 服务端持久化登录会话表；存储 Cookie Token 的 SHA-256 摘要，支持封号/改密/删号即时吊销。 |
| `sys_system_config` | `config_key VARCHAR(64) PK` | `config_value JSONB NOT NULL`, `updated_at TIMESTAMPTZ NOT NULL` | 存储全站系统级配置（如 `allowRegistration: true`、`legacyV1ClaimedByUserId` 迁移标记），与用户级 `sys_setting` 严格分离。 |
| `workspace_project_member` | `PRIMARY KEY (project_id, user_id)` | `project_id BIGINT NOT NULL REFERENCES workspace_project(id) ON DELETE CASCADE`, `user_id BIGINT NOT NULL REFERENCES sys_user(id) ON DELETE CASCADE`, `role VARCHAR(16) NOT NULL` (`'owner' \| 'manager' \| 'editor'`), `last_opened_at TIMESTAMPTZ`, `joined_at TIMESTAMPTZ NOT NULL` | 项目多用户协作关系与三级角色表，同时按成员各自记录 `last_opened_at` 排序。 |

### 4.2 原有 6 张表的用户隔离扩展与 V3、V4 数据归属

| 表名 | 结构演进内容 | 存量数据处理与约束说明 |
| :--- | :--- | :--- |
| `sys_setting` | 新增 `user_id BIGINT NOT NULL DEFAULT 0`（不使用数据库外键约束，以便初期待认领行为 `0`；由服务层在删号时事务清理），主键升级为 `PRIMARY KEY (user_id, setting_key)` | 每个用户独立存储 `helloCompleted`、`ui`、`general`、`personalization` 偏好、`toolConfigs`、`agentSystemPrompt`。不得重复存储 `memory` 和 `agents` 文本及其版本。 |
| `sys_personalization` | 新增 `user_id BIGINT NOT NULL DEFAULT 0`，主键升级为 `PRIMARY KEY (user_id, doc_type)` | 每个用户独立维护自己的 `memory` 与 `agents` 文本及 SHA-256 `revision`。 |
| `ai_language_provider` | 新增 `user_id BIGINT NOT NULL DEFAULT 0`，主键升级为 `PRIMARY KEY (user_id, provider_id)` | 不同用户添加同名 `provider_id`（如 `openai`、`deepseek`）互不冲突，API Key 完全隔离。 |
| `ai_media_provider` | 新增 `user_id BIGINT NOT NULL DEFAULT 0`，主键升级为 `PRIMARY KEY (user_id, provider_id)`，同用户下 `(user_id, file_name)` 唯一 | 按用户保存声明式 JSON 模板与配置，媒体引擎从数据库读取并校验模板。 |
| `skill_meta` | 新增 `user_id BIGINT NOT NULL DEFAULT 0`，主键升级为 `PRIMARY KEY (user_id, skill_name)` | 每个用户独立管理内置技能启用状态及个人自定义技能元数据。 |
| `workspace_project` | 新增 `owner_user_id BIGINT NULL REFERENCES sys_user(id)`（初期待认领项目可为 `NULL`，首个管理员认领后绑定真实 `userId`） | 与 `workspace_project_member` 中 `role = 'owner'` 记录在服务层事务内强一致维护；`directory` 存项目 ID 十进制字符串，删除项目或级联删号时按锁序安全清理。 |

**V3 与 V4 的数据归属**：

- `V3__agentSessionsAndMessages.sql`：`agent_session` 与 `agent_message` 记录用户在项目内的会话和消息。`agent_memory` 按用户、可选项目及记忆键保存智能体记忆，与 `sys_personalization` 管理的用户个性化文档分开。
- `V4__mediaGenerationTasks.sql`：`media_generation_task` 记录发起用户、项目、任务状态、进度、产物与错误信息。非空幂等键按用户唯一。

### 4.3 认领与删除的事务边界

1. **首个管理员注册自动接管 v1.0 存量数据（One-Time Legacy Claim）**：
   - 在 `POST /api/auth/register` 使用数据库排他锁（如对 `sys_system_config` 加行锁）判断当前 `sys_user` 表为空时，新用户角色设为 `admin`；
   - 在同一事务内，将所有 `user_id = 0`（`V2` 迁移脚本对 v1.0 旧行标记的待认领占位值）的 `sys_setting`、`sys_personalization`、`ai_language_provider`、`ai_media_provider`、`skill_meta` 更新为该管理员的真实 `userId`；将所有待认领的 `workspace_project` 的 `owner_user_id` 设为该管理员，并插入对应的 `workspace_project_member (role = 'owner')` 记录；
   - 事务提交后，将磁盘根目录遗留的旧版单用户目录（`data/providers/*`、`data/memories/*`、`data/AGENTS.md`、`data/assets/*`、`data/skills/*`）及存量项目下的 `.agent/sessions/*.jsonl` 平滑迁入该管理员对应的 `data/users/<adminId>/` 与 `.agent/sessions/<adminId>/`。这些文件仅供历史数据迁移，日常读写遵循 第 5 节，无需生成配置快照。
   - 通过 `legacyV1ClaimedByUserId` 标记防止重复认领。服务启动时由目录迁移服务把存量项目物理目录统一为 `<projectId>` 并同步 `workspace_project.directory`；项目列表仅返回当前用户有成员权限且目录存在的数据库记录，不补登记未入库目录。通过 `POST /api/workspaces/projects` 新建的项目由创建者担任 `owner`。
2. **管理员强制级联删除账号流程（Cascade User Deletion）**：
   - 前置校验：仅 `admin` 可调用；严禁删除当前登录管理员自身，严禁删除系统中最后一名处于 `active` 状态的 `admin`；请求体必须携带被删用户名二次确认校验。
   - 执行步骤：
     1. 吊销目标用户全部登录会话，禁用该账号并关闭其活跃流；
     2. 移除其在他人项目中的成员关系，清理该用户的旧版会话目录，保留其他成员的会话与共享成果；
     3. 对其拥有的每个项目，按「托管根目录 → 项目目录」顺序加锁，通过 `PathSandbox` 校验后清理项目目录及项目记录，删除时不跟随符号链接；
     4. 在事务中删除个人设置、个性化文档、供应商、技能元数据和账号记录。V3、V4 的关联记录按外键级联清理。另行清理个人目录 `data/users/<userId>/`，分别核验数据库与磁盘清理结果。

## 5. 智能体与媒体运行时

1. **身份与项目权限**：`apps/server` 从有效的 `takeOneSession` 解析当前用户。涉及项目的操作需校验成员身份及角色，客户端提供的用户标识或请求头不能替代鉴权。
2. **个人配置与文件**：模型配置、凭据和个性化文档按当前用户从 PostgreSQL 读取。个人素材与自定义技能存放在 `data/users/<userId>/` 下。默认关闭 `DataSnapshotSyncService`，仅在显式启用旧版兼容模式时用于快照同步。
3. **智能体会话**：AgentScope Java 按用户与项目隔离会话和工具调用历史。主智能体可并行或按流水线调度编剧、提示词设计、画布导演和后期编辑。成员只能操作自己的会话，写入项目的剧本、画布和媒体文件按项目权限共享。
4. **媒体生成**：声明式引擎校验 JSON 模板与请求目标，执行 SSRF 防护并脱敏凭据。生成、估价和余额查询使用发起人的配置。余额订阅在发送首帧前一次性验证全部账户的归属，错误语义见[接口契约第 3.6.6 节](apiContract.md)。
5. **异步任务**：提交和列出任务时校验项目成员身份。列表限定当前用户和项目，按任务 ID 查询或取消时校验发起人。其他成员可访问已写入共享目录的产物，不能据此查看或取消他人的任务。

主智能体按任务依赖调度 scriptwriter、prompt_designer、canvas_director 和 post_editor。会话恢复时回灌历史消息与工具结果。画布和提问通过反向调用桥接前端，流式协议和取消语义见[接口契约第 1 章](apiContract.md)。

余额订阅按进程内临时密钥、用户、供应商版本与配置派生账户摘要。注册表保留最新快照，慢连接按版本读取变更。未订阅的旧快照可淘汰，活跃订阅关闭后释放。生成完成后异步刷新，刷新失败保留最后一次有效余额。

## 6. 设计取舍

- [单一 Java 后端](adr/0001-single-java-backend.md)
- [个人算力与项目共享独立](adr/0002-personal-compute-and-project-sharing.md)
- [服务端托管项目与稳定目录标识](adr/0003-managed-project-storage.md)
- [声明式媒体供应商](adr/0004-declarative-media-providers.md)

内网采用用户名和密码，减少外部邮件和认证服务依赖；服务端会话支持即时撤销和浏览器原生媒体请求。

## 7. 对象存储、逻辑文件层与存量迁移切换门（#40）

### 7.1 存量迁移与校验

- Flyway `V15__legacyStorageMigration.sql` 新增 4 张表：`storage_migration_job`（任务状态、目标命名空间、汇总与报告）、`storage_migration_entry`（条目类型、来源引用、归属、项目、目标 ID、大小、SHA-256、状态）、`storage_migration_issue`（阻断/提示清单与原因）和 `storage_migration_state`（单例行：`phase legacy|cutover|rolled_back`、当前 `jobId` 与时间）。V1–V11 保持不动，V12–V14 由并行工单预留/使用；截至当前 Flyway 迁移版本覆盖 V1–V26 与 V30（V27–V29 为并行工单保留空号）。
- `LegacyStorageMigrationService` 经管理员接口 `/api/admin/storage-migration/**` 提供 `GET /status`、`POST /jobs`、`GET /jobs/{id}`、`POST /jobs/{id}/run`、`GET /jobs/{id}/items`、`POST /cutover`、`POST /rollback`；非管理员 `403`，同一时刻仅允许一个活动任务。
- 库存扫描只盘点保留来源：个人 `users/<userId>/assets/**`（目录、素材、缩略图/预览等）、个人 `users/<userId>/skills/**`（技能清单与技能包文件）、项目 `workspaces/<directory>/**`（画布 JSON、Markdown、媒体与空目录）以及 `agent_message.mentions` 中的旧素材与旧本地读取引用。跳过 `.agent` 会话缓存，不跟随符号链接，不依据未入库目录猜测项目归属。
- 每次任务写入独立对象前缀 `migrations/<jobId>/`，目标 ID 由“作用域 + 源引用”确定性派生，重复执行不重复建立内容；个人素材/技能仅写个人作用域（个人素材库 `personal` scope），项目文件按项目成员权限共享；助手历史 `mentions` 重建为 `assetLibrary` 个人作用域引用并移除旧本地读取地址。
- 迁移完成后通过对象存储读回逐项校验：对象键必须在任务命名空间内、对象存在且大小/SHA-256 与条目一致；素材、目录、技能、技能文件、工作区目录/文件及首个修订等权威记录必须存在且归属、作用域、对象指针一致；助手消息引用目标必须存在、归属一致且不再包含旧路径。校验结果映射为 `inventoryComplete/contentValid/objectsVerified/metadataVerified/permissionsVerified/referencesResolved` 六项清单；缺失对象、损坏内容、错误引用等产生 `blocking` 阻断项，阻止切换且不改写旧数据。
- 失败任务可用同一 `jobId` 调用 `/run` 重试：已有条目按稳定 ID/对象键复用，已迁移内容不重复创建；若对象丢失或被篡改，重试会从旧文件重写并复核自愈。

### 7.2 一次性切换与回滚

- `storage_migration_state.phase` 状态机：`legacy`（默认）→ `cutover`（仅当任务 `verified` 且切换前再次只读复核无阻断）→ `rolled_back`（管理员回滚）。切换成功后 `legacyEndpointsEnabled=false`。
- `cutover` 的服务端门禁：
  - `LegacyStorageCutoverWebConfig`/`LegacyStorageCutoverInterceptor` 拦截旧 `/api/assets/**` 与 `/api/ffmpeg/execute`，返回 `409 LEGACY_STORAGE_DISABLED`；
  - `WorkspaceDirectoryMigrationService` 跳过旧项目目录迁移；
  - `ProjectAccessService` 不再创建/探测旧项目目录，项目删除与移出成员跳过旧目录清理、旧会话清理与快照同步；
  - `AdminUserService` 在删除账号时跳过旧个人目录、旧会话与项目目录清理及快照同步，保留旧数据供回滚；
  - `LegacyStorageMigrationRepository.cutoverActive()` 只读状态行，不写库；`rolled_back` 后立即恢复旧路径行为。
- `rollback` 仅允许当前生效任务且在 `cutover` 态调用；切换回 `rolled_back` 后旧读接口与旧目录运行路径立即恢复，旧文件原位保留，新对象与逻辑元数据也保留，不丢数据；回滚后再次 `run`/`cutover` 可重新校验并切换。若 `cutover` 期间有项目/账号被删除，其受保护保留的旧目录会在重扫时成为阻断项，重新切换前需人工确认清理/归档。
- 迁移 API 不自动恢复数据库；数据库级故障按部署手册第 7 节备份与恢复流程处理。

### 7.3 当前基线、切换后运行时收口与限制

- 当前分支基于 `fa725fa`（`integration/asset-library-rustfs`，17 张工单 `#14/#15/#16/#17/#19/#20/#22/#24/#26/#28/#30/#33/#35/#36/#38/#39/#40` 已合入），并在 `ticket/code-review-fixes` 上叠加代码评审修复（强制删除确认令牌、批量删除逐项校验、授权事务边界、分析幂等请求摘要、素材 `last_used_at` 排序等）。素材库、工作区逻辑文件、个人/项目技能、媒体生成产物落盘、成片合成/回放与智能体运行时工具均已切到对象存储与逻辑文件层。Flyway 迁移版本覆盖 `V1–V26` 与 `V30`（`V27–V29` 为并行工单保留空号）：`V23__assetUserState.sql`（#59：收藏与最近使用按创作者写入 `asset_user_state`）、`V24__storageCleanupJobs.sql`（存储清理任务与墓碑）、`V25__assetContentUpdate.sql`（素材原件内容更新会话）、`V26__compositionInputProtection.sql`（合成输入版本与引用保护）、`V30__legacyMigrationItemOwnership.sql`（#50：迁移条目唯一键纳入用户/项目归属维度）；个人空间历史值归属所有者，项目空间历史共享值保留在旧列、不伪造给成员。
- 一次性切换（`cutover`）后的运行时收口（#40）：
  - 项目访问 `ProjectAccess.workspaceRef()` 在 `cutover` 态返回逻辑工作区标识（`logical://project/<projectId>`），不再把旧本地目录暴露为工作目录；智能体运行时（`AgentExecutionService`、`AgentToolkitAssembler`、`AssetLibraryToolkit`/`FfmpegToolkit`/`MediaGenerationToolkit`）与助手引用解析（`MentionSourceService`）经对象存储与逻辑文件层读写，`logical://` 仅作工具入参，临时执行/缓存目录是唯一允许的本地落盘。
  - 媒体生成（`MediaTaskService`）在项目内统一使用临时执行目录，成功后经 `GeneratedAssetCaptureService` 收录并写入逻辑工作区；不再向旧本地工作区写兼容镜像（`legacyMirrorRoot` 双写已移除），试运行产物也回写逻辑工作区，无项目的试运行不落业务文件。`/api/ai/**`、`/api/comfyui/**` 的参考素材在 `cutover` 态只从逻辑工作区读取，不回退旧目录。
  - 旧 `/api/assets/**`、`/api/ffmpeg/execute` 入口由 `LegacyStorageCutoverInterceptor` 返回 `409 LEGACY_STORAGE_DISABLED`；旧本地目录只作为离线迁移源与回滚保留（`LegacyStorageMigrationService` 是唯一读取入口）。
- 限制与未验证项：条目/对象写入与业务表写入非跨存储分布式事务，由幂等重试、阻断清单与切换前复核兜底；不迁移旧 `.agent` 会话缓存、符号链接目标或既有 `ragent-assets/ragent-sources` 桶内容；测试对象仅写隔离 `tests/<schema>/` 前缀并清理。生产部署/一次性切换/旧文件清理、停用旧目录后的真实重启验收与浏览器 E2E 尚未执行（当前环境无浏览器自动化），须在部署环境按部署手册 8.6 节关闭后执行。
