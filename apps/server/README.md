# TakeOne Java Server

Java 21（虚拟线程）与 Spring Boot 3 统一提供 88 个接口，默认端口为 `3000`。AgentScope Java 负责智能体会话和多智能体编排，声明式媒体引擎负责生成、估价、余额订阅及异步任务。3 个公开接口用于初始化、注册与登录，其余 85 个接口需要有效会话。

业务需求、架构设计与接口约束分别见仓库 [`docs/takeOnePrd.md`](../../docs/takeOnePrd.md)、[技术设计](../../docs/technicalDesign.md) 与 [`docs/apiContract.md`](../../docs/apiContract.md)。

## 编译与运行

在本目录执行 `mvn package -DskipTests`，然后执行 `java -jar target/server-1.0.0-SNAPSHOT.jar`。
开发与联调只连接下方指定的远程 PostgreSQL 16，隔离验证使用独立 Schema。Flyway 执行 V1–V4，管理 14 张核心表。切换分支后建议使用 `mvn clean package -DskipTests` 清除旧构建中残留的迁移脚本。

| 环境变量 | 默认值 / 说明 |
| --- | --- |
| `TOONFLOW_SERVER_PORT` | `3000` |
| `TOONFLOW_DB_URL` | `jdbc:postgresql://192.168.1.102:5432/toonflow` |
| `TOONFLOW_DB_USERNAME` | `root` |
| `TOONFLOW_DB_PASSWORD` | 空；部署或本地启动时注入数据库密码 |
| `TOONFLOW_DATA_DIR` | `../../data`，相对于进程工作目录。部署时指向受管数据根目录 |
| `TOONFLOW_AGENT_ENGINE` | `agentscope` |
| `TOONFLOW_MEDIA_ENGINE` | `java` |
| `TOONFLOW_SNAPSHOT_ENABLED` | `false`，旧版快照同步默认关闭 |

## 数据归属

- PostgreSQL 是设置、供应商、个性化文档、技能元数据、智能体会话和媒体任务的权威数据源。Java 引擎直接读取当前用户的数据。
- 个人素材与技能文件位于 `data/users/<userId>/`。项目文件位于 `data/workspaces/<projectDir>/`，按项目成员权限共享。
- 仅旧版兼容模式显式开启 `DataSnapshotSyncService` 时才执行派生快照写入、重试与恢复。默认运行无需第二个服务或共享配置卷。

## 路径沙箱与并发保护

- `PathSandbox` 通过 `toRealPath()` 校验所有工作区与数据目录操作，拒绝 `..`、`.toonflow`、符号链接、根外路径以及 Windows ADS / 尾随点空格别名。
- 文件覆盖写与 `writeIfRevision` 使用同路径公平互斥队列与 SHA-256 `revision` 乐观锁，版本不匹配返回 HTTP `409` / `ESTALE`。

## 依赖约定

固定使用 Spring Boot 3.5.7、MyBatis-Plus Spring Boot 3 starter（3.5.14）与 Apache Commons Compress 1.28.0。JSONB 字段使用专用 TypeHandler 与 PostgreSQL `PGobject`，实体开启 `autoResultMap`，时间字段统一使用 `OffsetDateTime`。
