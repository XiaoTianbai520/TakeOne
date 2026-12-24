# TakeOne 技术概览

本文帮助定位系统结构、权限与数据边界。当前实现以源码、迁移、配置和测试核实，长期架构取舍见 [ADR](adr/)。产品规则见[产品基准](takeOnePrd.md)，请求与响应见[接口契约](apiContract.md)。架构或长期边界发生变化时增量更新本概览。

## 1. 系统拓扑与存储

PostgreSQL 管理身份、权限和业务元数据，RustFS 保存业务文件。见 [ADR 0007](adr/0007-rustfs-business-files.md) 和 [ADR 0008](adr/0008-current-configuration-only.md)。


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

    subgraph DB["PostgreSQL 16 · TakeOne"]
        Tables[("账号、项目成员、模型配置、会话、任务与文件版本")]
    end

    subgraph Disk["文件存储"]
        SysDir[("data/ffmpeg/ (服务器共享二进制)")]
        UserDir[("RustFS 个人素材与自定义技能")]
        ProjDir[("RustFS 项目文件与成员共享素材")]
    end

    Browser -->|"REST / Range 媒体流 / SSE / NDJSON / Chunked JSON"| AuthFilter
    AuthFilter --> AdminAcl & ProjectAcl & UserSvc
    ProjectAcl --> AgentEngine & MediaEngine
    AdminAcl & UserSvc & ProjectAcl & AgentEngine & MediaEngine <--> Tables
    UserSvc & AgentEngine & MediaEngine <--> UserDir & ProjDir & SysDir
```

前端使用 Vue 3、Pinia、Vue Flow 和 Dockview，画布节点与文档视图均随 Web 源码发布。后端以 JDK 21 虚拟线程承载 Spring Boot 3 与 AgentScope Java 2.x。媒体供应商扩展采用声明式 JSON，技能采用 Markdown 技能包，不加载外部可执行脚本。单后端收敛的背景见 [ADR 0001](adr/0001-single-java-backend.md)。

## 2. 身份认证与前端路由

### 2.1 账号与凭据

用户名保留原始大小写，通过小写唯一索引判重。密码按 Unicode 码点计数，使用 UTF-8 编码，不裁剪、规范化或截断。使用随机盐和 Argon2id 生成 PHC 格式散列。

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
| **项目级：永久删除整个项目及其业务文件（`DELETE`）** | ✅ 允许 | ❌ 拒绝 (`403`) | ❌ 拒绝 (`403`) | ❌ 拒绝 (`403`) | ❌ 拒绝 (`403`，仅强制级联删除 `Owner` 账号时连带触发） |

## 4. 数据模型与迁移

新库由 Flyway 以 `V1__takeOne.sql` 建立 44 张业务表。V2 移除素材主表的共享收藏和使用时间列，这两项状态只保存在 `asset_user_state`。首个注册用户成为系统管理员。个人设置、供应商凭据、任务和会话按用户隔离，系统管理员也须具备项目成员身份才能读取项目内容。项目授权依据 `workspace_project.id` 和 `workspace_project_member`，移交项目不移动存储对象。

## 5. 智能体与媒体运行时

1. **身份与项目权限**：`apps/server` 从有效的 `takeOneSession` 解析当前用户。涉及项目的操作需校验成员身份及角色，客户端提供的用户标识或请求头不能替代鉴权。
2. **个人配置与文件**：按用户从 PostgreSQL 读取配置和凭据。RustFS 保存个人素材、自定义技能和项目文件。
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

## 7. 对象存储与逻辑工作区

项目接口使用 `projectId` 和项目内逻辑路径。后端工具按项目解析授权的逻辑工作区，生成、合成时使用临时目录，完成后将产物写入 RustFS。文件覆盖更新按版本做并发检查。合成任务固定已提交的输入版本，任务终止后才能回收受保护的对象。
